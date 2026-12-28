package com.autovoice.common.telemetry

import com.autovoice.common.api.TelemetryStages

import com.autovoice.common.invite.UploadHeaders
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * TelemetryClient JVM 单测（T6）：MockWebServer 假扮数据平台，断言
 * POST /api/telemetry/round 的 body（utteranceId/sessionId/deviceId/source/events）、
 * POST /api/telemetry/audio 的 multipart 表单；失败静默（500 不抛）、
 * utteranceId 对不上不收包、enabled=false 全 no-op。
 */
class TelemetryClientTest {

    private lateinit var server: MockWebServer
    private lateinit var okHttp: OkHttpClient
    private val clients = mutableListOf<TelemetryClient>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private fun client(
        enabled: Boolean = true,
        clock: () -> Long = System::currentTimeMillis,
        v2Enabled: Boolean = false,
        elapsedMs: (() -> Long)? = null,
        appFlavor: String? = null,
        appVersion: String? = null,
        configVersion: String? = null,
        networkType: (() -> String?)? = null,
        diskBuffer: RingDiskBuffer? = null,
    ): TelemetryClient =
        TelemetryClient(
            okHttp = okHttp,
            baseUrl = "http://localhost:${server.port}",
            deviceId = "demo-1",
            scope = scope,
            source = "button",
            enabled = enabled,
            clock = clock,
            elapsedMs = elapsedMs,
            deviceModel = "Xiaomi 14",
            appFlavor = appFlavor,
            appVersion = appVersion,
            configVersion = configVersion,
            networkType = networkType,
            v2Enabled = v2Enabled,
            diskBuffer = diskBuffer,
            diagnosticConsent = { true },
            audioConsent = { true },
        ).also(clients::add)

    private fun gunzip(bytes: ByteArray): String {
        val output = java.io.ByteArrayOutputStream()
        java.util.zip.GZIPInputStream(bytes.inputStream()).use { input -> input.copyTo(output) }
        return output.toString(Charsets.UTF_8.name())
    }

    @Test fun engineAdapterPreservesRoundOrderingAndLatePlaybackIdentity() {
        repeat(3) { server.enqueue(MockResponse().setResponseCode(200)) }
        val client = client()
        client.onSessionId("s")
        val port = client.engineTelemetry()
        port.begin("turn", "button")
        val stages = listOf(TelemetryStages.UTTERANCE_START, TelemetryStages.VAD_START,
            TelemetryStages.VAD_START, TelemetryStages.VAD_END, TelemetryStages.VAD_END,
            TelemetryStages.DEVICE_ARBITER_RECEIVED, TelemetryStages.DEVICE_ARBITER_WON)
        stages.forEach { port.record(it, "info", mapOf("route" to "cloud", "reason" to "priority")) }
        port.recordFor("turn", TelemetryStages.TTS_PLAY_START, "info", mapOf("source" to "network", "event" to "start"))
        port.uploadAudio("turn", byteArrayOf(1, 2))
        port.end("turn", null)
        port.begin("next", "wake")
        port.recordFor("turn", TelemetryStages.TTS_PLAY_END, "info", mapOf("source" to "network", "event" to "completed"))
        val requests = List(3) { requireNotNull(server.takeRequest(5, TimeUnit.SECONDS)) }.associateBy { it.path }
        assertTrue("/api/telemetry/audio" in requests)
        val round = JSONObject(requests.getValue("/api/telemetry/round").body.readUtf8())
        assertEquals("turn", round.getString("utteranceId"))
        assertEquals("s", round.getString("sessionId"))
        val events = round.getJSONArray("events")
        assertEquals(stages + TelemetryStages.TTS_PLAY_START, (0 until events.length()).map { events.getJSONObject(it).getString("stage") })
        assertTrue(events.getJSONObject(1).getLong("tsMs") <= events.getJSONObject(3).getLong("tsMs"))
        assertEquals("cloud", events.getJSONObject(5).getJSONObject("payload").getString("route"))
        assertEquals("priority", events.getJSONObject(6).getJSONObject("payload").getString("reason"))
        val play = events.getJSONObject(7)
        assertEquals("info", play.getString("level"))
        assertEquals("network", play.getJSONObject("payload").getString("source"))
        assertEquals("start", play.getJSONObject("payload").getString("event"))
        val late = JSONObject(requests.getValue("/api/telemetry/events").body.readUtf8())
        assertEquals("turn", late.getString("utteranceId"))
        val end = late.getJSONArray("events").getJSONObject(0)
        assertEquals(TelemetryStages.TTS_PLAY_END, end.getString("stage"))
        assertEquals("info", end.getString("level"))
        assertEquals("network", end.getJSONObject("payload").getString("source"))
        assertEquals("completed", end.getJSONObject("payload").getString("event"))
        assertTrue(end.getLong("tsMs") > 0)
    }

