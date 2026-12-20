package review

import com.autovoice.voicecore.TextReply
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import com.google.gson.JsonParser
import kotlinx.coroutines.*
import org.springframework.web.socket.WebSocketSession

@Volatile var loading = false
lateinit var evidence: String
val tracked = mutableListOf<java.lang.ref.WeakReference<Any>>()
fun track(session: Any): Any {
    val writer = Snapshot.read(Snapshot.registrations()[session]!!, "writer")!!
    for (obj in listOf(session, writer, Snapshot.connections()[session]!!))
        tracked.add(java.lang.ref.WeakReference(obj))
    return writer
}
fun quota() = Snapshot.map(Snapshot.read(Snapshot.read(handler,"handshake")!!,"connectionQuota")!!,"active")
fun snapshot(w: Any) = w.javaClass.getDeclaredMethod("snapshot").apply { isAccessible=true }.invoke(w)
fun drained(w: Any): Boolean {
    val s = snapshot(w)
    return Snapshot.read(s,"writerAlive")==false && Snapshot.read(s,"bytes")==0 && Snapshot.read(s,"frames")==0
}
fun diagnostic(name: String, vararg command: String): String {
    val file = File("$evidence.$name.txt")
    val child = ProcessBuilder(System.getProperty("java.home")+"/bin/jcmd.exe",
        ProcessHandle.current().pid().toString(), *command).redirectErrorStream(true).redirectOutput(file).start()
    check(child.waitFor(30, TimeUnit.SECONDS) && child.exitValue()==0)
    return file.readText()
}
fun histogram(stage: String) {
    diagnostic(stage,"GC.class_histogram")
    val turns = Snapshot.read(handler,"turns")!!
    val cache = listOf("acceptedTextRequests","completedTurns").map { Snapshot.map(turns,it).size }
    println("OBS stage=$stage textAndTurnCaches=$cache")
    if (stage=="ttl") check(cache.all { it==0 })
    println("OBS stage=$stage registered="+Snapshot.registrations().size+" connections="+Snapshot.connections().size+
        " quota="+quota().size+" tracked="+tracked.size+" alive="+tracked.count { it.get()!=null })
}

// After warmup, stop reading before the large send. No latch or delay on the server write path.
class Slow(val index: Int) : AutoCloseable {
    private val socket = java.net.Socket().apply {
        receiveBufferSize = 4096
        soTimeout = 5000
        connect(java.net.InetSocketAddress("127.0.0.1", review.port), 5000)
    }
    fun handshake() {
        val out = java.io.DataOutputStream(socket.getOutputStream())
        val input = java.io.DataInputStream(socket.getInputStream())
        val key = java.util.Base64.getEncoder().encodeToString(java.security.SecureRandom().generateSeed(16))
        out.writeBytes("GET /normal HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nUpgrade: websocket\r\n"+
            "Connection: Upgrade\r\nSec-WebSocket-Key: $key\r\nSec-WebSocket-Version: 13\r\n\r\n")
        val headers = StringBuilder()
        while (!headers.endsWith("\r\n\r\n")) headers.append(input.readUnsignedByte().toChar())
        check(headers.startsWith("HTTP/1.1 101"))
        exchange("hello", mapOf("client" to "lab", "protocolVersion" to "1.2",
            "deviceId" to "lab$index", "authToken" to "synthetic"), "ready")
        session = Snapshot.connections().entries.single { Snapshot.read(it.value!!,"deviceId")=="lab$index" }.key!!
        w = track(session)
    }
    fun warm() = exchange("tts_request", mapOf("text" to "barrier","segmentId" to "warm$index"), "tts_response")
    private fun exchange(type: String, body: Map<String,String>, expected: String) {
        val out = java.io.DataOutputStream(socket.getOutputStream())
        val input = java.io.DataInputStream(socket.getInputStream())
        val hello = json.toJson(mapOf("type" to type,"payload" to
            body)).toByteArray()
        out.writeByte(129)
        if (hello.size<126) out.writeByte(128+hello.size) else { out.writeByte(254); out.writeShort(hello.size) }
        val mask = java.security.SecureRandom().generateSeed(4)
        out.write(mask)
        hello.forEachIndexed { i,b -> out.writeByte(b.toInt() xor mask[i%4].toInt()) }
        check(input.readUnsignedByte()==129)
        val n = input.readUnsignedByte()
        val ready = input.readNBytes(if (n==126) input.readUnsignedShort() else n)
        check(JsonParser.parseString(String(ready)).asJsonObject["type"].asString==expected)
    }
    override fun close() = socket.close()
    lateinit var session: Any
    lateinit var w: Any
    var start = 0L
    suspend fun block() {
        val link = Snapshot.read(handler,"downlink")!!
        val send = link.javaClass.getDeclaredMethod("send", WebSocketSession::class.java,String::class.java,Map::class.java)
        send.isAccessible = true
        val payload = mapOf("text" to "x".repeat(4000000))
        repeat(8) {
            eventually { Snapshot.read(snapshot(w),"frames")==0 }
            start = System.nanoTime()
            send.invoke(link,session,"pending",payload)
            delay(250)
            println("OBS fill="+snapshot(w))
            if (blocked()) {
                start = Snapshot.read(Snapshot.read(w,"active")!!,"admitted") as Long
                println("OBS slow=$index priorFrames=$it "+snapshot(w))
                return
            }
        }
        error("socket never saturated")
    }
    fun blocked(): Boolean {
        val thread = Snapshot.read(w,"writer") as Thread
        return thread.stackTrace.any { it.methodName=="sendMessage" } && Snapshot.read(snapshot(w),"inFlight")==true
    }
    suspend fun verify(): Boolean {
        fun ms() = (System.nanoTime()-start)/1000000
        while (ms()<11000 && (Snapshot.registrations().containsKey(session) || Snapshot.connections().containsKey(session))) delay(2)
        val detached = ms()
        val removed = !Snapshot.registrations().containsKey(session) && !Snapshot.connections().containsKey(session)
        println("OBS device=$index detachedMs=$detached "+snapshot(w))
        while (ms()<15000 && !drained(w)) delay(2)
        val elapsed = ms()
        val ok = removed && detached in 10000..11000 && drained(w) && elapsed<=15000 &&
            Snapshot.read(snapshot(w),"cause").toString()=="TIMEOUT"
        println("OBS device=$index checkedMs=$elapsed drainedByDeadline=$ok "+snapshot(w))
        return ok
    }
}

