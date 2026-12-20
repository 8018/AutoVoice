package review
import com.autovoice.common.*
import com.autovoice.gatewayclient.GatewayClient
import com.autovoice.gatewayclient.OkHttpGatewaySocketTransport
import com.autovoice.voiceengine.arbiter.*
import com.autovoice.voiceengine.request.CandidateCoordinator
import com.autovoice.voiceengine.cloud.CloudNluEngine
import com.autovoice.voicecore.*
import com.autovoice.voicecore.session.*
import com.autovoice.server.contracts.AsrProvider
import com.autovoice.server.contracts.LlmProvider
import com.autovoice.server.contracts.TtsProvider
import com.autovoice.server.contracts.Reply as SReply
import com.autovoice.server.gateway.*
import com.autovoice.server.speechclassic.ClassicOnlineSpeechProvider
import com.autovoice.server.speechqwenomni.HybridBusinessChatSpeechProvider
import com.autovoice.server.session.SessionRegistry
import com.autovoice.server.nlu.NluService
import java.util.concurrent.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import okhttp3.OkHttpClient
import org.springframework.boot.*
import org.springframework.boot.autoconfigure.EnableAutoConfiguration
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext
import org.springframework.context.annotation.Configuration
import org.springframework.web.socket.config.annotation.*
import org.springframework.web.socket.*
import org.springframework.web.socket.handler.WebSocketSessionDecorator


import java.io.File
import com.google.gson.Gson
import com.google.gson.JsonParser
import com.autovoice.server.contracts.SessionContext
import com.autovoice.server.contracts.OnlineSpeechProvider

// Baseline adapter. Missing probes are fixture errors, never zero counts.
object Snapshot {
    fun read(owner: Any, key: String): Any? =
        owner.javaClass.getDeclaredField(key).apply { isAccessible = true }.get(owner)
    fun map(owner: Any, key: String) = read(owner, key) as Map<*, *>
    fun connections() = map(handler, "connections")
    fun registrations() = map(read(handler, "downlink")!!, "sessions")
    fun processing(state: Any): Any? {
        val turns = read(state, "turns")!!
        return synchronized(turns) { read(turns, "processing") }
    }
    fun permit(state: Any, id: String, segment: String): java.util.concurrent.atomic.AtomicReference<*> {
        val turns = read(state, "turns")!!
        val permit = if (turns.javaClass.simpleName == "TurnAdmission") synchronized(turns) {
            val entry = processing(state)!!
            val ref = read(entry, "ref")!!
            check(read(ref, "epoch") == read(state, "epoch"))
            check(read(ref, "utteranceId") == id && read(ref, "requestId") == id)
            check(read(ref, "segmentId") == segment)
            read(entry, "permit")!!
        } else map(state, "outputPermits")[id]!!
        check(read(permit, "segmentId") == segment)
        return read(permit, "reason") as java.util.concurrent.atomic.AtomicReference<*>
    }
    fun ttsPool() = read(read(handler, "ttsEndpoint")!!, "executor") as ThreadPoolExecutor
    fun hasWaitRegistry(p: Peer) = p.bridge.javaClass.declaredFields.any { it.name == "waits" }
    fun slots(p: Peer) = if (hasWaitRegistry(p)) map(read(p.bridge, "waits")!!, "entries").size
        else map(p.bridge, "pendingReplies").size
    fun reservations(p: Peer) = map(p.coord, "textRequests").size
    fun sinks(asr: Any) = map(asr, "turnSinks")
    fun uploads(p: Peer) = map(p.speech, "uploads")
}

lateinit var handler: VoiceGatewayHandler
lateinit var variant: String
val origin = System.nanoTime()
val json = Gson()
val events = mutableListOf<Map<String, Any>>()
val segments = mutableMapOf<String, Map<String, Any>>()
val epochs = mutableMapOf<String, Int>()
val turns = mutableMapOf<String, Int>()
val requests = mutableMapOf<String, Int>()
val frames = CopyOnWriteArrayList<Map<String, Any>>()