    @Test fun navigationOutcomeUsesSessionAtPlanTime() {
        server.enqueue(MockResponse().setResponseCode(200))
        val client = client()
        client.onSessionId("first")
        val record = requireNotNull(client.navigationOperationRecorder())
        client.onSessionId("next")
        record("navigation-one", "plan", "succeeded", 125)
        val body = JSONObject(requireNotNull(server.takeRequest(5, TimeUnit.SECONDS)).body.readUtf8())
        assertEquals("first", body.getString("sessionId"))
        assertEquals("navigation", body.getString("source"))
        val event = body.getJSONArray("events").getJSONObject(0)
        assertEquals("navigation_operation", event.getString("stage"))
        assertEquals(125, event.getJSONObject("payload").getInt("durationMs"))
    }

    @Test fun consentDefaultsOffAndAudioIsSeparate() {
        val url = server.url("/").toString()
        val off = TelemetryClient(okHttp, url, "id", scope, "button").also(clients::add)
        off.begin("private")
        off.end("private")
        off.uploadAudio("private", byteArrayOf(1))
        off.heartbeat()
        val diagnostics = TelemetryClient(okHttp, url, "id", scope, "button",
            diagnosticConsent = { true }).also(clients::add)
        diagnostics.uploadAudio("no-audio", byteArrayOf(1))
        assertNull(server.takeRequest(300, TimeUnit.MILLISECONDS))
    }

    @Test fun revocationCancelsProofAndQueuedRoundsBeforeReenable() {
        val started = java.util.concurrent.CountDownLatch(1)
        val count = java.util.concurrent.atomic.AtomicInteger()
        val client = TelemetryClient(okHttp, server.url("/").toString(), "id", scope, "button",
            v2Enabled = false, diagnosticConsent = { true }, uploadHeaders = { _, _ ->
                if (count.incrementAndGet() == 1) {
                    started.countDown()
                    kotlinx.coroutines.awaitCancellation()
                }
                UploadHeaders(mapOf("DPoP" to "fresh", "Authorization" to "DPoP test"))
            }).also(clients::add)
        server.enqueue(MockResponse())
        for (id in listOf("old", "queued")) {
            client.begin(id)
            client.end(id)
        }
        assertTrue(started.await(5, TimeUnit.SECONDS))
        client.revokeConsent()
        client.begin("new")
        client.end("new")
        val request = requireNotNull(server.takeRequest(5, TimeUnit.SECONDS))
        assertEquals("fresh", request.getHeader("DPoP"))
        assertEquals("new", JSONObject(request.body.readUtf8()).getString("utteranceId"))
        assertNull(server.takeRequest(300, TimeUnit.MILLISECONDS))
    }

    @Test fun proofsAreFreshAndNeverFollowRedirectsOrAutomaticRetries() {
        val count = java.util.concurrent.atomic.AtomicInteger()
        val client = TelemetryClient(okHttp, server.url("/").toString(), "id", scope, "button",
            v2Enabled = false, diagnosticConsent = { true }, uploadHeaders = { method, url ->
                assertEquals("POST", method)
                assertTrue(url.endsWith("/api/telemetry/round"))
                UploadHeaders(mapOf("DPoP" to count.incrementAndGet().toString(), "Authorization" to "DPoP test"))
            }).also(clients::add)
        server.enqueue(MockResponse().setResponseCode(302).addHeader("Location", "/wrong"))
        server.enqueue(MockResponse().setResponseCode(503).addHeader("Retry-After", "0"))
        server.enqueue(MockResponse())
        for (index in 1..2) {
            client.begin("turn")
            client.end("turn")
            val request = requireNotNull(server.takeRequest(5, TimeUnit.SECONDS))
            assertEquals(index.toString(), request.getHeader("DPoP"))
            assertEquals("/api/telemetry/round", request.path)
        }
        assertNull(server.takeRequest(300, TimeUnit.MILLISECONDS))
    }

    @BeforeEach
    fun setUp() {
        server = MockWebServer()
        server.start()
        okHttp = OkHttpClient()
    }

    @AfterEach
    fun tearDown() {
        clients.forEach(TelemetryClient::close)
        clients.clear()
        server.shutdown()
        okHttp.dispatcher.executorService.shutdown()
    }

