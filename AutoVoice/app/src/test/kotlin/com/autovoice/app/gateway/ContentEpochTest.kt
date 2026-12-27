package com.autovoice.app.gateway

import com.autovoice.business.BusinessGatewayBindings
import com.autovoice.business.TravelGuideSnapshot

import com.autovoice.common.GatewayConnectionOwner
import com.autovoice.common.asTtsGatewayPort
import com.autovoice.common.openContentStreamPort
import com.autovoice.common.api.GatewayTransportException
import com.autovoice.tts.GatewayTtsSynthesizer
import com.autovoice.voicecore.CloudConfig
import com.google.gson.JsonParser
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class ContentEpochTest {
    @Test fun retiredPortCannotUseAnotherLeasesEpoch() = runBlocking<Unit> {
        val server = MockWebServer()
        val peer = Peer()
        server.enqueue(MockResponse().withWebSocketUpgrade(peer))
        server.start()
        val owner = GatewayConnectionOwner(CloudConfig(enabled = true, waitMs = 1000, gatewayUrl = "ws://localhost:${server.port}/"), this, newsEnabled = true)
        try {
            owner.acquire().use { lease ->
                lease.ensureReady()
                val port = owner.openContentStreamPort()
                val epoch = requireNotNull(port.connectionEpoch)
                val retired = CompletableDeferred<Unit>()
                val old = port.onDocument { retired.complete(Unit) }
                port.close()
                port.close()
                assertNull(port.connectionEpoch)
                assertThrows(GatewayTransportException::class.java) { port.travelStart("retired", "turn", epoch) }
                assertThrows(GatewayTransportException::class.java) { port.newsStart("retired", "turn", epoch) }
                assertThrows(GatewayTransportException::class.java) { port.cancelTurn("retired", "stop", epoch) }
                assertThrows(GatewayTransportException::class.java) { port.onNews {} }
                assertThrows(GatewayTransportException::class.java) { port.onEpochClosed(epoch) { _, _ -> } }
                owner.openContentStreamPort().use { live ->
                    val received = CompletableDeferred<Unit>()
                    live.onDocument { received.complete(Unit) }
                    live.travelStart("live", "live", epoch)
                    assertEquals("travel_start" to "live", withTimeout(2000) { peer.requests.receive() })
                    peer.content("document_stream", "live", 0, "start", "")
                    withTimeout(2000) { received.await() }
                    assertFalse(retired.isCompleted)
                    old.unregister()
                }
            }
        } finally { owner.close(); server.shutdown() }
    }

    @Test fun retiredTtsCannotSendOrLeaveWaitersOnSharedConnection() = runBlocking<Unit> {
        val server = MockWebServer()
        val peer = Peer()
        server.enqueue(MockResponse().withWebSocketUpgrade(peer))
        server.start()
        val owner = GatewayConnectionOwner(CloudConfig(enabled = true, waitMs = 1000,
            gatewayUrl = "ws://localhost:${server.port}"), this, newsEnabled = true)
        try {
            withTimeout(6000) {
                owner.acquire().use { live ->
                    live.ensureReady()
                    val audio = owner.acquire()
                    val port = audio.asTtsGatewayPort()
                    val epoch = port.requireEpoch()
                    val failures = mutableListOf<Throwable>()
                    port.onEpochClosed(epoch) { _, error -> failures += error }
                    val pending = async { runCatching { port.requestAudioTts("wav", "old", "turn", epoch) } }
                    assertEquals("wav" to "old", peer.requests.receive())
                    val pcm = async {
                        runCatching {
                            GatewayTtsSynthesizer(port).synthesizeForPlayback("pcm", "turn") { error("no audio expected") }
                        }
                    }
                    assertEquals("pcm", peer.requests.receive().first)
                    audio.close()
                    audio.close()
                    assertTrue(pending.await().exceptionOrNull() is GatewayTransportException)
                    assertTrue(pcm.await().exceptionOrNull() is GatewayTransportException)
                    assertTrue(failures.single() is GatewayTransportException)
                    assertTrue(runCatching { port.ensureReady() }.exceptionOrNull() is GatewayTransportException)
                    assertTrue(runCatching { port.requestAudioTts("wav", "old", "turn", epoch) }
                        .exceptionOrNull() is GatewayTransportException)
                    assertThrows(GatewayTransportException::class.java) { port.requireEpoch() }
                    assertThrows(GatewayTransportException::class.java) { port.onPcm("closed") {} }
                    assertThrows(GatewayTransportException::class.java) { port.onEpochClosed(epoch) { _, _ -> } }
                    assertThrows(GatewayTransportException::class.java) {
                        port.sendPcmTtsRequest("retired", "old", "turn", epoch)
                    }
                    live.asTtsGatewayPort().sendPcmTtsRequest("valid", "live", "turn", epoch)
                    assertEquals("valid" to "live", peer.requests.receive())
                }
            }
        } finally { owner.close(); server.shutdown() }
    }

    private class Peer : WebSocketListener() {
        lateinit var socket: WebSocket
        val requests = Channel<Pair<String, String>>(8)
        override fun onMessage(webSocket: WebSocket, text: String) {
            socket = webSocket
            val message = JsonParser.parseString(text).asJsonObject
            val type = message["type"].asString
            if (type == "hello") {
                socket.send("""{"type":"ready","payload":{"sessionId":"same","capabilities":["markdown_reply","news_stream_v1","tts_pcm_v1"]}}""")
            } else {
                val payload = message["payload"].asJsonObject
                requests.trySend((payload["text"]?.asString ?: type) to payload["segmentId"].asString)
            }
        }
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(code, reason)
        }
        fun content(type: String, id: String, seq: Int, operation: String, text: String) {
            socket.send("""{"type":"$type","payload":{"utteranceId":"$id","segmentId":"$id","format":"text/markdown","seq":$seq,"operation":"$operation","text":"$text","speakText":"spoken"}}""")
        }
        fun pcm(id: String, seq: Int, data: String) {
            socket.send("""{"type":"tts_response","payload":{"segmentId":"$id","mime":"audio/pcm","seq":$seq,"dataBase64":"$data","last":${data.isEmpty()}}}""")
        }
    }

    @Test fun localCloseDuringContentAndSynthesis() = exercise(false)
    @Test fun fullReaderDuringContentAndSynthesis() = exercise(true)

    @Test fun staleContentRequestsFailThroughThePort() = runBlocking<Unit> {
        val server = MockWebServer()
        server.enqueue(MockResponse().withWebSocketUpgrade(Peer()))
        server.start()
        val owner = GatewayConnectionOwner(CloudConfig(enabled = true, waitMs = 1000, gatewayUrl = "ws://localhost:${server.port}/"),
            this, newsEnabled = true)
        try {
            owner.acquire().use { lease ->
                lease.ensureReady()
                owner.openContentStreamPort().use { port ->
                    val stale = requireNotNull(port.connectionEpoch) - 1
                    val closed = CompletableDeferred<Throwable>()
                    port.onEpochClosed(stale) { _, cause -> closed.complete(cause) }.use {
                        assertTrue(withTimeout(1000) { closed.await() } is GatewayTransportException)
                    }
                    assertThrows(GatewayTransportException::class.java) { port.newsStart("s", "t", stale) }
                    assertThrows(GatewayTransportException::class.java) { port.travelStart("s", "t", stale) }
                    assertThrows(GatewayTransportException::class.java) { port.cancelTurn("s", "test", stale) }
                }
            }
        } finally {
            owner.close()
            server.shutdown()
        }
    }

    private fun exercise(flood: Boolean) = runBlocking {
        val server = MockWebServer()
        val peers = List(2) { Peer() }
        for (peer in peers) server.enqueue(MockResponse().withWebSocketUpgrade(peer))
        server.start()
        val owner = GatewayConnectionOwner(CloudConfig(enabled = true,
            gatewayUrl = "ws://localhost:${server.port}/", waitMs = 10), this, newsEnabled = true)
        val speech = owner.acquire()
        val audio = owner.acquire()
        val tts = GatewayTtsSynthesizer(audio.asTtsGatewayPort())
        val news = Channel<String>(8)
        val guides = Channel<TravelGuideSnapshot>(8)
        val business = BusinessGatewayBindings(owner.openContentStreamPort(), { guides.trySend(it) })
        var stalled: Job? = null
        try {
            withTimeout(8000) {
                for ((index, peer) in peers.withIndex()) {
                    val wav = async(start = CoroutineStart.UNDISPATCHED) { tts.synthesize("wav", "a") }
                    speech.ensureReady()
                    val chunks = mutableListOf<Byte>()
                    val pcm = async {
                        runCatching {
                            tts.synthesizeForPlayback("pcm", "b") { stream ->
                                for (chunk in stream.chunks) chunks.addAll(chunk.toList())
                            }
                        }
                    }
                    val travel = "guide$index"
                    for (id in listOf("news", travel)) {
                        val reply = speech.bridge.newReplySlot(id, id)
                        peer.socket.send("""{"type":"reply","payload":{"segmentId":"$id","utteranceId":"$id","kind":"text","text":"ok"}}""")
                        reply.await()
                    }
                    business.news.begin("news") { body, _ -> news.trySend(body) }
                    business.startTravelGuide(travel)
                    assertTrue(guides.receive().generating)
                    val sent = List(4) { peer.requests.receive() }.toMap()
                    assertEquals("news", sent["news_start"])
                    assertEquals(travel, sent["travel_start"])
                    if (index == 0) {
                        if (flood) {
                            stalled = launch(start = CoroutineStart.UNDISPATCHED) {
                                speech.client.messages.collect { awaitCancellation() }
                            }
                            repeat(70) { peer.socket.send("""{"type":"ping","payload":{}}""") }
                            peer.socket.close(1000, "remote")
                        } else {
                            speech.client.disconnect()
                        }
                        assertNull(wav.await())
                        assertTrue(pcm.await().isFailure)
                        assertTrue(chunks.isEmpty())
                        assertTrue(news.receive().isNotBlank())
                        assertNotNull(guides.receive().error)
                    } else {
                        val id = sent.getValue("pcm")
                        peer.content("news_stream", "news", 0, "start", "")
                        peer.content("document_stream", travel, 0, "start", "")
                        peer.pcm(id, 0, "AQI=")
                        peer.content("news_stream", "news", 1, "delta", "abc")
                        peer.content("news_stream", "news", 2, "complete", "abc")
                        assertEquals("abc", news.receive())
                        assertEquals("abc", news.receive())
                        peer.content("document_stream", travel, 1, "delta", "guide")
                        peer.content("document_stream", travel, 2, "complete", "")
                        assertEquals("guide", guides.receive().markdown)
                        assertFalse(guides.receive().generating)
                        val tail = ByteArray(638) { (it + 3).toByte() }
                        val expected = byteArrayOf(1, 2) + tail
                        peer.pcm(id, 1, java.util.Base64.getEncoder().encodeToString(tail))
                        peer.pcm(id, 2, "")
                        val wavId = sent.getValue("wav")
                        peer.socket.send("""{"type":"tts_response","payload":{"segmentId":"$wavId","mime":"audio/wav","text":"ok","dataBase64":"BQY="}}""")
                        assertArrayEquals(byteArrayOf(5, 6), wav.await()?.data)
                        assertArrayEquals(expected, pcm.await().getOrThrow()?.data)
                        assertArrayEquals(expected, chunks.toByteArray())
                        stalled?.cancelAndJoin()
                    }
                }
            }
        } finally {
            stalled?.cancelAndJoin()
            business.close()
            owner.close()
            server.shutdown()
        }
    }
}