// Observe only the synthetic wire IDs. Frame journal includes barriers. T01 trace
// covers wire requests and observed terminals, never infers client cleanup.
@Synchronized fun record(session: String, direction: String, raw: String) {
    val msg = JsonParser.parseString(raw).asJsonObject
    val type = msg["type"].asString
    val body = msg["payload"]?.takeIf { it.isJsonObject }?.asJsonObject
    val segment = body?.get("segmentId")?.takeIf { it.isJsonPrimitive }?.asString
    val epoch = epochs.getOrPut(session) { epochs.size + 1 }
    val ns = System.nanoTime() - origin
    val key = "$epoch/$segment"
    if (type == "text_request" || type == "audio_start") {
        check(segment != null)
        val turn = turns.getOrPut(body["utteranceId"].asString) { turns.size + 1 }
        val ids = mutableMapOf<String, Any>("epoch" to epoch, "turnHash" to "u$turn",
            "segmentHash" to "s${segments.size+1}", "order" to segments.values.count { it["epoch"] == epoch } + 1)
        if (type == "text_request") {
            val request = requests.getOrPut(body["requestId"].asString) { requests.size + 1 }
            ids["requestHash"] = "r$request"
        }
        check(segments.put(key, ids) == null)
        events += ids + mapOf("monoNs" to ns, "event" to if (type == "text_request") "openText" else "openVoice")
    }
    val ids = segments[key] ?: mapOf("epoch" to epoch)
    frames += ids + mapOf("monoNs" to ns, "direction" to direction, "type" to type)
    if (type == "reply" && key in segments)
        events += ids + mapOf("monoNs" to ns, "event" to "terminal", "reason" to "REPLY")
}

fun expect(ok: Boolean, detail: String) {
    println("OBS $detail")
    if (!ok) throw AssertionError(detail)
}

val waiting = ConcurrentHashMap<String, CompletableFuture<SReply>>()
val audioN = java.util.concurrent.atomic.AtomicInteger()
val asr = AsrProvider { bytes, _ -> if (bytes[0].toInt()==42)"holdaudio"+audioN.incrementAndGet() else "audible" }
val llm = LlmProvider { text, _ ->
    if (text.startsWith("hold")) waiting.computeIfAbsent(text) { CompletableFuture<SReply>() }
    else CompletableFuture.completedFuture(SReply.ofText("done"))
}
val classic = ClassicOnlineSpeechProvider(asr, llm)
val hybrid = HybridBusinessChatSpeechProvider(asr, llm, classic)
val ttsBegun = CountDownLatch(1)
val ttsRelease = CountDownLatch(1)

val streamEntered = CountDownLatch(1)
val tts = object : TtsProvider.Streaming {
    override fun synthesize(text: String, context: SessionContext): SReply {
        if (text != "barrier") {
            ttsBegun.countDown()
            check(ttsRelease.await(8, TimeUnit.SECONDS))
            if (variant == "failure") error("synthetic upstream failure")
        }
        return SReply.ofAudio("audio/wav", byteArrayOf(1,2,3))
    }
    override fun streamPcm(text: String, context: SessionContext, id: String?,
                           sink: java.util.function.Consumer<ByteArray>) {
        streamEntered.countDown()
        synthesize(text, context)
        sink.accept(byteArrayOf(1,2))
    }
}
val stalls = CountDownLatch(2)
val unstall = CountDownLatch(1)
class Stall(val h: VoiceGatewayHandler):WebSocketHandler {
    private val m = ConcurrentHashMap<String, WebSocketSession>()
    override fun afterConnectionEstablished(s: WebSocketSession) {
        val decorated = object: WebSocketSessionDecorator(s) {
            override fun sendMessage(msg: WebSocketMessage<*>) {
                if (s.uri!!.path == "/slow" && msg is TextMessage && msg.payload.contains("\"pending\"")) {
                    stalls.countDown()
                    check(unstall.await(8, TimeUnit.SECONDS))
                }
                super.sendMessage(msg)
                if (msg is TextMessage) record(s.id, "out", msg.payload)
            }
        }
        m[s.id]=decorated
        h.afterConnectionEstablished(decorated)
    }
    override fun handleMessage(s: WebSocketSession, msg: WebSocketMessage<*>) {
        if (msg is TextMessage) record(s.id, "in", msg.payload)
        h.handleMessage(m.getValue(s.id), msg)
    }
    override fun afterConnectionClosed(s: WebSocketSession, status: CloseStatus)=h.afterConnectionClosed(m.remove(s.id)!!, status)
    override fun handleTransportError(s: WebSocketSession, t: Throwable)=h.handleTransportError(m.getValue(s.id), t)
    override fun supportsPartialMessages()=false
}
@Configuration(proxyBeanMethods=false)
@EnableAutoConfiguration
@EnableWebSocket
class LocalConfigWs : WebSocketConfigurer {
    override fun registerWebSocketHandlers(r: WebSocketHandlerRegistry) {
        r.addHandler(Stall(handler), "/normal", "/slow")
    }
}
val http = OkHttpClient.Builder().proxy(java.net.Proxy.NO_PROXY).build()
var port = 0
class Peer(val name: String = "normal"):AutoCloseable {
    val scope = CoroutineScope(SupervisorJob()+Dispatchers.Default)
    val url = "ws://127.0.0.1:"+port+"/"+name
    val client = GatewayClient(url, OkHttpGatewaySocketTransport(http))
    val bridge = GatewayBridge(client, scope)
    val proto = GatewayProtocolSender(client)
    fun sid()=client.currentSessionId()!!
    val text = GatewayBusinessTextChannel(client, bridge, proto,{client.connect()},::sid,{})
    val speech = GatewayBusinessSpeechChannel(client, bridge, proto, scope,{client.connect()},::sid,{null},{_, _->},{})
    val comm = GatewaySpeechCommunication(bridge,{id, txt->text.run(id, txt)}, speech::run)
    val pending = ConcurrentHashMap.newKeySet<String>()
    val nlu = CloudNluEngine(comm, DecisionSink{}, Channel(Channel.BUFFERED),{pending.add(it)},{_, _, _->})
    val sub = nlu.register()
    val arbiter = OnDeviceRaceArbiter(sink=DecisionSink{})
    val config = DemoConfig(
        mode="full", vad=VadConfig(), ecnr="", local=LocalConfig(asr="fake", nlu="fake"),
        cloud=CloudConfig(enabled=true, gatewayUrl=url, waitMs=2000), mock=MockConfig()
    )
    val failures = CopyOnWriteArrayList<String>()
    val coord = CandidateCoordinator(
        config, arbiter, LocalChainRunner { awaitCancellation() }, CloudRunner { error("use speech channel") },
        cloudText=nlu, onTextFailure={ id, _ -> failures.add(id) }
    )