var lateWriters = 0

suspend fun slowPair(pair: List<Slow>, dumps: Boolean, body: suspend ()->Unit) = coroutineScope {
    try {
        pair.forEach { it.block() }
        eventually { pair.all { it.blocked() } }
        val checks = pair.map { async { it.verify() } }
        if (dumps) withContext(Dispatchers.IO) {
            repeat(3) {
                check(pair.all { it.blocked() })
                diagnostic("threads$it","Thread.dump_to_file",File("$evidence.$it.threads").absolutePath)
            }
            histogram("peak")
        }
        body()
        check(pair.all { it.blocked() }) { "sample extended past blocked writes" }
        if (!checks.awaitAll().all { it }) {
            lateWriters++
            if (dumps) {
                diagnostic("overdue","Thread.dump_to_file",File("$evidence.overdue.threads").absolutePath)
                histogram("overdue")
                diagnostic("blockedHeap","GC.heap_dump",File("$evidence.overdue.hprof").absolutePath)
            }
        }
    } finally { pair.forEach { it.close() } }
    for (i in 30..31) Peer(device="lab$i").use { it.begin(); it.barrier("reconnected$i") }
}

suspend fun load(id: String, path: String) {
    evidence = path
    check(System.getProperty("t14.loopback")=="true")
    val identity = diagnostic("identity","VM.command_line")
    check("review.TurnLifecycleITKt" in identity && path in identity && "-Dt14.loopback=true" in identity)
    val recording = jdk.jfr.Recording(jdk.jfr.Configuration.getConfiguration("profile"))
    recording.maxSize = 128L*1024*1024
    recording.start()
    try {
        histogram("idle")
        when(id) {
            "IO-04" -> slowPair((30..31).map { Slow(it).apply { handshake() } }, true) { Peer().use { it.begin(); it.barrier("healthy") } }
            "IO-06" -> repeat(10000) {
                testClose(listOf("success","failure","stream")[it%3])
                if (it==4999) histogram("midpoint")
                if (it%1000==999) println("OBS closed="+(it+1))
            }
            "WAIT-07" -> testPcm()
            "IO-07" -> perf()
            else -> error(id)
        }
        eventually { Snapshot.connections().isEmpty() && Snapshot.registrations().isEmpty() && quota().isEmpty() }
        histogram("closed")
        delay(125000)
        histogram("ttl")
        if (id=="WAIT-07" || id=="IO-06" || id=="IO-04")
            diagnostic("live","GC.heap_dump",File("$path.live.hprof").absolutePath)
        println("OBS IO-04 overdue pairs=$lateWriters")
        expect(lateWriters==0,"transport retirement deadline")
        expect(tracked.none { it.get()!=null }, "physicalRemaining="+tracked.count { it.get()!=null })
    } finally {
        recording.stop()
        recording.dump(File("$path.jfr").toPath())
        recording.close()
    }
}



@Volatile var measuring: ConcurrentLinkedQueue<String>? = null