    @Test
    fun `end posts round with collected events`() {
        server.enqueue(MockResponse().setResponseCode(200))
        val client = client()
        client.onSessionId("srv-sess-1")
        client.begin("utt-1")
        client.record("vad", "info", mapOf("bytes" to 1600, "durationMs" to 50))
        client.record("device_arbiter", "info", mapOf("route" to "local", "reason" to "cloud_won"))
        client.end("utt-1")

        val req = server.takeRequest(5, TimeUnit.SECONDS)
        assertNotNull(req, "end 应 POST /api/telemetry/round")
        assertEquals("POST", req!!.method)
        assertEquals("/api/telemetry/round", req.path)
        assertTrue(req.getHeader("Content-Type")!!.startsWith("application/json"))

        val body = JSONObject(req.body.readUtf8())
        assertEquals("utt-1", body.getString("utteranceId"))
        assertEquals("srv-sess-1", body.getString("sessionId"))
        assertEquals("demo-1", body.getString("deviceId"))
        assertEquals("button", body.getString("source"))
        assertTrue(body.getLong("startMs") > 0, "startMs 应为 begin 时刻")
        assertTrue(body.getLong("endMs") >= body.getLong("startMs"), "endMs 不得早于 startMs")

        val events = body.getJSONArray("events")
        assertEquals(2, events.length(), "begin 后 record 的事件应按序入包")
        val vad = events.getJSONObject(0)
        assertEquals("vad", vad.getString("stage"))
        assertEquals("info", vad.getString("level"))
        assertEquals(1600, vad.getJSONObject("payload").getInt("bytes"))
        val arbiter = events.getJSONObject(1)
        assertEquals("device_arbiter", arbiter.getString("stage"))
        assertEquals("cloud_won", arbiter.getJSONObject("payload").getString("reason"))
    }

    @Test
    fun `clock injection stamps server-synced timestamps`() {
        server.enqueue(MockResponse().setResponseCode(200))
        var now = 1_000_000L
        val client = client(clock = { now })
        client.onSessionId("srv-sess-1")
        client.begin("utt-1")
        now = 1_000_100L
        client.record("vad", "info", mapOf("bytes" to 1600))
        now = 1_000_200L
        client.end("utt-1")

        val req = server.takeRequest(5, TimeUnit.SECONDS)
        val body = JSONObject(req!!.body.readUtf8())
        assertEquals(1_000_000L, body.getLong("startMs"), "startMs 应取 clock 值（时钟同步换算后）")
        assertEquals(1_000_200L, body.getLong("endMs"), "endMs 应取 clock 值")
        val events = body.getJSONArray("events")
        assertEquals(1, events.length())
        assertEquals(1_000_100L, events.getJSONObject(0).getLong("tsMs"), "事件 tsMs 应取 clock 值")
    }

    @Test
    fun `events recorded before begin are dropped`() {
        server.enqueue(MockResponse().setResponseCode(200))
        val client = client()
        client.record("vad", "info", mapOf("bytes" to 1))
        client.begin("utt-1")
        client.end("utt-1")

        val req = server.takeRequest(5, TimeUnit.SECONDS)
        assertNotNull(req)
        val events = JSONObject(req!!.body.readUtf8()).getJSONArray("events")
        assertEquals(0, events.length(), "begin 之前的事件不得进入本轮")
    }

    /**
     * T7 评审 C1：recordFor 在轮未关闭且 utteranceId 匹配时并入 round events
     * （随 end() 一并 POST，tts_play 落入本轮）。
     */
    @Test
    fun `recordFor merges into open round when utteranceId matches`() {
        server.enqueue(MockResponse().setResponseCode(200))
        val client = client()
        client.begin("utt-1")
        client.recordFor("utt-1", "tts_play_end", "info", mapOf("source" to "network"))
        client.end("utt-1")

        val req = server.takeRequest(5, TimeUnit.SECONDS)
        assertNotNull(req, "end 应 POST /api/telemetry/round")
        assertEquals("/api/telemetry/round", req!!.path)
        val events = JSONObject(req.body.readUtf8()).getJSONArray("events")
        assertEquals(1, events.length(), "匹配轮的 recordFor 事件应进 round 包")
        val e = events.getJSONObject(0)
        assertEquals("tts_play_end", e.getString("stage"))
        assertEquals("info", e.getString("level"))
        assertEquals("network", e.getJSONObject("payload").getString("source"))
        assertTrue(e.getLong("tsMs") > 0)
    }