    val received = CopyOnWriteArrayList<GatewayMessage>()
    init { scope.launch(start=CoroutineStart.UNDISPATCHED) { client.messages.collect { received.add(it) } } }
    fun replies(id: String) = received.count {
        it.type == "reply" && it.payload["segmentId"]?.asString == bridge.segmentForTurn(id)
    }
    suspend fun barrier(id: String) {
        proto.tts("barrier", id)
        eventually { received.any { it.type == "tts_response" && it.payload["segmentId"]?.asString == id } }
    }
    suspend fun begin() { client.connect(); check(client.supportsCapability("text_recognition_v1")) }
    suspend fun hold(id: String) {
        check(coord.reserveText(id, "hold"+id).name=="ACCEPTED")
        check(coord.commitText(id))
        eventually { id in pending }
        eventually { "hold$id" in waiting.keys }
    }
    override fun close() {
        coord.close()
        arbiter.close()
        sub.unregister()
        speech.close()
        bridge.close()
        scope.cancel()
        client.disconnect()
    }
}
suspend fun eventually(ok:()->Boolean) = withTimeout(5000) {while (!ok()) delay(5)}

suspend fun testTurns(p: Peer) {
    p.begin()
    if (variant == "control") {
        check(p.coord.reserveText("a", "first").name == "ACCEPTED")
        check(p.coord.reserveText("b", "second").name == "ACCEPTED")
        val third = p.coord.reserveText("d", "third").name
        p.coord.cancelText("a")
        val retry = p.coord.reserveText("d", "third").name
        expect(third == "BUSY" && retry == "ACCEPTED", "full=$third retry=$retry")
        return
    }
    val a = "a"
    val b = "b"
    p.hold(a)
    val beforeB = System.nanoTime()
    p.hold(b)
    val oldSegments = listOf(a, b).map { checkNotNull(p.bridge.segmentForTurn(it)) }
    // A third, admitted speech turn supersedes text B. Both held LLM calls are now obsolete.
    val sid = p.sid()
    val voice = p.name+"voice"
    p.speech.beginStreamingTurn(voice) {true}
    p.speech.appendStreamingAudio(ByteArray(3200))
    p.speech.commitStreamingTurn(voice)
    p.speech.finishStreamingTurn(voice)
    val answer = withTimeout(5000) {p.speech.run(ByteArray(3200), p.name+"voice")}
    check((answer as TextReply).text=="done")
    check(p.sid()==sid)
    val old = listOf(a, b).map{waiting.getValue("hold"+it)}
    println("OBS "+p.name+" old LLM futures cancelled="+old.map{it.isCancelled})
    old.forEach{it.complete(SReply.ofText("late"))}
    check(old.all{it.isDone})

    p.barrier("after-old")
    // Direct channel drive: no DM confirmation, no negotiated terminal. Measure the
    // independent deadline from before B's commit. Preserve the original baseline probe.
    if (Snapshot.hasWaitRegistry(p)) {
        println("OBS noAdmission reservations=${Snapshot.reservations(p)} slots=${Snapshot.slots(p)}")
        while ((Snapshot.reservations(p) != 0 || Snapshot.slots(p) != 0) &&
            System.nanoTime() - beforeB < 60_000_000_000L) delay(5)
    }
    val cleared = withTimeoutOrNull(1000) {
        while (Snapshot.reservations(p) != 0 || Snapshot.slots(p) != 0) delay(5)
        true
    } == true
    val elapsed = (System.nanoTime() - beforeB) / 1_000_000
    println("OBS directElapsedMs=$elapsed failures=${p.failures}")
    check(p.received.none { it.type == "reply" && it.payload["segmentId"]?.asString in oldSegments })
    val counts = "reservations=${Snapshot.reservations(p)} slots=${Snapshot.slots(p)}"
    val next = p.coord.reserveText("d", "next").name
    if (next == "ACCEPTED") {
        check(p.coord.commitText("d"))
        eventually { p.replies("d") == 1 }
    }
    expect(cleared && elapsed <= 61_000 && next == "ACCEPTED" && p.replies(a)+p.replies(b)==0 && p.sid()==sid,
        "$counts next=$next oldReplies=${p.replies(a)+p.replies(b)}")
}
// Follow actual strong references from one reply slot. Ignore WeakReferences, JVM internals and static fields.
fun strongPath(start: Any?, target: Any?):String {
    if (start==null || target==null)return "absent"
    val seen = java.util.IdentityHashMap<Any, Boolean>()
    val q = java.util.ArrayDeque<Pair<Any, String>>()
    q.add(start to start.javaClass.simpleName)
    while (q.isNotEmpty() && seen.size<2000) {
        val (o, path)=q.removeFirst()
        if (o===target)return path
        if (seen.put(o, true)!=null)continue
        if (!listOf("kotlin", "com.autovoice.common.", "com.autovoice.voiceengine", "review.").any{o.javaClass.name.startsWith(it)})continue
        var c: Class<*>?=o.javaClass
        while (c!=null && c!=Any::class.java) {
            for (f in c.declaredFields) {
                if (java.lang.reflect.Modifier.isStatic(f.modifiers)||f.type.isPrimitive||!f.trySetAccessible())continue
                val next = f.get(o)?:continue
                q.add(next to path+"."+f.name+"("+next.javaClass.simpleName+")")
            }
            c=c.superclass
        }
    }
    return "unresolved"
}