// Exercise the production timer adapter on the same two gateway-arbiter workers.
// One 1 ms timer per measured submission, including the virtual-thread dispatch.
fun timer(): com.autovoice.server.arbitration.ArbiterScheduler {
    val c = Class.forName("com.autovoice.server.gateway.TurnDeadline")
    val deadline = c.declaredConstructors.single().apply { isAccessible=true }
        .newInstance(System.nanoTime()+TimeUnit.MINUTES.toNanos(5),java.util.function.LongSupplier(System::nanoTime))
    return c.getDeclaredMethod("bound",ScheduledExecutorService::class.java).apply { isAccessible=true }
        .invoke(deadline,Snapshot.read(handler,"scheduler")) as com.autovoice.server.arbitration.ArbiterScheduler
}

fun quantiles(ns: List<Long>): List<Long> {
    val sorted = ns.sorted()
    return listOf(50,95,99).map { sorted[(it*sorted.size+99)/100-1] }
}

suspend fun group(label: String): List<Long> = coroutineScope {
    val stressed = label.endsWith("B")
    val peers = List(30) { Peer(device="lab$it") }
    val pair = (30..31).map { Slow(it) }
    val rows = ConcurrentLinkedQueue<String>()
    val writes = ConcurrentLinkedQueue<String>()
    val clock = timer()
    val os = java.lang.management.ManagementFactory.getOperatingSystemMXBean() as com.sun.management.OperatingSystemMXBean
    fun gc() = java.lang.management.ManagementFactory.getGarbageCollectorMXBeans().sumOf { it.collectionTime }
    suspend fun batch(seq: Int, sample: Boolean) = coroutineScope {
        peers.mapIndexed { i, peer -> async(Dispatchers.Default) {
            val id = "$label-$seq-$i"
            val tick = CompletableDeferred<Long>()
            val due = System.nanoTime()+1000000
            clock.schedule(1) { tick.complete(maxOf(0L,System.nanoTime()-due)) }
            val start = System.nanoTime()
            val result = peer.text.run(id,"fast")
            val elapsed = System.nanoTime()-start
            check((result as TextReply).text=="done")
            val lag = tick.await()
            if (sample) rows.add("$seq,$i,$lag,$elapsed")
        } }.awaitAll()
    }
    try {
        peers.forEach { it.begin() }
        Snapshot.registrations().keys.forEach { track(it!!) }
        pair.forEach { it.handshake() }
        check(quota().size==32)
        val warm = System.nanoTime()
        repeat(120) {
            batch(it,false)
            pair.forEach { it.warm() }
            delay(maxOf(1L, (warm+(it+1)*500000000L-System.nanoTime())/1000000+1))
        }
        check(System.nanoTime()-warm>=60000000000L)
        suspend fun collect() {
            check(Snapshot.registrations().size==32 && quota().size==32)
            val cpu = os.processCpuTime
            val start = System.nanoTime()
            val before = gc()
            measuring = writes
            try {
                repeat(334) { batch(120+it,true) }
            } finally {
                measuring = null
                println("OBS $label n="+rows.size+" missing="+(10020-rows.size)+" cpuNs="+(os.processCpuTime-cpu)+
                    " gcMs="+(gc()-before)+" elapsedNs="+(System.nanoTime()-start))
            }
            check(Snapshot.registrations().size==32 && writes.size>=10020)
            for (p in peers.take(30)) {
                p.barrier("end")
                val replies = p.received.filter { it.type=="reply" }
                check(replies.size==454 && p.received.none { it.type=="error" })
                check(replies.map { it.payload["segmentId"].asString }.distinct().size==454)
            }
        }
        if (stressed) slowPair(pair,false) { collect() } else collect()
        check(rows.size==10020)
        val lag = quantiles(rows.map { it.split(',')[2].toLong() })
        val end = quantiles(rows.map { it.substringAfterLast(',').toLong() })
        println("OBS $label lagNs=$lag endNs=$end")
        lag
    } finally {
        pair.forEach { it.close() }
        peers.forEach { it.close() }
        File("$evidence.$label.csv").printWriter().use { out ->
            out.println("seq,device,lagNs,endNs")
            rows.forEach(out::println)
        }
        File("$evidence.$label.writes.csv").printWriter().use { out ->
            out.println("queueNs,writeNs,activeBytes,queuedBytes")
            writes.forEach(out::println)
        }
        eventually { Snapshot.registrations().isEmpty() && quota().isEmpty() }
    }
}

suspend fun perf() {
    var pass = true
    for ((index,order) in listOf("AB","BA","AB").withIndex()) {
        val samples = order.toList().associateWith { group("$index$it") }
        val diff = samples.getValue('B').zip(samples.getValue('A')) { b,a -> b-a }
        println("OBS pair=$index deltaNs=$diff")
        if (diff[1]>20000000 || diff[2]>50000000) pass = false
    }
    expect(pass, "timer gate=$pass")
}