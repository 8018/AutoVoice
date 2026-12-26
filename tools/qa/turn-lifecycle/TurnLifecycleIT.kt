package review
import com.autovoice.dm.VoiceBusinessService
import com.autovoice.voiceengine.api.*
import com.autovoice.tts.api.*
import com.autovoice.business.api.BusinessHandler
import com.autovoice.common.*
import com.autovoice.gatewayclient.GatewayClient
import com.autovoice.gatewayclient.OkHttpGatewaySocketTransport
import com.autovoice.voiceengine.arbiter.*
import com.autovoice.voiceengine.api.arbiter.DecisionSink
import com.autovoice.voiceengine.request.CandidateCoordinator
import com.autovoice.voiceengine.cloud.CloudNluEngine
import com.autovoice.voicecore.*
import com.autovoice.voicecore.session.*
import com.autovoice.server.contracts.asr.AsrProvider
import com.autovoice.server.contracts.dialogue.LlmProvider
import com.autovoice.server.contracts.dialogue.TtsProvider
import com.autovoice.server.contracts.dialogue.Reply as SReply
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
import com.autovoice.server.businesscatalog.speech.OnlineSpeechProvider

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
var compat = false
var newClient = false
var newServer = false
val offer get() = newClient && variant != "clientOff"
val enabled get() = newServer && variant != "serverOff"
val negotiated get() = offer && enabled
val origin = System.nanoTime()
val json = Gson()
val events = mutableListOf<Map<String, Any>>()
val segments = mutableMapOf<String, Map<String, Any>>()
val epochs = mutableMapOf<String, Int>()
val wireSegments = mutableMapOf<String,Int>()
val turns = mutableMapOf<String, Int>()
val requests = mutableMapOf<String, Int>()
val frames = CopyOnWriteArrayList<Map<String, Any>>()