    @Test
    fun `barge-in keeps old and new telemetry rounds isolated`() {
        server.enqueue(MockResponse().setResponseCode(200))
        server.enqueue(MockResponse().setResponseCode(200))
        val client = client()
        client.begin("utt-old")
        client.recordFor("utt-old", "old-event", "info", emptyMap())
        client.begin("utt-new")
        client.record("new-event", "info", emptyMap())
        client.recordFor("utt-old", "old-late", "warn", emptyMap())
        client.end("utt-old")
        client.end("utt-new")

        val bodies = List(2) {
            JSONObject(server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8())
        }.associateBy { it.getString("utteranceId") }
        assertEquals(
            listOf("old-event", "old-late"),
            (0 until bodies.getValue("utt-old").getJSONArray("events").length()).map {
                bodies.getValue("utt-old").getJSONArray("events").getJSONObject(it).getString("stage")
            },
        )
        assertEquals(
            "new-event",
            bodies.getValue("utt-new").getJSONArray("events").getJSONObject(0).getString("stage"),
        )
    }

    @Test
    fun `abandoned overlapping rounds close with their own identity and reason`() {
        server.enqueue(MockResponse().setResponseCode(200))
        server.enqueue(MockResponse().setResponseCode(200))
        val client = client()
        client.begin("old")
        client.begin("new")
        client.recordFor("old", "late-old-event", "warn", emptyMap())
        client.finishOpenRounds("dialogue_reset")

        val bodies = List(2) {
            JSONObject(server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8())
        }.associateBy { it.getString("utteranceId") }
        assertEquals(2, bodies.size)
        assertEquals("late-old-event", bodies.getValue("old").getJSONArray("events").getJSONObject(0).getString("stage"))
        for (body in bodies.values) {
            val events = body.getJSONArray("events")
            assertEquals("dialogue_reset", events.getJSONObject(events.length() - 1)
                .getJSONObject("payload").getString("reason"))
        }
    }

    /**
     * T7 评审 C1：轮已关闭（current=null）后的迟到事件 → 直接 POST 单事件到
     * /api/telemetry/events（服务端按 utterance_id 汇合到已有 round，不新建轮）。
     */
    @Test
    fun `recordFor posts single event to events endpoint when round closed`() {
        server.enqueue(MockResponse().setResponseCode(200)) // round POST
        server.enqueue(MockResponse().setResponseCode(200)) // /events POST
        val client = client()
        client.begin("utt-1")
        client.end("utt-1")
        assertNotNull(server.takeRequest(5, TimeUnit.SECONDS), "round 应先收包")

        client.recordFor("utt-1", "tts_play_end", "error", mapOf("source" to "system", "result" to "failed"))
        val req = server.takeRequest(5, TimeUnit.SECONDS)
        assertNotNull(req, "轮关闭后的迟到事件应 POST /api/telemetry/events")
        assertEquals("/api/telemetry/events", req!!.path)
        val body = JSONObject(req.body.readUtf8())
        assertEquals("utt-1", body.getString("utteranceId"))
        val events = body.getJSONArray("events")
        assertEquals(1, events.length())
        val e = events.getJSONObject(0)
        assertEquals("tts_play_end", e.getString("stage"))
        assertEquals("error", e.getString("level"))
        assertEquals("failed", e.getJSONObject("payload").getString("result"))
        assertTrue(e.getLong("tsMs") > 0)
    }

    /**
     * T7 评审 C1：current 轮存在但 utteranceId 不匹配（跨轮迟到事件）→ 不并入当前轮，
     * 直传 /api/telemetry/events 并按事件自己的 utteranceId 归属。
     */
    @Test
    fun `recordFor with mismatched utteranceId goes to events endpoint not round`() {
        server.enqueue(MockResponse().setResponseCode(200)) // /events POST
        server.enqueue(MockResponse().setResponseCode(200)) // round POST
        val client = client()
        client.begin("utt-1")
        client.recordFor("utt-2", "tts_play_end", "info", mapOf("source" to "network"))
        client.end("utt-1")

        // 两个请求先后到达（顺序不依赖：HTTP 异步），按 path 区分
        val req1 = server.takeRequest(5, TimeUnit.SECONDS)
        val req2 = server.takeRequest(5, TimeUnit.SECONDS)
        val requests = listOf(req1, req2)
        assertTrue(requests.all { it != null }, "应发出 round POST 与 /events POST 各一次")
        val roundReq = requests.first { it!!.path == "/api/telemetry/round" }!!
        val eventsReq = requests.first { it!!.path == "/api/telemetry/events" }!!
        val roundEvents = JSONObject(roundReq.body.readUtf8()).getJSONArray("events")
        assertEquals(0, roundEvents.length(), "不匹配的 recordFor 不得进当前轮")
        assertEquals("utt-2", JSONObject(eventsReq.body.readUtf8()).getString("utteranceId"))
    }

