package com.autovoice.common

import com.autovoice.common.api.*
import com.autovoice.voicecore.*
import com.google.gson.JsonParser
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class RecognitionLeaseIsolationTest {
    private class Peer : WebSocketListener() {
        val requests = Channel<String>(Channel.UNLIMITED)
        lateinit var socket: WebSocket
        private var segment = ""
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(code, reason)
        }
        override fun onMessage(webSocket: WebSocket, text: String) {
            socket = webSocket
            val frame = JsonParser.parseString(text).asJsonObject
            val body = frame["payload"].asJsonObject
            when (frame["type"].asString) {
                "hello" -> socket.send("""{"type":"ready","payload":{"sessionId":"s","capabilities":["text_recognition_v1"]}}""")
                "audio_start" -> segment = body["segmentId"].asString
                "audio_end" -> requests.trySend(segment)
                "text_request" -> requests.trySend(body["segmentId"].asString)
            }
        }

        fun reply(id: String, turn: String, text: Boolean) {
            val request = if (text) ""","requestId":"$turn"""" else ""
            val fields = """"segmentId":"$id","utteranceId":"$turn"$request,"text":"$turn""""
            if (!text) socket.send("""{"type":"asr_partial","payload":{$fields}}""")
            socket.send("""{"type":"pending","payload":{$fields}}""")
            socket.send("""{"type":"reply_partial","payload":{$fields}}""")
            socket.send("""{"type":"decision","payload":{"utteranceId":"$turn","arbiter":"cloud","route":"r","reason":"ok"}}""")
            socket.send("""{"type":"reply","payload":{$fields,"kind":"text"}}""")
        }
    }

    private class Progress : SpeechAsrListener, SpeechNluListener {
        val events = CopyOnWriteArrayList<String>()
        override fun onTurnEstablished(turnId: String) { events.add("start:$turnId") }
        override fun onTranscript(text: String, isFinal: Boolean, turnId: String) { events.add("asr:$text") }
        override fun onDecision(entry: DecisionEntry) { events.add("decision:${entry.utteranceId}") }
        override fun onPending(turnId: String) { events.add("pending:$turnId") }
        override fun onReplyText(text: String, isFinal: Boolean, turnId: String) { events.add("reply:$text") }
    }

    @Test fun closeRetiresOneShotAudioBeforeDelayedFrames() = exercise(text = false)
    @Test fun closeRetiresTextBeforeDelayedFrames() = exercise(text = true)

    @Test fun callerCancellationRemovesItsWait() = exercise(text = true, End.CALLER)
    @Test fun ownerRetirementStillReachesAudioWait() = exercise(text = false, End.OWNER)
    @Test fun concurrentLeasesOnlyReceiveOwnProgress() = exercise(text = false, End.REPLY)

    private enum class End { CLOSE, CALLER, OWNER, REPLY }

    private fun exercise(text: Boolean, end: End = End.CLOSE) = runBlocking {
        val peer = Peer()
        val server = MockWebServer()
        server.enqueue(MockResponse().withWebSocketUpgrade(peer))
        server.start()
        val owner = GatewayConnectionOwner(CloudConfig(true, "ws://localhost:${server.port}/", 10), this + Dispatchers.IO)
        val leases = owner.recognitionLeases {}
        suspend fun RecognitionLease.request(id: String) =
            if (text) communication.requestText(id, "test") else communication.requestAudio(byteArrayOf(1, 2), id)
        try {
            withTimeout(5000) {
                val first = leases.acquire()
                val budget = TurnWaitOwner()
                val old = async(budget) { first.request("old") }
                val oldId = peer.requests.receive()
                when (end) {
                    End.CLOSE -> first.close()
                    End.CALLER -> old.cancelAndJoin()
                    End.OWNER -> budget.retire()
                    End.REPLY -> Unit
                }
                val stillPending = owner.acquire().use { it.bridge.waits.snapshot() }
                leases.acquire().use { next ->
                    val progress = Progress()
                    next.communication.subscribeAsr(progress)
                    next.communication.subscribeNlu(progress)
                    val fresh = async { next.request("new") }
                    val newId = peer.requests.receive()
                    // Both requests left the same socket. Release the stale frames only after B subscribed.
                    peer.reply(oldId, "old", text)
                    peer.reply(newId, "new", text)
                    assertEquals("new", (fresh.await() as TextReply).text)
                    old.join()
                    if (end == End.REPLY) assertEquals("old", (old.await() as TextReply).text)
                    first.close()
                    assertAll(
                        { assertEquals((if (end == End.REPLY) 1 else 0) to 0, stillPending) },
                        { assertEquals(end != End.REPLY, old.isCancelled) },
                        { assertEquals(listOfNotNull(if (text) null else "asr:new", "pending:new", "reply:new", "decision:new"), progress.events.toList()) },
                        { assertEquals(1, server.requestCount) },
                    )
                }
            }
        } finally { owner.close(); server.shutdown() }
    }
}
