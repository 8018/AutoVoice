package com.autovoice.common.telemetry

import com.autovoice.common.invite.UploadHeaders
import com.autovoice.common.GatewayConnectionOwner
import com.autovoice.common.api.SpeechAsrListener
import com.autovoice.voicecore.CloudConfig
import com.autovoice.voicecore.TextReply
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TelemetryUploadDispatcherTest {
    @Test fun blockedDiagnosticUploadAllowsPcmCompletionAndDownlinkAcrossLeases() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val started = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val dispatcher = TelemetryUploadDispatcher(scope, object : TelemetryTransport {
            override suspend fun postRound(round: TelemetryRoundPayload) = 200
            override suspend fun postEvents(batch: TelemetryEventBatch) = 200
            override suspend fun postAudio(utteranceId: String, deviceId: String?, pcm: ByteArray): Int {
                started.complete(Unit)
                resume.await()
                return 200
            }
        })
        val server = MockWebServer()
        val received = CompletableDeferred<ByteArray>()
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            private var id = ""
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }
            override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) {
                received.complete(bytes.toByteArray())
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                val frame = JSONObject(text)
                when (frame.getString("type")) {
                    "hello" -> webSocket.send("""{"type":"ready","payload":{"sessionId":"s"}}""")
                    "audio_start" -> id = frame.getJSONObject("payload").getString("segmentId")
                    "audio_end" -> {
                        webSocket.send("""{"type":"asr_partial","payload":{"segmentId":"$id","text":"hello"}}""")
                        webSocket.send("""{"type":"reply","payload":{"segmentId":"$id","kind":"text","text":"ok"}}""")
                    }
                }
            }
        }))
        server.start()
        val owner = GatewayConnectionOwner(CloudConfig(enabled = true, gatewayUrl = "ws://localhost:${server.port}/", waitMs = 10), scope)
        val transcripts = Collections.synchronizedList(mutableListOf<String>())
        fun listener(name: String) = object : SpeechAsrListener {
            override fun onTurnEstablished(turnId: String) {}
            override fun onTranscript(text: String, isFinal: Boolean, turnId: String) {
                transcripts.add("$name:$turnId:$text")
            }
        }
        try {
            withTimeout(5000) {
                assertTrue(dispatcher.postAudio("diagnostic", "device", byteArrayOf(9)))
                started.await()
                val factory = owner.recognitionLeases {}
                factory.acquire().use {
                    it.ensureReady()
                    it.communication.subscribeAsr(listener("old"))
                }
                factory.acquire().use {
                    it.communication.subscribeAsr(listener("current"))
                    it.upload.beginStreamingTurn("turn")
                    it.upload.appendStreamingAudio(byteArrayOf(1, 2))
                    it.upload.finishStreamingTurn("turn") { true }
                    val reply = it.communication.requestAudio(byteArrayOf(), "turn")
                    assertEquals("ok", (reply as TextReply).text)
                    assertEquals(listOf<Byte>(1, 2), received.await().toList())
                    assertEquals(listOf("current:turn:hello"), transcripts.toList())
                    assertFalse(resume.isCompleted)
                    assertEquals(1, server.requestCount)
                }
            }
        } finally {
            resume.complete(Unit)
            dispatcher.close()
            owner.close()
            scope.cancel()
            server.shutdown()
        }
    }

    @Test
    fun `JSON queue is bounded, ordered, and drains after close`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val received = Collections.synchronizedList(mutableListOf<String>())
        val transport = object : TelemetryTransport {
            override suspend fun postRound(round: TelemetryRoundPayload): Int {
                firstStarted.complete(Unit)
                releaseFirst.await()
                received.add("round:${round.utteranceId}")
                return 200
            }

            override suspend fun postEvents(batch: TelemetryEventBatch): Int {
                received.add("events:${batch.utteranceId}")
                return 200
            }

            override suspend fun postAudio(utteranceId: String, deviceId: String?, pcm: ByteArray) = 200
        }
        try {
            val dispatcher = TelemetryUploadDispatcher(scope, transport, jsonCapacity = 1)
            assertTrue(dispatcher.postRound(round("first")))
            withTimeout(2_000) { firstStarted.await() }
            assertTrue(dispatcher.postEvents(batch("second")))
            assertFalse(dispatcher.postRound(round("overflow")))
            dispatcher.close()
            assertFalse(dispatcher.postEvents(batch("after-close")))
            releaseFirst.complete(Unit)
            withTimeout(2_000) {
                while (received.size < 2) delay(10)
            }
            assertEquals(listOf("round:first", "events:second"), received.toList())
        } finally {
            releaseFirst.complete(Unit)
            scope.cancel()
        }
    }

    @Test
    fun `blocked audio upload does not delay JSON`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val audioStarted = CompletableDeferred<Unit>()
        val releaseAudio = CompletableDeferred<Unit>()
        val jsonSent = CompletableDeferred<Unit>()
        val transport = object : TelemetryTransport {
            override suspend fun postRound(round: TelemetryRoundPayload): Int {
                jsonSent.complete(Unit)
                return 200
            }

            override suspend fun postEvents(batch: TelemetryEventBatch) = 200

            override suspend fun postAudio(utteranceId: String, deviceId: String?, pcm: ByteArray): Int {
                audioStarted.complete(Unit)
                releaseAudio.await()
                return 200
            }
        }
        try {
            val dispatcher = TelemetryUploadDispatcher(scope, transport)
            assertTrue(dispatcher.postAudio("utt", "device", byteArrayOf(1)))
            withTimeout(2_000) { audioStarted.await() }
            assertTrue(dispatcher.postRound(round("json")))
            withTimeout(2_000) { jsonSent.await() }
            dispatcher.close()
        } finally {
            releaseAudio.complete(Unit)
            scope.cancel()
        }
    }

    @Test
    fun `close cancels an unresponsive upload after grace period`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val transport = object : TelemetryTransport {
            override suspend fun postRound(round: TelemetryRoundPayload): Int {
                started.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    cancelled.complete(Unit)
                }
            }

            override suspend fun postEvents(batch: TelemetryEventBatch) = 200
            override suspend fun postAudio(utteranceId: String, deviceId: String?, pcm: ByteArray) = 200
        }
        try {
            val dispatcher = TelemetryUploadDispatcher(scope, transport, closeGraceMs = 25)
            assertTrue(dispatcher.postRound(round("waiting")))
            withTimeout(2_000) { started.await() }
            dispatcher.close()
            withTimeout(2_000) { cancelled.await() }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `v2 envelopes persist on failure and drain oldest first with health and seq continuity`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val dir = java.nio.file.Files.createTempDirectory("telemetry-dispatch").toFile()
        val buffer = RingDiskBuffer(dir, clock = { 1_000L })
        val healthByEvent = Collections.synchronizedMap(mutableMapOf<String, TelemetryClientHealth>())
        var failing = true
        val transport = object : TelemetryTransport {
            override suspend fun postRound(round: TelemetryRoundPayload) = 200
            override suspend fun postEvents(batch: TelemetryEventBatch) = 200
            override suspend fun postAudio(utteranceId: String, deviceId: String?, pcm: ByteArray) = 200
            override suspend fun postEnvelope(envelope: TelemetryEnvelopeV2, gzip: Boolean): Int {
                if (gzip.not()) return 400
                if (failing) return 503
                for (event in envelope.events) healthByEvent[event.eventUid] = envelope.clientHealth
                return 202
            }
        }
        try {
            val dispatcher = TelemetryUploadDispatcher(
                scope, transport, buffer = buffer,
                retryDelaysMs = listOf(25L, 50L, 100L), closeGraceMs = 2_000L,
            )
            assertTrue(dispatcher.postEnvelope(envelope("turn-1"), turn = true))
            assertTrue(dispatcher.postEnvelope(envelope("turn-2"), turn = true))
            withTimeout(3_000) { while (buffer.pendingTurns() < 2) delay(10) }
            assertEquals(2, buffer.pendingTurns(), "503 后离线轮次落盘")
            assertEquals("turn-1", buffer.peekOldest()?.envelope?.events?.first()?.turnId)
            assertEquals("turn-1", RingDiskBuffer(dir, clock = { 1_000L }).peekOldest()?.envelope?.events?.first()?.turnId, "重启可恢复")

            failing = false
            withTimeout(5_000) { while (buffer.pendingCount() > 0) delay(10) }
            assertEquals(listOf("turn-1:client:0", "turn-2:client:0"), healthByEvent.keys.toList(), "成功补传按最旧优先")
            val first = requireNotNull(healthByEvent["turn-1:client:0"])
            val second = requireNotNull(healthByEvent["turn-2:client:0"])
            assertEquals(1L, first.seqStart, "turn envelope carries inclusive new device_seq")
            assertEquals(1L, first.seqEnd)
            assertEquals(2L, second.seqStart, "设备 seq 连续分配")
            assertEquals(2L, second.seqEnd)
            assertTrue(first.bufferedRounds >= 2 && second.bufferedRounds >= 1)
            assertEquals(0, RingDiskBuffer(dir).pendingCount(), "成功后从磁盘移除")
            dispatcher.close()
        } finally {
            scope.cancel()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `oversized audio only increments persistent droppedAudio and never enters JSON buffer`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val buffer = RingDiskBuffer(null)
        val transport = object : TelemetryTransport {
            override suspend fun postRound(round: TelemetryRoundPayload) = 200
            override suspend fun postEvents(batch: TelemetryEventBatch) = 200
            override suspend fun postAudio(utteranceId: String, deviceId: String?, pcm: ByteArray) = 200
            override suspend fun postEnvelope(envelope: TelemetryEnvelopeV2, gzip: Boolean) = 202
        }
        try {
            val dispatcher = TelemetryUploadDispatcher(scope, transport, buffer = buffer)
            assertFalse(dispatcher.postAudio("turn", "device", ByteArray(1_920_001)))
            assertEquals(1L, buffer.droppedAudio())
            assertEquals(0, buffer.pendingCount())
            assertEquals(0, buffer.pendingTurns())
            dispatcher.close()
        } finally {
            scope.cancel()
        }
    }

    private val denied = """{"error":"invalid_token"}"""
    private fun failure(code: Int = 401, body: String = denied) = MockResponse().setResponseCode(code).setBody(body)
    private fun proof(value: String) = mapOf("DPoP" to value, "Authorization" to "DPoP synthetic")

    private fun loopback(test: suspend (MockWebServer, OkHttpClient) -> Unit) = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val client = OkHttpClient.Builder().callTimeout(5, TimeUnit.SECONDS).build()
            try {
                test(server, client)
            } finally {
                client.dispatcher.executorService.shutdown()
                client.connectionPool.evictAll()
            }
        }
    }

    @Test fun retryOnlyStructuredInvalidTokenWithSamePayloadAndNewProof() = loopback { server, client ->
        val refreshes = AtomicInteger()
        val transport = TelemetryTransport.create(client, server.url("/").toString(), { _, _ ->
            UploadHeaders(proof("old")) {
                refreshes.incrementAndGet()
                UploadHeaders(proof("new"))
            }
        })
        for ((status, body) in listOf(
            403 to denied, 401 to """{"error":"device_revoked"}""", 401 to """{"error":"invalid_proof"}""",
            401 to "invalid_token", 401 to "{error:'invalid_token'}", 401 to denied + "x",
            401 to """{"error":"unauthorized","error":"invalid_token"}""", 401 to denied + " ".repeat(4096),
        )) {
            server.enqueue(failure(status, body))
            assertEquals(status, transport.postEvents(batch("event")))
            server.takeRequest()
        }
        assertEquals(0, refreshes.get())
        suspend fun recover(call: suspend () -> Int) {
            server.enqueue(failure())
            server.enqueue(MockResponse().setResponseCode(204))
            assertEquals(204, call())
            val first = server.takeRequest()
            val next = server.takeRequest()
            assertEquals(first.path, next.path)
            assertEquals("old", first.getHeader("DPoP"))
            assertEquals("new", next.getHeader("DPoP"))
            if (first.path!!.endsWith("audio")) {
                for (request in listOf(first, next)) {
                    val body = request.body.readUtf8()
                    assertTrue(body.contains("event.pcm") && body.contains("audio-content"))
                }
            } else assertEquals(first.body.readByteString(), next.body.readByteString())
        }
        recover { transport.postRound(round("event")) }
        recover { transport.postEvents(batch("event")) }
        recover { transport.postAudio("event", "device", "audio-content".toByteArray()) }
        recover { transport.postEnvelope(envelope("event")) }
        assertEquals(4, refreshes.get())
    }

    @Test fun secondRejectionNeverReentersV2Backoff() = loopback { server, client ->
        val scope = CoroutineScope(SupervisorJob())
        val buffer = RingDiskBuffer(null)
        val invalidations = AtomicInteger()
        val transport = TelemetryTransport.create(client, server.url("/").toString(), { _, _ ->
            UploadHeaders(proof("old")) {
                UploadHeaders(proof("new"), invalidate = { invalidations.incrementAndGet() })
            }
        })
        try {
            val dispatcher = TelemetryUploadDispatcher(scope, transport, buffer = buffer, retryDelaysMs = listOf(0))
            for (code in listOf(401, 503)) {
                server.enqueue(failure())
                server.enqueue(failure(code))
                val expected = buffer.droppedJson() + 1
                assertTrue(dispatcher.postEnvelope(envelope("event-$code"), true))
                withTimeout(5_000) { while (buffer.droppedJson() < expected) delay(10) }
                assertEquals(0, buffer.pendingCount())
            }
            assertEquals(1, invalidations.get())
            assertEquals(4, server.requestCount)
        } finally {
            scope.cancel()
        }
    }

    @Test fun noRenewalIfConsentOrIdentityChangedDuringFirstAttempt() = loopback { server, client ->
        val renewals = AtomicInteger()
        for (withdraw in listOf(true, false)) {
            val allowed = AtomicBoolean(true)
            val current = AtomicBoolean(true)
            val intercepted = client.newBuilder().addNetworkInterceptor { chain ->
                chain.proceed(chain.request()).also {
                    if (withdraw) allowed.set(false) else current.set(false)
                }
            }.build()
            val transport = TelemetryTransport.create(intercepted, server.url("/").toString(), { _, _ ->
                UploadHeaders(proof("old"), current::get) {
                    renewals.incrementAndGet()
                    UploadHeaders(proof("new"))
                }
            }) { allowed.get() }
            val count = server.requestCount
            server.enqueue(failure())
            val result = runCatching { transport.postEvents(batch("event")) }
            assertTrue(result.exceptionOrNull() is UploadRejected)
            assertEquals(count + 1, server.requestCount)
            assertEquals(0, renewals.get())
        }
    }

    @Test fun queuedRetryRechecksIdentityAndConsentAtDispatch() = loopback { server, client ->
        for (withdraw in listOf(true, false)) {
            val permitted = AtomicBoolean(true)
            val current = AtomicBoolean(true)
            val queued = client.newBuilder().addInterceptor { chain ->
                if (chain.request().header("DPoP") == "new") {
                    if (withdraw) permitted.set(false) else current.set(false)
                }
                chain.proceed(chain.request())
            }.build()
            val transport = TelemetryTransport.create(queued, server.url("/").toString(), { _, _ ->
                UploadHeaders(proof("old"), current::get) { UploadHeaders(proof("new"), current::get) }
            }) { permitted.get() }
            server.enqueue(failure())
            val count = server.requestCount
            val result = runCatching { transport.postAudio("event", null, byteArrayOf(1)) }
            assertTrue(result.exceptionOrNull() is UploadRejected)
            assertEquals(count + 1, server.requestCount)
        }
    }

    private fun round(id: String) = TelemetryRoundPayload(id, "session", "device", "button", 1, 2, emptyList())

    private fun batch(id: String) = TelemetryEventBatch(id, emptyList())

    private fun envelope(turnId: String) = TelemetryEnvelopeV2(
        deviceId = "device",
        events = listOf(
            TelemetryEventV2(
                eventUid = "$turnId:client:0", turnId = turnId, sessionId = "session",
                stage = "execute", eventEpochMs = 1L, payload = mapOf("result" to "applied"),
            ),
        ),
    )
}