    @Test
    fun `end with mismatched utteranceId does not post`() {
        val client = client()
        client.begin("utt-1")
        client.end("utt-2") // 与 begin 的 utteranceId 不一致：不收包

        assertNull(server.takeRequest(500, TimeUnit.MILLISECONDS), "utteranceId 不匹配不得 POST")
    }

    @Test
    fun `events keep session record and monotonic seq including late recordFor events`() {
        server.enqueue(MockResponse().setResponseCode(200))
        server.enqueue(MockResponse().setResponseCode(200))
        val client = client(clock = { 100L })
        client.onSessionId("session-identity")
        client.begin("record-identity")
        client.record("first", "info", mapOf("n" to 1))
        client.record("second", "info", mapOf("n" to 2))
        client.end("record-identity")
        client.recordFor("record-identity", "late", "info", mapOf("n" to 3))

        val requests = listOf(
            requireNotNull(server.takeRequest(5, TimeUnit.SECONDS)),
            requireNotNull(server.takeRequest(5, TimeUnit.SECONDS)),
        )
        val round = requests.first { it.path == "/api/telemetry/round" }
        val late = requests.first { it.path == "/api/telemetry/events" }
        val roundBody = JSONObject(round.body.readUtf8())
        assertEquals("record-identity", roundBody.getString("recordId"))
        assertEquals("session-identity", roundBody.getString("sessionId"))
        val roundEvents = roundBody.getJSONArray("events")
        assertEquals(2, roundEvents.length())
        assertEquals(0L, roundEvents.getJSONObject(0).getLong("seq"))
        assertEquals(1L, roundEvents.getJSONObject(1).getLong("seq"))
        assertEquals("session-identity", roundEvents.getJSONObject(0).getString("sessionId"))
        assertEquals("record-identity", roundEvents.getJSONObject(0).getString("recordId"))

        val lateBody = JSONObject(late.body.readUtf8())
        assertEquals("record-identity", lateBody.getString("recordId"))
        assertEquals("session-identity", lateBody.getString("sessionId"))
        val lateEvent = lateBody.getJSONArray("events").getJSONObject(0)
        assertEquals(2L, lateEvent.getLong("seq"))
        assertEquals("late", lateEvent.getString("stage"))
    }

    @Test
    fun `failed round upload is silent`() {
        server.enqueue(MockResponse().setResponseCode(500))
        val client = client()
        client.begin("utt-1")
        client.record("vad", "info", mapOf("bytes" to 1600))
        client.end("utt-1")

        // 500 响应照常发出请求；失败仅 Log.w，绝不抛（这里能执行到断言即证明静默）
        val req = server.takeRequest(5, TimeUnit.SECONDS)
        assertNotNull(req, "服务端 500 时仍应发出请求且不抛异常")
        assertEquals("/api/telemetry/round", req!!.path)
    }

    @Test
    fun `uploadAudio posts multipart with utteranceId and pcm`() {
        server.enqueue(MockResponse().setResponseCode(200))
        val client = client()
        client.uploadAudio("utt-1", ByteArray(8) { it.toByte() })

        val req = server.takeRequest(5, TimeUnit.SECONDS)
        assertNotNull(req, "uploadAudio 应 POST /api/telemetry/audio")
        assertEquals("POST", req!!.method)
        assertEquals("/api/telemetry/audio", req.path)
        assertTrue(req.getHeader("Content-Type")!!.startsWith("multipart/form-data"), "应为 multipart 表单")
        val bodyText = req.body.readUtf8()
        assertTrue(bodyText.contains("name=\"utteranceId\""), "multipart 应含 utteranceId 表单字段")
        assertTrue(bodyText.contains("name=\"deviceId\""), "multipart 应含设备 ID 供诊断窗口匹配")
        assertTrue(bodyText.contains("demo-1"), "multipart 应携带设备 ID")
        assertTrue(bodyText.contains("utt-1"), "表单应携带 utteranceId 值")
        assertTrue(bodyText.contains("filename=\"utt-1.pcm\""), "音频文件名应为 <utteranceId>.pcm")
        assertTrue(bodyText.contains("application/octet-stream"), "PCM 内容类型应为 application/octet-stream")
    }