// Preserve all provider interfaces (including hybrid chat) and count calls at
// the gateway boundary. Classic may leave the underlying model future running.
val cancellations = CopyOnWriteArrayList<String>()
fun observeCancels(provider: OnlineSpeechProvider): OnlineSpeechProvider {
    val type = provider.javaClass
    return java.lang.reflect.Proxy.newProxyInstance(type.classLoader, type.interfaces) { _, method, args ->
        if (method.name == "cancel") cancellations.add(args.last() as String)
        try {
            method.invoke(provider, *(args ?: emptyArray()))
        } catch (wrapped: java.lang.reflect.InvocationTargetException) {
            throw wrapped.cause ?: wrapped
        }
    } as OnlineSpeechProvider
}

suspend fun testReverse(replay: Boolean) {
    Peer().use { p ->
        p.begin()
        val a = "voicePrev"
        val b = "textNext"
        p.speech.beginStreamingTurn(a) {true}
        p.speech.appendStreamingAudio(ByteArray(640))
        p.speech.commitStreamingTurn(a)
        p.speech.finishStreamingTurn(a)
        withTimeout(5000) {p.speech.run(ByteArray(640), a)}
        val oldSeg = p.bridge.segmentForTurn(a)!!
        p.hold(b)

        val state = Snapshot.connections().values.single()!!
        val reason = Snapshot.permit(state, b, p.bridge.segmentForTurn(b)!!)
        check(reason.get() == null)
        if (replay) p.proto.commitTurn(oldSeg, a)
        p.barrier("first")
        val future = waiting.getValue("hold$b")
        future.complete(SReply.ofText("current"))
        eventually { Snapshot.processing(state) == null }
        p.barrier("second")
        val rb = p.received.filter {
            it.type == "reply" && it.payload["requestId"]?.asString == b &&
                it.payload["segmentId"]?.asString == p.bridge.segmentForTurn(b)
        }
        val commits = frames.count { it["type"] == "turn_commit" && it["turnHash"] == "u1" }
        check(commits == if (replay) 2 else 1)
        val cancelCount = cancellations.count { it == b }
        val counts = "cancelB=$cancelCount commits=$commits A=${p.replies(a)} B=${p.replies(b)} requestB=${rb.size}"
        expect(p.replies(a)==1 && p.replies(b)==1 && rb.size==1 && reason.get()==null &&
            cancelCount==0 && !future.isCancelled && b !in p.failures,
            "$counts revoked=${reason.get()} cancelled=${future.isCancelled}")
    }
}
suspend fun testPcm() {
    Peer().use{p->
        p.begin()
        val recognizer = com.autovoice.voiceengine.cloud.CloudAsrEngine(p.comm,{_, _, _->},{})
        val sub = recognizer.register()
        val asrModule = com.autovoice.voiceengine.AsrModule().apply{bindCloud(recognizer, recognizer::release, recognizer::close)}
        val nluModule = com.autovoice.voiceengine.NluModule().apply{bindCloud(p.nlu)}
        val gate = com.autovoice.voiceengine.RecognitionGate().apply{startRecognition(1)}
        val route = com.autovoice.voiceengine.cloud.CloudSpeechRoute(asrModule, nluModule, gate, p.speech,{_, _, _->},{})
        val refs = ConcurrentHashMap<String, java.lang.ref.WeakReference<ByteArray>>()
        val producer = object: CloudRunner{
            override suspend fun run(segment: ByteArray):Reply=error("missing id")
            override suspend fun run(segment: ByteArray, utteranceId: String):Reply{
                refs[utteranceId]=java.lang.ref.WeakReference(segment)
                return route.run(segment, utteranceId)
            }
        }
        val race = OnDeviceRaceArbiter(sink=DecisionSink{})
        val local = object : LocalChainRunner {
            override suspend fun run(segment: ByteArray) = NluResult(Intent.unknown("window"))
        }
        val coord = CandidateCoordinator(
            p.config, race, local, producer, recognitionGate=gate, onTurnConfirmed=route::commitStreamingTurn
        )
        suspend fun say(id: String, slow: Boolean) {
            coord.beginCapture(id,1)
            route.beginStreamingTurn(id,1)
            val pcm = ByteArray(32000) {if (slow) 42 else 1}
            repeat(10) {route.appendStreamingAudio(pcm.copyOfRange(it*3200, it*3200+3200))}
            coord.confirmTurn(id)
            route.finishStreamingTurn(id)
            check(coord.appendCloudSegment(id, pcm))
            check(coord.submitTurn(id, ByteArray(32)))
            if (slow) {
                // Hybrid may emit pending before ASR has even started the model.
                eventually { id in p.pending && waiting.containsKey("holdaudio${id.drop(1)}") }
            } else {
                eventually { id !in Snapshot.sinks(recognizer) && refs.containsKey(id) && p.replies(id)==1 }
            }
        }

        try {
            say("v0", false)
            if (variant != "control") for (i in 1..3) say("v$i", true)
            say("v4", false)
            val held = waiting.filterKeys { it.startsWith("holdaudio") }
            check(held.size == if (variant == "control") 0 else 3)
            held.values.forEach { it.complete(SReply.ofText("late")) }
            p.barrier("after-upload")
            fun empty() = Snapshot.sinks(recognizer).isEmpty() && Snapshot.uploads(p).isEmpty() &&
                Snapshot.slots(p)==0
            val cleared = withTimeoutOrNull(1000) { while (!empty()) delay(5); true } == true
            System.gc()
            val paths = (1..3).map { strongPath(Snapshot.uploads(p)["v$it"], refs["v$it"]?.get()) }
            val bytes = (1..3).sumOf { refs["v$it"]?.get()?.size ?: 0 }
            val counts = "sinks=${Snapshot.sinks(recognizer).size} uploads=${Snapshot.uploads(p).size} slots=${Snapshot.slots(p)}"
            expect(cleared && bytes == 0 && p.received.count { it.type=="reply" }==2,
                "$counts retainedBytes=$bytes paths=$paths")
        } finally {
            coord.close()
            race.close()
            sub.unregister()
        }
    }
}