// Observe only the synthetic wire IDs. Frame journal includes barriers. T01 trace
// covers wire requests and observed terminals, never infers client cleanup.
fun record(session: String, direction: String, raw: String) = synchronized(epochs) {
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
    val capabilities = if (type=="hello" || type=="ready")
        mapOf("terminal" to (body?.getAsJsonArray("capabilities")?.any { it.asString=="turn_terminal_v1" } == true))
        else emptyMap()
    // Only fields present in this envelope. Never fill missing IDs from a request.
    val wire = mutableMapOf<String,Any>("epoch" to epoch)
    segment?.let { wire["segmentHash"] = "s" + wireSegments.getOrPut(it) { wireSegments.size+1 } }
    body?.get("requestId")?.takeIf { it.isJsonPrimitive }?.asString?.let {
        wire["requestHash"] = "r" + requests.getOrPut(it) { requests.size+1 }
    }
    body?.get("utteranceId")?.takeIf { it.isJsonPrimitive }?.asString?.let {
        wire["turnHash"] = "u" + turns.getOrPut(it) { turns.size+1 }
    }
    for (field in listOf("isFinal","reason","code")) {
        body?.get(field)?.takeIf { it.isJsonPrimitive }?.let { wire[field] = it }
    }
    frames += wire + capabilities + mapOf("monoNs" to ns, "direction" to direction, "type" to type)
    if (type == "turn_terminal" && key in segments)
        events += ids + mapOf("monoNs" to ns, "event" to "terminal", "reason" to body!!["reason"].asString)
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
val agentRuntime = com.autovoice.server.agentloop.AgentExecutionRuntime()
val qwen = com.autovoice.server.speechqwenomni.QwenOmniSpeechProvider.create(
    com.autovoice.server.agentloop.ModelToolPolicy.NONE, "synthetic", "http://127.0.0.1:1/chat",
    null, null, { emptyList() }, { _, _ -> error("unexpected tool") }, { "local" }, agentRuntime)
val hybrid = HybridBusinessChatSpeechProvider(asr, llm, qwen)
var ttsBegun = CountDownLatch(1)
var ttsRelease = CountDownLatch(1)

var streamEntered = CountDownLatch(1)
var lateMode = ""
val tts = object : TtsProvider.Streaming {
    override fun synthesize(text: String, context: SessionContext): SReply {
        if (text != "barrier") {
            ttsBegun.countDown()
            check(ttsRelease.await(8, TimeUnit.SECONDS))
            if (variant == "failure" || lateMode == "failure") error("synthetic upstream failure")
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
                val stats = measuring
                val writer = if (stats==null) null else Snapshot.registrations()[this]?.let { Snapshot.read(it,"writer") }
                val entry = writer?.let { Snapshot.read(it,"active") }
                val admitted = entry?.let { Snapshot.read(it,"admitted") as Long }
                val begin = System.nanoTime()
                super.sendMessage(msg)
                if (admitted!=null) {
                    val end = System.nanoTime()
                    val bytes = Snapshot.read(entry,"bytes") as Int
                    val total = Snapshot.read(snapshot(writer),"bytes") as Int
                    stats!!.add("${begin-admitted},${end-begin},$bytes,${total-bytes}")
                }
                if (!loading && msg is TextMessage) record(s.id, "out", msg.payload)
            }
        }
        m[s.id]=decorated
        h.afterConnectionEstablished(decorated)
    }
    override fun handleMessage(s: WebSocketSession, msg: WebSocketMessage<*>) {
        if (!loading && msg is TextMessage) record(s.id, "in", msg.payload)
        if (!loading && msg is BinaryMessage) synchronized(epochs) {
            frames += mapOf("direction" to "in", "type" to "pcm", "bytes" to msg.payloadLength,
                "epoch" to epochs.getValue(s.id), "monoNs" to System.nanoTime()-origin)
        }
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
class Peer(val name: String = "normal", val device: String = "lab0"):AutoCloseable {
    val scope = CoroutineScope(SupervisorJob()+Dispatchers.Default)
    val url = "ws://127.0.0.1:"+port+"/"+name
    val owner = if (compat) connection(CloudConfig(enabled=true, gatewayUrl=url, waitMs=2000), scope, offer) else null
    val lease = owner?.acquire()
    val client = lease?.client ?: GatewayClient(url, OkHttpGatewaySocketTransport(http),
        deviceId=if (loading) device else null, authToken=if (loading) "synthetic" else null)
    val bridge = lease?.bridge ?: GatewayBridge(client, scope)
    val proto = lease?.protocol ?: GatewayProtocolSender(client)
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
    var dm: VoiceBusinessService? = null
    val coord = CandidateCoordinator(
        config, arbiter, LocalChainRunner { awaitCancellation() }, CloudRunner { speech.run(it, "voice") },
        resultListener = com.autovoice.voiceengine.request.ResultListener { id, result -> dm?.onTurnResult(id, result) },
        onTurnConfirmed=speech::commitStreamingTurn,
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
        lease?.close()
        owner?.close() ?: bridge.close()
        scope.cancel()
        client.disconnect()
        // The factory owns a separate dispatcher. Do not keep the test JVM
        // alive for its idle timeout or hide a stuck worker by forcing exit.
        if (owner != null) {
            val transport = Snapshot.read(client, "transport")!!
            val factoryHttp = Snapshot.read(transport, "client") as OkHttpClient
            factoryHttp.dispatcher.executorService.shutdown()
            factoryHttp.connectionPool.evictAll()
        }
    }
}
suspend fun eventually(ok:()->Boolean) = withTimeout(5000) {
    while (!ok()) {
        if (loading) {
            java.util.concurrent.locks.LockSupport.parkNanos(200000)
            kotlinx.coroutines.yield()
        } else delay(5)
    }
}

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
    val segmentA = checkNotNull(p.bridge.segmentForTurn(a))
    val beforeB = System.nanoTime()
    p.hold(b)
    val oldSegments = listOf(segmentA, checkNotNull(p.bridge.segmentForTurn(b)))
    // A third, admitted speech turn supersedes text B. Both held LLM calls are now obsolete.
    val sid = p.sid()
    val voice = p.name+"voice"
    p.speech.beginStreamingTurn(voice) {true}
    p.speech.appendStreamingAudio(ByteArray(3200))
    p.speech.commitStreamingTurn(voice)
    p.speech.finishStreamingTurn(voice) { true }
    val answer = withTimeout(5000) {p.speech.run(ByteArray(3200), p.name+"voice")}
    check((answer as TextReply).text=="done")
    check(p.sid()==sid)
    val old = listOf(a, b).map{waiting.getValue("hold"+it)}
    println("OBS "+p.name+" old LLM futures cancelled="+old.map{it.isCancelled})
    old.forEach{it.complete(SReply.ofText("late"))}
    check(old.all{it.isDone})

    p.barrier("after-old")
    if (compat && negotiated) {
        eventually { p.received.count { it.type == "turn_terminal" } == 2 }
        val controls = p.received.filter { it.type == "turn_terminal" }
        for ((i, id) in listOf(a,b).withIndex()) {
            val body = controls[i].payload
            expect(body["requestId"].asString == id && body["utteranceId"].asString == id &&
                body["segmentId"].asString == oldSegments[i] && body["reason"].asString == "SUPERSEDED",
                "control=$i exactCorrelation")
        }
    }
    // Direct channel drive without DM confirmation. For silent servers measure the
    // independent deadline from before B's commit. Preserve the original baseline probe.
    if (Snapshot.hasWaitRegistry(p) && !negotiated) {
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
    if (compat) {
        expect(p.received.count { it.type == "turn_terminal" } == if (negotiated) 2 else 0,
            "negotiated=$negotiated $counts next=$next")
        if (!newClient) {
            expect(!cleared && Snapshot.reservations(p)==2 && Snapshot.slots(p)==2 && next=="BUSY",
                "KNOWN legacy client retains A/B and rejects D")
            return
        }
        if (negotiated) expect(cleared && elapsed <= 1000 && p.failures.isEmpty(), "terminal cleanup within 1s")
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
        p.speech.finishStreamingTurn(a) { true }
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
        if (compat && replay && !newServer) {
            expect(p.replies(a)==1 && p.replies(b)==0 && cancelCount==1 && reason.get()!=null,
                "KNOWN legacy reverse cancellation $counts revoked=${reason.get()}")
            return
        }
        expect(p.replies(a)==1 && p.replies(b)==1 && rb.size==1 && reason.get()==null &&
            cancelCount==0 && !future.isCancelled && b !in p.failures,
            "$counts revoked=${reason.get()} cancelled=${future.isCancelled}")
    }
}
suspend fun testPcm() {
    Peer().use{p->
        p.begin()
        if (loading) track(Snapshot.registrations().keys.single()!!)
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
            p.config, race, local, producer, recognitionGate=gate, onTurnConfirmed=route::commitStreamingTurn, cloudText=p.nlu
        )
        suspend fun say(id: String, slow: Boolean) {
            coord.beginCapture(id,1)
            route.beginStreamingTurn(id,1)
            val pcm = ByteArray(32000) {if (slow) 42 else 1}
            repeat(10) {route.appendStreamingAudio(pcm.copyOfRange(it*3200, it*3200+3200))}
            coord.confirmTurn(id)
            val submitted = java.util.concurrent.atomic.AtomicBoolean()
            route.finishStreamingTurn(id) { submitted.get() }
            check(coord.appendCloudSegment(id, pcm))
            check(coord.submitTurn(id, ByteArray(32)) { submitted.set(true) })
            if (slow) {
                // Hybrid may emit pending before ASR has even started the model.
                eventually { id in p.pending && waiting.containsKey("holdaudio${id.drop(1)}") }
            } else {
                eventually { id !in Snapshot.sinks(recognizer) && refs.containsKey(id) && p.replies(id)==1 }
            }
        }

        try {
            say("v0", false)
            if (loading) {
                val jobs = mutableListOf<Job>()
                fun remember() {
                    val owner = Snapshot.read(coord, "confirmed")!!
                    jobs.add(Snapshot.read(owner, "job") as Job)
                }
                for (i in 1..1000) {
                    say("v$i", true)
                    remember()
                    val id = "t$i"
                    check(coord.reserveText(id, "hold$id").name=="ACCEPTED")
                    coord.confirmTurn(id)
                    check(coord.commitText(id))
                    eventually { id in p.pending && waiting.containsKey("hold$id") }
                    remember()
                    waiting.remove("holdaudio$i")!!.complete(SReply.ofText("late"))
                    if (i > 1) waiting.remove("holdt${i-1}")!!.complete(SReply.ofText("late"))
                    if (i == 500) histogram("peak")
                }
                say("v1001", false)
                waiting.remove("holdt1000")!!.complete(SReply.ofText("late"))
                p.barrier("last")
                withTimeout(1000) { jobs.joinAll() }
                jobs.clear()
                histogram("quiet")
                diagnostic("quietHeap","GC.heap_dump",File("$evidence.quiet.hprof").absolutePath)
                val bytes = (1..1000).sumOf { refs.getValue("v$it").get()?.size ?: 0 }
                expect(bytes == 0 && Snapshot.sinks(recognizer).isEmpty() && Snapshot.uploads(p).isEmpty() &&
                    Snapshot.slots(p)==0 && Snapshot.map(coord,"textRequests").isEmpty() &&
                    p.received.count { it.type=="reply" } == 2,
                    "retired=2000 joined=2000 oldPCM=$bytes slots=${Snapshot.slots(p)} uploads=${Snapshot.uploads(p).size}")
                return
            }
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

suspend fun testClose(mode: String = variant) {
    ttsBegun = CountDownLatch(1)
    ttsRelease = CountDownLatch(1)
    streamEntered = CountDownLatch(1)
    lateMode = mode
    val p = Peer()
    try {
        p.begin()
        if (!loading) p.barrier("registered")
        val pool = Snapshot.ttsPool()
        eventually { pool.activeCount == 0 }
        val completed = pool.completedTaskCount
        val before = Snapshot.registrations().size
        check(before == 1)
        val w = if (loading) track(Snapshot.registrations().keys.single()!!) else null
        if (mode != "control") {
            p.proto.tts("sample", "late", stream=mode=="stream")
            check(ttsBegun.await(5, TimeUnit.SECONDS))
            check((streamEntered.count == 0L) == (mode == "stream"))
        }
        if (loading && tracked.size == 15000) histogram("peak")
        p.close()
        eventually { Snapshot.registrations().isEmpty() && Snapshot.connections().isEmpty() }
        val retired = Snapshot.registrations().size
        ttsRelease.countDown()
        if (mode != "control") eventually { pool.completedTaskCount > completed }
        val after = Snapshot.registrations().size
        if (loading) {
            eventually { drained(w!!) && quota().isEmpty() && pool.activeCount == 0 }
            check(after == 0 && Snapshot.connections().isEmpty())
        } else expect(after==0 && Snapshot.connections().isEmpty(), "registrations=$before,$retired,$after")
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

suspend fun ledger(path: String) {
    val settlements = mutableListOf<String>()
    Peer().use { p ->
        p.begin()
        checkNotNull(p.lease)
        p.owner!!.acquire().close()
        check((p.text.run("text", "fast") as TextReply).text == "done")
        settlements += "text"
        val sourceEpoch = p.client.javaClass.getMethod("getConnectionEpoch").invoke(p.client)
        check((p.speech.run(ByteArray(3200), "voice") as TextReply).text == "done")
        settlements += "voice"
        p.barrier("end")
        eventually { Probe.complete() && Snapshot.slots(p) == 0 }
        val orders = Probe.orders.entries.associate { "s" + wireSegments.getValue(it.key) to it.value }
        File("$path.observed.json").writeText(json.toJson(mapOf(
            "grace" to Probe.timers, "sourceEpoch" to sourceEpoch, "orders" to orders, "writer" to Probe.rows, "settlements" to settlements,
            "actions" to p.received.count { it.payload["kind"]?.asString == "action" },
            "slots" to Snapshot.slots(p))))
    }
}

fun main(args: Array<String>) {
    val (backend, id, mode, path) = args
    variant = mode
    loading = mode == "load"
    compat = args.getOrNull(4) == "compat"
    newClient = compat && args[5].lowercase().toBooleanStrict()
    newServer = compat && args[6].lowercase().toBooleanStrict()
    val provider = if (backend == "classic") classic else hybrid
    println("OBS provider=${provider.javaClass.name}")
    val online = if (id == "TURN-02") observeCancels(provider) else provider
    val timed = id == "IO-07" || id == "BASE-01"
    val nlu = if (timed) NluService { CompletableFuture() } else NluService.NONE
    handler = VoiceGatewayHandler(online, tts, nlu, SessionRegistry(),
        GatewayOptions.builder().safetyTimeoutMs(if (backend=="classic") 15000 else 45000).apply {
            if (timed) nluGraceMs(1)
            if (loading) authEnabled(true).authDevices((0..31).associate { "lab$it" to "synthetic" })
            if (enabled) javaClass.getMethod("turnTerminalEnabled", Boolean::class.javaPrimitiveType).invoke(this, true)
        }.build())
    val ctx = SpringApplication.run(LocalConfigWs::class.java, "--server.address=127.0.0.1",
        "--server.port=0", "--spring.main.banner-mode=off", "--logging.level.root=ERROR") as ServletWebServerApplicationContext
    port = ctx.webServer.port
    try {
        runBlocking {
            withTimeout(if (loading) 3500000 else if (id == "WAIT-01") 80_000 else 20_000) {
                if (loading) load(id, path) else when (id) {
                    "BASE-01" -> ledger(path)
                    "WAIT-01" -> Peer().use { if (mode == "dm") checkDm(it) else testTurns(it) }
                    "WIRE-05" -> Peer().use { reconnect(it) }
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
        agentRuntime.close()
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
        ctx.close()
        File("$path.frames.json").writeText(json.toJson(frames))
        File("$path.trace.json").writeText(json.toJson(events))
    }
    println("PASS")
}

suspend fun reconnect(p: Peer) {
    p.begin()
    check(p.client.supportsCapability("turn_terminal_v1") == negotiated)
    p.hold("old")
    p.client.disconnect()
    eventually { Snapshot.connections().isEmpty() }
    p.begin()
    check(p.client.supportsCapability("turn_terminal_v1") == negotiated)
    p.hold("new")
    waiting.getValue("holdold").complete(SReply.ofText("late"))
    var next = p.coord.reserveText("d", "next").name
    if (!newClient) {
        // The baseline leaves the disconnected request committed. Preserve the
        // original BUSY result before completing the *current* request and retrying.
        val counts = "reservations=${Snapshot.reservations(p)} slots=${Snapshot.slots(p)}"
        expect(next == "BUSY" && Snapshot.reservations(p) == 2 && Snapshot.slots(p) == 2,
            "KNOWN legacy disconnect $counts firstD=$next")
        waiting.getValue("holdnew").complete(SReply.ofText("current"))
        eventually { p.replies("new") == 1 && Snapshot.reservations(p) == 1 }
        next = p.coord.reserveText("d", "next").name
    }
    expect(next == "ACCEPTED", "D after available capacity=$next")
    check(p.coord.commitText("d"))
    eventually { p.replies("d")==1 }
    if (newClient) waiting.getValue("holdnew").complete(SReply.ofText("late"))
    p.barrier("end")
    val controls = p.received.filter { it.type=="turn_terminal" }
    val expectedReplies = if (newClient) listOf("d") else listOf("new", "d")
    val replies = p.received.filter { it.type == "reply" }.map { it.payload["requestId"]?.asString }
    val hellos = frames.filter { it["type"]=="hello" }
    val ready = frames.filter { it["type"]=="ready" }
    expect(hellos.size==2 && ready.size==2 && hellos.all { it["terminal"]==offer } &&
        ready.all { it["terminal"]==negotiated } && replies == expectedReplies &&
        controls.size==(if (negotiated) 1 else 0) &&
        (!negotiated || controls.single().payload["requestId"].asString=="new"),
        "generations=${ready.size} offer=$offer enabled=$enabled negotiated=$negotiated controls=${controls.size} D=1")
}

private class FakeEngine(private val coord: CandidateCoordinator) : EngineDialoguePort {
    override fun restartRecognitionForWake(doa: Int) = startRecognition(doa)
    override fun cancelText(requestId: String) = coord.cancelText(requestId)
    override fun confirmTurn(recordId: String) = coord.confirmTurn(recordId)
    override fun releaseReplyText(recordId: String) = Unit
    override fun startRecognition(doa: Int) = EngineCommandResult.Accepted
    override fun stopRecognition(doa: Int) = EngineCommandResult.Accepted
    override fun reserveText(requestId: String, text: String) = coord.reserveText(requestId, text)
    override fun commitText(requestId: String) = coord.commitText(requestId)
    override fun setRoute(route: MicrophoneRoute) = Unit
    override fun registerRecognitionListener(listener: RecognitionListener) = Registration {}
    override fun registerSemanticListener(listener: SemanticListener) = Registration {}
}

private class RecordingOutput : TtsOutput {
    override val speaking = kotlinx.coroutines.flow.MutableStateFlow(false)
    val spoken = CopyOnWriteArrayList<Pair<String, String>>()
    val unexpected = CopyOnWriteArrayList<String>()

    override fun speak(turnId: String, text: String) { spoken += turnId to text }
    override fun play(turnId: String, reply: AudioReply) { unexpected += turnId }
    override fun playStream(turnId: String, reply: StreamingAudioReply, onComplete: (AudioStreamEnd) -> Unit) {
        unexpected += turnId
    }
    override fun playRealtimeStream(
        token: RealtimePlaybackToken,
        reply: StreamingAudioReply,
        onComplete: (AudioStreamEnd) -> Unit,
    ) { unexpected += "realtime" }
    override fun stop(reason: PlaybackInterruptionReason) = Unit
}

suspend fun checkDm(p:Peer) {
    p.begin()
    val sid=p.sid()
    val output=RecordingOutput()
    val admitted=CopyOnWriteArrayList<String>()
    val business=java.util.concurrent.atomic.AtomicInteger()
    val dm = VoiceBusinessService(
        output, BusinessHandler { business.incrementAndGet(); error("unexpected") }, p.scope,
        engine = FakeEngine(p.coord), onTurnAdmitted = { admitted.add(it) }
    )
    p.dm=dm
    try {
        check(dm.submitText("holda").name=="ACCEPTED")
        eventually { admitted[0] in p.pending && "holda" in waiting.keys }
        val a=admitted[0]
        val segA=checkNotNull(p.bridge.segmentForTurn(a))
        val t=System.nanoTime()
        check(dm.submitText("holdb").name=="ACCEPTED")
        eventually {p.bridge.segmentForTurn(a)==null && Snapshot.reservations(p)==1}
        val ab=(System.nanoTime()-t)/1000000
        val b=admitted[1]
        eventually { b in p.pending && "holdb" in waiting.keys }
        val segB=checkNotNull(p.bridge.segmentForTurn(b))
        val c="voice"
        dm.conversation.beginCapture(c)
        dm.conversation.openCapture(c)
        p.coord.beginCapture(c)
        p.speech.beginStreamingTurn(c){true}
        val pcm=ByteArray(3200)
        p.speech.appendStreamingAudio(pcm)
        check(p.bridge.segmentForTurn(b)==segB)
        val t2=System.nanoTime()
        dm.onAsrTurnEstablished(c,RecognitionSource.LOCAL)
        eventually {p.bridge.segmentForTurn(b)==null && Snapshot.reservations(p)==0}
        val bc=(System.nanoTime()-t2)/1000000
        check(ab<=1000 && bc<=1000)
        val submitted = java.util.concurrent.atomic.AtomicBoolean()
        p.speech.finishStreamingTurn(c) { submitted.get() }
        check(p.coord.appendCloudSegment(c,pcm))
        check(p.coord.submitTurn(c,pcm){ submitted.set(true); dm.conversation.onInputFinalized(c) })
        eventually {output.spoken.any{it.first==c}}
        waiting.getValue("holda").complete(SReply.ofText("late"))
        waiting.getValue("holdb").complete(SReply.ofText("late"))
        p.barrier("after-late")
        check(dm.submitText("next").name=="ACCEPTED")
        eventually {output.spoken.size==2 && Snapshot.slots(p)==0 && Snapshot.reservations(p)==0}
        check(admitted.size==4 && admitted[2]==c && output.spoken.map{it.first}==admitted.drop(2))
        check(p.received.none{it.type=="reply" && it.payload["segmentId"]?.asString in listOf(segA,segB)})
        check(output.unexpected.isEmpty() && p.failures.isEmpty() && business.get()==0 && p.sid()==sid)
        println("OBS DM abMs=$ab bcMs=$bc admissions=4 spoken=${output.spoken.size} errors=${p.failures.size} actions=${business.get()} reservations=${Snapshot.reservations(p)} slots=${Snapshot.slots(p)}")
    } finally {dm.close()}
}