    @Test
    fun `disabled client is no-op`() {
        val client = client(enabled = false)
        client.onSessionId("srv-sess-1")
        client.begin("utt-1")
        client.record("vad", "info", mapOf("bytes" to 1600))
        client.recordFor("utt-1", "tts_play_end", "info", mapOf("source" to "network"))
        client.end("utt-1")
        client.uploadAudio("utt-1", ByteArray(4))

        assertNull(server.takeRequest(300, TimeUnit.MILLISECONDS), "enabled=false 时不得发出任何请求")
    }

    // ---- Telemetry 2.0 -------------------------------------------------------------------

    private val leftoverRequests = mutableListOf<okhttp3.mockwebserver.RecordedRequest>()

    private fun takeRequest(path: String): okhttp3.mockwebserver.RecordedRequest {
        val buffered = leftoverRequests.indexOfFirst { it.path == path }
        if (buffered >= 0) return leftoverRequests.removeAt(buffered)
        repeat(8) {
            val request = server.takeRequest(5, TimeUnit.SECONDS) ?: throw AssertionError("missing $path")
            if (request.path == path) return request
            leftoverRequests.add(request)
        }
        throw AssertionError("no request to $path")
    }

    private fun v2Envelope(request: okhttp3.mockwebserver.RecordedRequest): JSONObject {
        assertEquals("gzip", request.getHeader("Content-Encoding"), "v2 ingest 必须 gzip 上报")
        return JSONObject(gunzip(request.body.readByteArray()))
    }

    @Test
    fun `v2 envelope carries metadata dual clocks phase span and entry type`() {
        server.enqueue(MockResponse().setResponseCode(200)) // v1 round
        server.enqueue(MockResponse().setResponseCode(202)) // v2 ingest
        var now = 1_000_000L
        var mono = 500L
        val client = client(
            v2Enabled = true,
            clock = { now },
            elapsedMs = { mono },
            appFlavor = "open",
            appVersion = "1.5.0",
            configVersion = "cfg-abc",
            networkType = { "wifi" },
        )
        client.onSessionId("session-v2")
        client.begin("turn-v2", "wake")
        now = 1_000_100L; mono = 600L
        client.record("utterance_start", "info", mapOf("source" to "recording_start"))
        client.record("vad_start", "info", emptyMap())
        now = 1_000_200L; mono = 700L
        client.record("vad", "info", mapOf("bytes" to 10, "durationMs" to 50))
        now = 1_000_300L; mono = 800L
        client.record("execute", "info", mapOf(
            "domain" to "vehicle", "operationId" to "climate.set", "result" to "applied",
            "intent" to "vehicle/climate",
        ))
        now = 1_000_500L; mono = 1_000L
        client.recordFor("turn-v2", "tts_play_start", "info", emptyMap())
        now = 1_000_900L; mono = 1_400L
        client.recordFor("turn-v2", "tts_play_end", "info", mapOf("event" to "completed"))
        now = 1_001_000L; mono = 1_500L
        client.end("turn-v2", "completed")

        val legacy = takeRequest("/api/telemetry/round")
        val legacyBody = JSONObject(legacy.body.readUtf8())
        assertEquals("wake", legacyBody.getString("source"), "v1 source 也必须使用真实 entryType")
        val legacyEvents = legacyBody.getJSONArray("events")
        assertEquals("wake", legacyEvents.getJSONObject(0).getJSONObject("payload").getString("entryType"))

        val request = takeRequest("/api/v2/telemetry/ingest")
        val body = v2Envelope(request)
        assertEquals(2, body.getInt("schemaVersion"))
        assertEquals("demo-1", body.getString("deviceId"))
        assertEquals("Xiaomi 14", body.getString("deviceModel"))
        assertEquals("open", body.getString("appFlavor"))
        assertEquals("1.5.0", body.getString("appVersion"))
        assertEquals("cfg-abc", body.getString("configVersion"))
        assertEquals("wifi", body.getString("networkType"))
        val health = body.getJSONObject("clientHealth")
        assertTrue(health.has("seqStart") && health.has("seqEnd"), "clientHealth 必须带 seq 区间")
        assertEquals(1L, health.getLong("seqStart"), "首轮 device_seq 从 1 开始")
        assertEquals(1L, health.getLong("seqEnd"), "turn envelope seqStart == seqEnd == new device_seq")
        assertEquals(health.getLong("seqStart"), health.getLong("seqEnd"))
        assertEquals(0, health.getInt("droppedJson"))
        assertEquals(0, health.getInt("droppedAudio"))
        assertTrue(health.has("bufferedRounds"))

        val events = body.getJSONArray("events")
        assertEquals(7, events.length())
        fun find(stage: String, occurrence: Int = 0): JSONObject {
            var seen = 0
            for (i in 0 until events.length()) {
                val event = events.getJSONObject(i)
                if (event.getString("stage") == stage) {
                    if (seen == occurrence) return event
                    seen++
                }
            }
            throw AssertionError("missing $stage")
        }
        for (i in 0 until events.length()) {
            val event = events.getJSONObject(i)
            assertEquals("turn-v2", event.getString("turnId"))
            assertEquals("session-v2", event.getString("sessionId"))
            assertEquals("client", event.getString("emitter"))
            assertEquals("turn-v2:client:$i", event.getString("eventUid"), "eventUid 必须确定性 turnId:emitter:seq")
            assertTrue(event.has("eventEpochMs"))
            assertTrue(event.has("payload"))
        }
        val start = find("utterance_start")
        assertEquals("point", start.getString("phase"))
        assertEquals(1_000_100L, start.getLong("eventEpochMs"))
        assertEquals(600L, start.getLong("deviceMonoMs"))
        assertEquals("wake", start.getJSONObject("payload").getString("entryType"))
        assertEquals("wake", start.getJSONObject("payload").getString("entry_type"))
        assertEquals("start", find("vad_start").getString("phase"))
        assertEquals("start", find("tts_play_start").getString("phase"))
        val vad = find("vad")
        assertEquals("end", vad.getString("phase"), "legacy vad 是 phase=end 的尾点锚")
        assertEquals(50, vad.getInt("durationMs"))
        assertEquals(700L, vad.getLong("deviceMonoMs"))
        val execute = find("execute")
        assertEquals("applied", execute.getString("result"))
        assertEquals("vehicle", execute.getString("domain"))
        assertEquals("climate.set", execute.getString("operationId"))
        val playStart = find("tts_play_start")
        val playEnd = find("tts_play_end")
        assertEquals(playStart.getString("spanId"), playEnd.getString("spanId"), "start/end 共享 spanId")
        assertEquals(400, playEnd.getInt("durationMs"), "无 payload duration 时用 span 差值")
        val finished = find("turn_finished")
        assertEquals("wake", finished.getJSONObject("payload").getString("entryType"))
        assertEquals("completed", finished.getJSONObject("payload").getString("reason"))
    }