suspend fun testClose() {
    val p = Peer()
    try {
        p.begin()
        p.barrier("registered")
        val pool = Snapshot.ttsPool()
        eventually { pool.activeCount == 0 }
        val completed = pool.completedTaskCount
        val before = Snapshot.registrations().size
        check(before == 1)
        if (variant != "control") {
            p.proto.tts("sample", "late", stream=variant=="stream")
            check(ttsBegun.await(5, TimeUnit.SECONDS))
            check((streamEntered.count == 0L) == (variant == "stream"))
        }
        p.close()
        eventually { Snapshot.registrations().isEmpty() && Snapshot.connections().isEmpty() }
        val retired = Snapshot.registrations().size
        ttsRelease.countDown()
        if (variant != "control") eventually { pool.completedTaskCount > completed }
        val after = Snapshot.registrations().size
        expect(after==0 && Snapshot.connections().isEmpty(), "registrations=$before,$retired,$after")
    } finally {
        ttsRelease.countDown()
        if (p.scope.isActive) p.close()
    }
}
suspend fun testArbiter()=coroutineScope {
    val p = Peer();val x = Peer("slow");val y = Peer("slow")
    try {
        p.begin();x.begin();y.begin()
        suspend fun latency(id: String):Long {
            val t = System.nanoTime()
            check((withTimeout(5000) {p.text.run(id, "fast")} as TextReply).text=="done")
            return (System.nanoTime()-t)/1000000
        }
        latency("warm")
        val control = (1..5).map{latency("ok"+it)}

        if (variant == "control") {
            expect(control.size==5, "healthyMs=$control")
            return@coroutineScope
        }
        for ((peer, id) in listOf(x to "one", y to "two")) {
            check(peer.coord.reserveText(id, "hold$id").name=="ACCEPTED")
            check(peer.coord.commitText(id))
        }
        check(stalls.await(5, TimeUnit.SECONDS))
        val blocked = Thread.getAllStackTraces().filter { (thread, stack) ->
            thread.name.startsWith("gateway-arbiter") && stack.any { it.methodName=="sendMessage" }
        }
        blocked.values.forEach { println("OBS stack="+it.joinToString("<-") { frame -> frame.methodName }) }
        val measurement = async(start=CoroutineStart.UNDISPATCHED) { latency("underload") }
        val done = withTimeoutOrNull(700) { measurement.await() } != null
        unstall.countDown()
        val affected = measurement.await()
        val recovery = latency("after")
        waiting.values.forEach { it.complete(SReply.ofText("late")) }
        expect(done && blocked.isEmpty(),
            "blocked=${blocked.size} doneBeforeRelease=$done affectedMs=$affected recoveryMs=$recovery")
    } finally { unstall.countDown(); x.close(); y.close(); p.close() }
}

