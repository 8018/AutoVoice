package com.autovoice.common

import com.autovoice.voicecore.CloudConfig
import com.google.gson.JsonParser
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class GatewayIsolationTest {
    private class Peer : WebSocketListener() {
        lateinit var socket: WebSocket
        val frames = Channel<String>(Channel.UNLIMITED)

        override fun onMessage(webSocket: WebSocket, text: String) {
            socket = webSocket
            val frame = JsonParser.parseString(text).asJsonObject
            val segment = frame["payload"].asJsonObject.id("segmentId")
            when (val type = frame["type"].asString) {
                "hello" -> socket.send("""{"type":"ready","payload":{"sessionId":"s"}}""")
                else -> frames.trySend("$type/$segment")
            }
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            frames.trySend("pcm/${bytes[0]}")
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(code, reason)
        }

        fun respond() {
            socket.send("""{"type":"reply","payload":{"segmentId":"s","kind":"text","text":"ok"}}""")
            socket.send("""{"type":"tts_response","payload":{"segmentId":"t","mime":"audio/wav","dataBase64":"AQI="}}""")
        }
    }

    private fun loopback(block: suspend CoroutineScope.(GatewayConnectionOwner.Lease, Peer, Peer) -> Unit) =
        runBlocking {
            val server = MockWebServer()
            val first = Peer()
            val next = Peer()
            for (peer in listOf(first, next)) server.enqueue(MockResponse().withWebSocketUpgrade(peer))
            server.start()
            val owner = GatewayConnectionOwner(CloudConfig(enabled = true,
                gatewayUrl = "ws://localhost:${server.port}/", waitMs = 10), this + Dispatchers.IO)
            try {
                withTimeout(8000) {
                    val lease = owner.acquire()
                    lease.ensureReady()
                    block(lease, first, next)
                }
            } finally {
                owner.close()
                server.shutdown()
            }
        }

    @Test fun waitingForRevokedUploadCannotAuthorizeQueuedPcm() = checkRevocation(sealed = false)

    @Test fun sealedButUnsubmittedPcmStillRequiresTheOriginalPermit() = checkRevocation(sealed = true)

    @Test fun senderRejectsRevokedPcmBeforeResultIsClaimed() = checkRevocation(sealed = false, senderFirst = true)

    private fun checkRevocation(sealed: Boolean, senderFirst: Boolean = false) = loopback { lease, peer, _ ->
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var allowed = true
        val speech = GatewayBusinessSpeechChannel(lease.client, lease.bridge, lease.protocol, this,
            { entered.complete(Unit); release.await() }, { lease.sessionId }, { null }, { _, _ -> }, {})
        try {
            speech.beginStreamingTurn("revoked") { allowed }
            speech.appendStreamingAudio(byteArrayOf(1))
            entered.await()
            if (sealed) speech.finishStreamingTurn("revoked") { false }
            allowed = false
            if (senderFirst) {
                release.complete(Unit)
                while (speech.uploadCount != 0) yield()
            }
            val result = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { speech.run(byteArrayOf(), "revoked") }
            }
            if (!senderFirst) release.complete(Unit)
            val failure = result.await().exceptionOrNull()
            // A subsequent valid turn is a FIFO fence on the same socket.
            speech.beginStreamingTurn("next")
            speech.appendStreamingAudio(byteArrayOf(2))
            speech.finishStreamingTurn("next") { true }
            assertTrue(peer.frames.receive().startsWith("audio_start/"))
            assertEquals("pcm/2", peer.frames.receive())
            assertEquals("audio_end/null", peer.frames.receive())
            assertTrue(failure is com.autovoice.voicecore.session.CloudRequestFailedException)
        } finally {
            speech.close()
        }
    }

    @Test fun overflowReleasesRemoteCaptureBeforeNextStart() = loopback { lease, peer, _ ->
        val speech = GatewayBusinessSpeechChannel(lease.client, lease.bridge, lease.protocol, this,
            lease::ensureReady, { lease.sessionId }, { null }, { _, _ -> }, {})
        speech.beginStreamingTurn("old")
        speech.appendStreamingAudio(byteArrayOf(1))
        val start = peer.frames.receive()
        assertTrue(start.startsWith("audio_start/"))
        assertEquals("pcm/1", peer.frames.receive())
        // No suspension on the upload dispatcher until all 140 chunks were offered.
        repeat(140) { speech.appendStreamingAudio(byteArrayOf(9)) }
        speech.beginStreamingTurn("next")
        speech.appendStreamingAudio(byteArrayOf(2))
        speech.finishStreamingTurn("next") { true }
        try {
            assertEquals(start.replace("audio_start", "cancel_turn"), peer.frames.receive())
            val next = peer.frames.receive()
            assertTrue(next.startsWith("audio_start/") && start != next)
            assertEquals("pcm/2", peer.frames.receive())
            assertEquals("audio_end/null", peer.frames.receive())
        } finally {
            speech.close()
        }
    }

    @Test fun blockedObserverDoesNotInterruptBusinessOrTts() = loopback { lease, peer, _ ->
        val gate = CompletableDeferred<Unit>()
        val observer = launch(start = CoroutineStart.UNDISPATCHED) {
            lease.client.messages.collect { gate.await() }
        }
        val epoch = lease.connectionEpoch
        val received = mutableListOf<Int>()
        lease.bridge.register(setOf("audio_reply_chunk")) { received.add(it.binary!!.first().toInt()) }
        val reply = lease.bridge.newReplySlot("s")
        val tts = lease.bridge.newTtsSlot("t")
        try {
            repeat(70) { peer.socket.send(ByteString.of(it.toByte())) }
            peer.respond()
            withTimeout(3000) { joinAll(reply, tts) }
            assertEquals(epoch, lease.connectionEpoch)
            assertNotNull(reply.await())
            assertNotNull(tts.await())
            assertEquals((0..69).toList(), received)
            gate.complete(Unit)
            withTimeout(1000) { observer.join() }
            assertTrue(observer.isCancelled)
        } finally {
            gate.complete(Unit)
            observer.cancelAndJoin()
        }
    }

    @Test fun blockedRequiredDispatchRetiresAndNextEpochDeliversInOrder() = loopback { lease, peer, next ->
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val received = mutableListOf<Int>()
        lease.bridge.register(setOf("audio_reply_chunk")) {
            received.add(it.binary!!.first().toInt())
            if (entered.complete(Unit)) release.await(5, TimeUnit.SECONDS)
        }
        val old = lease.connectionEpoch
        val reply = lease.bridge.newReplySlot("s")
        val tts = lease.bridge.newTtsSlot("t")
        try {
            peer.socket.send(ByteString.of(0))
            entered.await()
            repeat(70) { peer.socket.send(ByteString.of((it + 1).toByte())) }
            withTimeout(3000) { joinAll(reply, tts) }
            assertTrue(reply.isCancelled && tts.isCancelled)
            assertNull(lease.connectionEpoch)
            lease.ensureReady()
            assertNotEquals(old, lease.connectionEpoch)
        } finally {
            release.countDown()
        }
        val fresh = lease.bridge.newReplySlot("s")
        val voice = lease.bridge.newTtsSlot("t")
        repeat(3) { next.socket.send(ByteString.of((90 + it).toByte())) }
        next.respond()
        assertNotNull(fresh.await())
        assertNotNull(voice.await())
        assertEquals(listOf(0, 90, 91, 92), received)
    }
}