    @Test
    fun `late recordFor events also go to v2 with the same turn identity and next seq`() {
        server.enqueue(MockResponse().setResponseCode(200))
        server.enqueue(MockResponse().setResponseCode(202))
        val client = client(v2Enabled = true, elapsedMs = { 42L })
        client.onSessionId("session-late")
        client.begin("turn-late", "text")
        client.record("utterance_start", "info", emptyMap())
        client.end("turn-late", "done")
        val round = v2Envelope(takeRequest("/api/v2/telemetry/ingest"))
        assertEquals(2, round.getJSONArray("events").length(), "utterance_start + turn_finished")

        server.enqueue(MockResponse().setResponseCode(200))
        server.enqueue(MockResponse().setResponseCode(202))
        client.recordFor("turn-late", "tts_play_end", "error", mapOf("event" to "failed", "result" to "failed"))
        val late = JSONObject(takeRequest("/api/telemetry/events").body.readUtf8())
        val lateEvent = late.getJSONArray("events").getJSONObject(0)
        assertEquals(2, lateEvent.getInt("seq"))

        val envelope = v2Envelope(takeRequest("/api/v2/telemetry/ingest"))
        val event = envelope.getJSONArray("events").getJSONObject(0)
        assertEquals("turn-late", event.getString("turnId"))
        assertEquals("session-late", event.getString("sessionId"))
        assertEquals("turn-late:client:2", event.getString("eventUid"))
        assertEquals("failed", event.getString("result"))
        assertEquals(42L, event.getLong("deviceMonoMs"))
        val health = envelope.getJSONObject("clientHealth")
        assertEquals(0L, health.getLong("seqStart"), "非轮次/迟到事件 seq 发送 0,0")
        assertEquals(0L, health.getLong("seqEnd"), "迟到事件不新增轮次 seq")
    }