fun main(args: Array<String>) {
    val (backend, id, mode, path) = args
    variant = mode
    val provider = if (backend == "classic") classic else hybrid
    println("OBS provider=${provider.javaClass.name}")
    val online = if (id == "TURN-02") observeCancels(provider) else provider
    handler = VoiceGatewayHandler(online, tts, NluService.NONE, SessionRegistry(),
        GatewayOptions.builder().safetyTimeoutMs(if (backend=="classic") 15000 else 45000).build())
    val ctx = SpringApplication.run(LocalConfigWs::class.java, "--server.address=127.0.0.1",
        "--server.port=0", "--spring.main.banner-mode=off", "--logging.level.root=ERROR") as ServletWebServerApplicationContext
    port = ctx.webServer.port
    try {
        runBlocking {
            withTimeout(if (id == "WAIT-01") 80_000 else 20_000) {
                when (id) {
                    "WAIT-01" -> Peer().use { testTurns(it) }
                    "TURN-02" -> testReverse(mode=="repair")
                    "WAIT-07" -> testPcm()
                    "IO-01" -> testArbiter()
                    "IO-06" -> testClose()
                    else -> error("Unsupported case")
                }
            }
        }
    } catch (failure: AssertionError) {
        println("ASSERT ${failure.message}")
        throw failure
    } finally {
        ttsRelease.countDown()
        handler.close()
        hybrid.close()
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
        ctx.close()
        File("$path.frames.json").writeText(json.toJson(frames))
        File("$path.trace.json").writeText(json.toJson(events))
    }
    println("PASS")
}
