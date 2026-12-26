package com.autovoice.common

import com.autovoice.gatewayclient.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ChatEpochTest {
    private class EpochWire(val listener: GatewaySocketListener, val strict: Boolean = false) : GatewaySocket {
        val sent = mutableListOf<String>()
        fun receive(frame: String) = listener.onText(this, frame)
        override fun send(text: String): Boolean {
            sent += text
            if (sent.size == 1) receive("""{"type":"ready","payload":{"sessionId":"s","capabilities":["turn_terminal_v1","navigation_proposal_v1","text_recognition_v1"${if (strict) ",\"realtime_chat_v1\"" else ""}]}}""")
            return true
        }
        var binaryCount = 0
        override fun send(bytes: ByteArray): Boolean {
            binaryCount++
            return true
        }
        override fun close(code: Int, reason: String) = true
        override fun cancel() {}
    }

    @Test fun cancelledAudioRequestReleasesOnlyItsOwnSlot() = runTest {
        lateinit var wire: EpochWire
        val client = GatewayClient("ws://test", GatewaySocketTransport { _, listener ->
            EpochWire(listener).also { wire = it }
        })
        val bridge = GatewayBridge(client, backgroundScope)
        val session = GatewaySession(client, backgroundScope, {}, {}, { _, _ -> }) {}
        val port = ttsGatewayPort(bridge, GatewayProtocolSender(client), session::ensureReady)
        try {
            port.ensureReady()
            val epoch = port.requireEpoch()
            val other = bridge.newTtsSlot("other", epoch = epoch)
            val request = async { port.requestAudioTts("hello", "same", "turn", epoch) }
            runCurrent()
            assertTrue(wire.sent.last().contains("tts_request"))
            assertFalse(request.isCompleted)
            request.cancelAndJoin()
            assertTrue(request.isCancelled)
            assertFalse(other.isCompleted)
            // Reusing the segment ID would fail with a duplicate slot if cleanup was skipped.
            bridge.clearTtsSlot(bridge.newTtsSlot("same", epoch = epoch))
            bridge.clearTtsSlot(other)
        } finally {
            session.close()
            bridge.close()
        }
    }

    @Test fun negotiatedChatRequiresExactReadyAndFailsOnceWithoutReconnect() = runTest {
        lateinit var wire: EpochWire
        val client = GatewayClient("ws://test", GatewaySocketTransport { _, listener ->
            EpochWire(listener, strict = true).also { wire = it }
        })
        lateinit var chat: GatewayRealtimeChatChannel
        val bridge = GatewayBridge(client, backgroundScope, onChatFailure = { chat.onStreamFailed() })
        val session = GatewaySession(client, backgroundScope, {}, {}, { _, _ -> }) {}
        chat = GatewayRealtimeChatChannel(client, bridge, GatewayProtocolSender(client), backgroundScope,
            session::ensureReady, { session.sessionId }, { _, _, _ -> })
        var failed = 0
        val start = async { chat.startRealtimeChat(onFailure = { failed++ }) }
        runCurrent()
        assertTrue("realtime_chat_v1" in wire.sent.first())
        val id = com.google.gson.JsonParser.parseString(wire.sent.last()).asJsonObject
            .getAsJsonObject("payload").get("chatId").asString
        wire.receive("""{"type":"chat_ready","payload":{"sessionId":"s"}}""")
        wire.receive("""{"type":"chat_ready","payload":{"sessionId":"wrong","chatId":"$id"}}""")
        runCurrent()
        chat.appendRealtimeAudio(byteArrayOf(0, 1))
        assertEquals(0, wire.binaryCount)
        assertFalse(start.isCompleted)
        wire.receive("""{"type":"chat_ready","payload":{"sessionId":"s","chatId":"$id"}}""")
        runCurrent()
        start.await()
        wire.receive("""{"type":"error","payload":{"chatId":"other","code":"CHAT_CONNECT_FAILED"}}""")
        runCurrent()
        chat.appendRealtimeAudio(byteArrayOf(0, 1))
        assertEquals(1, wire.binaryCount)
        repeat(2) { wire.receive("""{"type":"error","payload":{"chatId":"$id","code":"CHAT_CONNECT_FAILED"}}""") }
        advanceTimeBy(20_000)
        assertEquals(1, failed)
        assertEquals(1, wire.sent.count { "chat_start" in it })
        chat.appendRealtimeAudio(byteArrayOf(0, 1))
        assertEquals(1, wire.binaryCount)
        chat.finishRealtimeChat()
        session.close()
        bridge.close()
    }

    @Test fun delayedLostCannotCrossEpoch() = runTest {
        lateinit var wire: EpochWire

        val client = GatewayClient("ws://test", GatewaySocketTransport { _, listener ->
            EpochWire(listener).also { wire = it }
        }, turnTerminal = true)
        val bridge = GatewayBridge(client, backgroundScope)
        assertThrows(GatewayException::class.java) { bridge.newTtsSlot("same") }
        val protocol = GatewayProtocolSender(client)
        lateinit var chat: GatewayRealtimeChatChannel
        var losses = 0
        val session = GatewaySession(client, backgroundScope, {}, {}, { _, _ -> }) {
            losses++
            chat.onTransportLost()
        }
        chat = GatewayRealtimeChatChannel(client, bridge, protocol, backgroundScope,
            session::ensureReady, { session.sessionId }, { _, _, _ -> })
        val start = async { chat.startRealtimeChat() }
        runCurrent()
        wire.receive("""{"type":"chat_ready","payload":{}}""")
        runCurrent()
        start.await()
        val first = client.connectionEpoch
        val old = wire
        val oldTts = bridge.newTtsSlot("same")
        val wait = bridge.newReplySlot("seg", "turn")
        wire.listener.onFailure(wire, IllegalStateException("disconnect"))
        session.ensureReady()
        runCurrent()
        chat.appendRealtimeAudio(byteArrayOf(1, 2, 3))
        assertNotEquals(first, client.connectionEpoch)
        assertEquals(0, losses)
        assertTrue(wait.isCompleted)
        assertTrue(oldTts.isCancelled)
        val currentTts = bridge.newTtsSlot("same")
        val frame = """{"type":"tts_response","payload":{"segmentId":"same","mime":"audio/wav","dataBase64":"AQI="}}"""
        old.receive(frame)
        runCurrent()
        assertFalse(currentTts.isCompleted)
        wire.receive(frame)
        runCurrent()
        assertArrayEquals(byteArrayOf(1, 2), currentTts.await().data)
        assertEquals(0, wire.binaryCount)
        chat.finishRealtimeChat()
        assertFalse(wire.sent.any { "chat_finish" in it })
        val restart = async { chat.startRealtimeChat() }
        runCurrent()
        old.receive("""{"type":"chat_ready","payload":{}}""")
        wire.receive("""{"type":"chat_ready","payload":{"chatId":"wrong"}}""")
        runCurrent()
        chat.appendRealtimeAudio(byteArrayOf(4))
        assertEquals(0, wire.binaryCount)
        wire.receive("""{"type":"chat_ready","payload":{}}""")
        runCurrent()
        restart.await()
        chat.appendRealtimeAudio(byteArrayOf(5))
        assertEquals(1, wire.binaryCount)
        chat.finishRealtimeChat()
        assertEquals(1, wire.sent.count { "chat_finish" in it })
        session.close()
        bridge.close()
    }
}
