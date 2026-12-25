package com.autovoice.app

import com.autovoice.common.SpeechPosition
import com.autovoice.common.GatewayBusinessSpeechChannel
import com.autovoice.common.GatewayProtocolSender
import com.autovoice.gatewayclient.GatewayClient
import com.autovoice.voicecore.TextReply
import com.autovoice.voicecore.session.CloudRequestFailedException
import com.autovoice.voiceengine.RecognitionGate
import com.autovoice.voiceengine.api.arbiter.DecisionSink
import com.google.gson.Gson
import com.google.gson.JsonObject
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class GatewayBusinessSpeechChannelTest {
    @Test
    fun `queued streaming audio is not uploaded after recognition stops`() = runBlocking {
        val http = OkHttpClient()
        val client = GatewayClient("ws://127.0.0.1:1/ws", http, Gson())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val bridge = speechBridgeFixture(client, DecisionSink {}, scope)
        val gate = RecognitionGate().apply { startRecognition() }
        val enteredReady = CompletableDeferred<Unit>()
        val releaseReady = CompletableDeferred<Unit>()
        var locationCalls = 0
        val speech = GatewayBusinessSpeechChannel(
            client, bridge, GatewayProtocolSender(client), scope,
            ensureReady = {
                enteredReady.complete(Unit)
                releaseReady.await()
            },
            sessionId = { "session-1" },
            location = { locationCalls++; null },
            onTransportFailure = { _, _ -> },
            clearReplyText = {},
        )
        try {
            speech.beginStreamingTurn("turn-1", gate.admitInput().let { permit -> { gate.accepts(permit) } })
            speech.appendStreamingAudio(byteArrayOf(1, 2, 3, 4))
            withTimeout(2_000) { enteredReady.await() }
            gate.stopRecognition()
            // Claim the result before the sender can recheck its permit.
            val result = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { speech.run(byteArrayOf(), "turn-1") }
            }
            releaseReady.complete(Unit)
            val failure = withTimeout(2_000) { result.await() }.exceptionOrNull()
            assertTrue(failure is CloudRequestFailedException) { "unexpected result: $failure" }
            assertFalse(gate.recognitionEnabled)
            assertEquals(1, locationCalls, "VAD snapshots location even when the queued upload is later rejected")
        } finally {
            speech.close()
            scope.cancel()
            client.disconnect()
            http.dispatcher.executorService.shutdown()
        }
    }

    @Test
    fun `finalized streaming reply survives a newer upload and stop all`() = runBlocking {
        val server = MockWebServer()
        val sentTypes = ConcurrentLinkedQueue<String>()
        val payloads = ConcurrentLinkedQueue<JsonObject>()
        val audioChunks = ConcurrentLinkedQueue<ByteArray>()
        val firstEnded = CompletableDeferred<Pair<WebSocket, String>>()
        val secondStarted = CompletableDeferred<Unit>()
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, "close reply")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val frame = Gson().fromJson(text, JsonObject::class.java)
                val type = frame.get("type").asString
                sentTypes.add(type)
                if (type == "hello") {
                    webSocket.send("""{"type":"ready","payload":{"sessionId":"session-1"}}""")
                } else {
                    payloads.add(frame.getAsJsonObject("payload"))
                    if (type == "audio_end") {
                        val segmentId = payloads.first { it.has("segmentId") }.get("segmentId").asString
                        firstEnded.complete(webSocket to segmentId)
                    } else if (type == "audio_start" && frame.getAsJsonObject("payload").get("utteranceId").asString == "turn-2") {
                        secondStarted.complete(Unit)
                    }
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) {
                audioChunks.add(bytes.toByteArray())
            }
        }))
        server.start()
        val http = OkHttpClient()
        val client = GatewayClient("ws://localhost:${server.port}/", http, Gson())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val bridge = speechBridgeFixture(client, DecisionSink {}, scope)
        val gate = RecognitionGate().apply { startRecognition() }
        val enteredReady = CompletableDeferred<Unit>()
        val releaseReady = CompletableDeferred<Unit>()
        var position = SpeechPosition(30.65, 104.06, SpeechPosition.GpsFix(1_800_000_000_000L, 900, 5f))
        var reads = 0
        val speech = GatewayBusinessSpeechChannel(
            client, bridge, GatewayProtocolSender(client), scope,
            ensureReady = {
                enteredReady.complete(Unit)
                releaseReady.await()
                client.connect()
            },
            sessionId = { "session-1" },
            location = { reads++; position },
            onTransportFailure = { _, _ -> }, clearReplyText = {},
        )
        try {
            speech.beginStreamingTurn("turn-1", gate.admitInput().let { permit -> { gate.accepts(permit) } })
            position = SpeechPosition(39.9, 116.4)
            speech.beginStreamingTurn("turn-1", gate.admitInput().let { permit -> { gate.accepts(permit) } }) // another VAD segment must preserve the first fix
            speech.appendStreamingAudio(byteArrayOf(1, 2, 3, 4))
            withTimeout(2_000) { enteredReady.await() }
            speech.finishStreamingTurn("turn-1") { true }
            assertTrue(speech.isInputFinalized("turn-1"))
            gate.stopRecognition()
            gate.startRecognition()
            speech.beginStreamingTurn("turn-2", gate.admitInput().let { permit -> { gate.accepts(permit) } })
            releaseReady.complete(Unit)
            val (socket, firstSegment) = withTimeout(3_000) { firstEnded.await() }
            withTimeout(3_000) { secondStarted.await() }
            gate.stopRecognition()
            speech.cancelStreamingTurn("turn-2")
            assertTrue(speech.isInputFinalized("turn-1"))
            socket.send("""{"type":"reply","payload":{"kind":"text","text":"ok","segmentId":"$firstSegment"}}""")
            val reply = withTimeout(3_000) { speech.run(byteArrayOf(), "turn-1") }
            assertEquals("ok", (reply as TextReply).text)
            assertEquals(2, sentTypes.count { it == "audio_start" })
            assertEquals(listOf("audio_start", "audio_end", "audio_start"),
                sentTypes.filter { it == "audio_start" || it == "audio_end" })
            val start = payloads.first { it.has("utteranceId") }
            assertEquals(30.65, start.get("latitude").asDouble)
            assertEquals(104.06, start.get("longitude").asDouble)
            val fix = start.getAsJsonObject("locationContext")
            assertEquals("WGS84", fix.get("coordinateSystem").asString)
            assertEquals(30.65, fix.get("latitude").asDouble)
            assertEquals(104.06, fix.get("longitude").asDouble)
            assertEquals(900, fix.get("ageMs").asInt)
            assertEquals(1_800_000_000_000L, fix.get("capturedAtEpochMs").asLong)
            assertEquals(5f, fix.get("accuracyMeters").asFloat)
            assertEquals("cached", fix.get("source").asString)
            assertEquals(2, reads)
            assertEquals(1, sentTypes.count { it == "audio_end" })
            assertTrue(audioChunks.single().contentEquals(byteArrayOf(1, 2, 3, 4)))
        } finally {
            speech.close()
            scope.cancel()
            client.disconnect()
            server.shutdown()
            http.dispatcher.executorService.shutdown()
        }
    }

    @Test
    fun `ordinary speech sends one audio lifecycle and receives its correlated reply`() = runBlocking {
        val server = MockWebServer()
        val sentTypes = ConcurrentLinkedQueue<String>()
        val payloads = ConcurrentLinkedQueue<JsonObject>()
        val audioChunks = ConcurrentLinkedQueue<ByteArray>()
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, "close reply")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val frame = Gson().fromJson(text, JsonObject::class.java)
                val type = frame.get("type").asString
                sentTypes.add(type)
                if (type == "hello") {
                    webSocket.send("""{"type":"ready","payload":{"sessionId":"session-1"}}""")
                } else {
                    payloads.add(frame.getAsJsonObject("payload"))
                    if (type == "audio_end") {
                        val segmentId = payloads.first { it.has("segmentId") }.get("segmentId").asString
                        webSocket.send("""{"type":"reply","payload":{"kind":"text","text":"ok","segmentId":"$segmentId"}}""")
                    }
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) {
                audioChunks.add(bytes.toByteArray())
            }
        }))
        server.start()
        val http = OkHttpClient()
        val client = GatewayClient("ws://localhost:${server.port}/", http, Gson())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val bridge = speechBridgeFixture(client, DecisionSink {}, scope)
        val failures = mutableListOf<Throwable>()
        val speech = GatewayBusinessSpeechChannel(
            client, bridge, GatewayProtocolSender(client), scope,
            ensureReady = { client.connect() }, sessionId = { "session-1" },
            location = { null },
            onTransportFailure = { error, _ -> failures.add(error) },
            clearReplyText = {},
        )
        try {
            val reply = withTimeout(3_000) { speech.run(byteArrayOf(1, 2, 3, 4), "turn-1") }
            assertEquals("ok", (reply as TextReply).text)
            assertEquals(1, sentTypes.count { it == "audio_start" })
            assertEquals(1, sentTypes.count { it == "audio_end" })
            assertTrue(audioChunks.single().contentEquals(byteArrayOf(1, 2, 3, 4)))
            assertEquals("turn-1", payloads.first { it.has("utteranceId") }.get("utteranceId").asString)
            assertTrue(failures.isEmpty())
        } finally {
            speech.close()
            scope.cancel()
            client.disconnect()
            server.shutdown()
            http.dispatcher.executorService.shutdown()
        }
    }
}