    @Test
    fun `navigation recorder propagates trigger turnId and links v2 domain operation`() {
        server.enqueue(MockResponse().setResponseCode(202))
        val client = client(v2Enabled = true, elapsedMs = { 999L })
        client.onSessionId("nav-session")
        val record = requireNotNull(client.navigationOperationRecorder { "turn-nav" })
        record("navigation-sample-1", "plan", "succeeded", 125)

        val request = takeRequest("/api/v2/telemetry/ingest")
        assertNull(server.takeRequest(300, TimeUnit.MILLISECONDS), "v2 开启时不再用假 round id 发 v1 导航 round")
        val envelope = v2Envelope(request)
        val events = envelope.getJSONArray("events")
        val nav = events.getJSONObject(0)
        assertEquals("navigation_operation", nav.getString("stage"))
        assertEquals("turn-nav", nav.getString("turnId"))
        assertEquals("nav-session", nav.getString("sessionId"))
        assertEquals("navigation", nav.getString("domain"))
        assertEquals("plan", nav.getString("operationId"))
        assertEquals("succeeded", nav.getString("result"))
        assertEquals(125, nav.getInt("durationMs"))
        assertEquals(999L, nav.getLong("deviceMonoMs"))
        assertEquals("navigation-sample-1:client:0", nav.getString("eventUid"))
        assertEquals("plan", nav.getJSONObject("payload").getString("operation"))
        val feedback = events.getJSONObject(1)
        assertEquals("first_feedback", feedback.getString("stage"))
        assertEquals("turn-nav", feedback.getString("turnId"))
        assertEquals("navigation_start", feedback.getJSONObject("payload").getString("anchor"))
    }

    @Test
    fun `navigation without trigger turnId is a system level v2 event`() {
        server.enqueue(MockResponse().setResponseCode(202))
        val client = client(v2Enabled = true)
        client.onSessionId("nav-session")
        val record = requireNotNull(client.navigationOperationRecorder())
        record("navigation-sample-2", "plan", "failed", 50)

        val envelope = v2Envelope(takeRequest("/api/v2/telemetry/ingest"))
        val nav = envelope.getJSONArray("events").getJSONObject(0)
        assertTrue(!nav.has("turnId") || nav.isNull("turnId"), "未知 turnId 不得使用假 round id")
        assertEquals("navigation", nav.getString("domain"))
        assertEquals("plan", nav.getString("operationId"))
        assertEquals("failed", nav.getString("result"))
        assertEquals(1, envelope.getJSONArray("events").length(), "系统级导航失败不产生 first_feedback")
    }

    @Test
    fun `first feedback is recorded at most once per turn`() {
        server.enqueue(MockResponse().setResponseCode(200))
        server.enqueue(MockResponse().setResponseCode(202))
        val client = client(v2Enabled = true, elapsedMs = { 10L })
        client.begin("turn-fb", "followup")
        client.record("utterance_start", "info", emptyMap())
        client.recordFor("turn-fb", "first_feedback", "info", mapOf("anchor" to "stream_caption"))
        client.recordFor("turn-fb", "first_feedback", "info", mapOf("anchor" to "execute_applied"))
        client.record("first_feedback", "info", mapOf("anchor" to "tts_play_start"))
        client.end("turn-fb")
        val legacy = JSONObject(takeRequest("/api/telemetry/round").body.readUtf8())
        val legacyEvents = legacy.getJSONArray("events")
        val firstFeedbackCount = (0 until legacyEvents.length()).count {
            legacyEvents.getJSONObject(it).getString("stage") == "first_feedback"
        }
        assertEquals(1, firstFeedbackCount)
        val envelope = v2Envelope(takeRequest("/api/v2/telemetry/ingest"))
        val events = envelope.getJSONArray("events")
        val v2Count = (0 until events.length()).count { events.getJSONObject(it).getString("stage") == "first_feedback" }
        assertEquals(1, v2Count)
    }

    @Test
    fun `tts play interrupted gets explicit barge in type`() {
        server.enqueue(MockResponse().setResponseCode(200))
        server.enqueue(MockResponse().setResponseCode(202))
        val client = client(v2Enabled = true)
        client.begin("turn-barge", "wake")
        client.recordFor("turn-barge", "tts_play_interrupted", "warn", mapOf("reason" to "new_turn"))
        client.recordFor("turn-barge", "tts_play_interrupted", "warn", mapOf("reason" to "interaction_closed"))
        client.end("turn-barge")
        val envelope = v2Envelope(takeRequest("/api/v2/telemetry/ingest"))
        val events = envelope.getJSONArray("events")
        assertEquals("user_barge_in", events.getJSONObject(0).getJSONObject("payload").getString("bargeInType"))
        assertEquals("system_preempted", events.getJSONObject(1).getJSONObject("payload").getString("bargeInType"))
    }
}
