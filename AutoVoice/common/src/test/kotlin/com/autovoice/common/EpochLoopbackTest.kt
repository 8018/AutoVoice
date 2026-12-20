package com.autovoice.common

import com.autovoice.voicecore.CloudConfig
import kotlinx.coroutines.*
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class EpochLoopbackTest {
    private class Peer : WebSocketListener() {
        lateinit var socket: WebSocket
        val received = mutableListOf<Int>()
        val barrier = CompletableDeferred<Unit>()
        override fun onMessage(webSocket: WebSocket, text: String) {
            socket = webSocket
            when {
                "hello" in text -> socket.send("""{"type":"ready","payload":{"sessionId":"same"}}""")
                "chat_start" in text -> socket.send("""{"type":"chat_ready","payload":{}}""")
                "chat_finish" in text -> received.add(-1)
                "barrier" in text -> barrier.complete(Unit)
            }
        }
        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            received.add(bytes[0].toInt())
        }
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(code, reason)
        }
    }

    @Test fun remoteClose() = exercise(false)
    @Test fun localClose() = exercise(true)

    private fun exercise(local: Boolean) = runBlocking {
        val server = MockWebServer()
        val first = Peer()
        val next = Peer()
        for (peer in listOf(first, next)) server.enqueue(MockResponse().withWebSocketUpgrade(peer))
        server.start()
        val owner = GatewayConnectionOwner(CloudConfig(enabled = true,
            gatewayUrl = "ws://localhost:${server.port}/", waitMs = 10), this)
        val gate = CompletableDeferred<Unit>()
        val a = owner.acquire()
        val b = owner.acquire()
        val client = a.client
        val chat = GatewayRealtimeChatChannel(client, a.bridge, a.protocol, this,
            a::ensureReady, { a.sessionId }, { _, _, _ -> })
        try {
            withTimeout(4000) { chat.startRealtimeChat() }
            val epoch = requireNotNull(a.connectionEpoch)
            val slow = launch(start = CoroutineStart.UNDISPATCHED) {
                client.messages.collect { gate.await() }
            }
            val slot = b.bridge.newTtsSlot("same")
            val closed = CompletableDeferred<Unit>()
            val start = System.nanoTime()
            fun mark(event: String) = println("local=$local $event us=${(System.nanoTime()-start)/1000}")
            client.onEpochClosed(epoch) { _, _ -> mark("closed"); closed.complete(Unit) }
            slot.invokeOnCompletion { mark("slot") }
            val full = CompletableDeferred<Unit>()
            var read = 0
            lateinit var reader: Thread
            val observer = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                client.messages.collect {
                    if (it.binary != null) {
                        reader = Thread.currentThread()
                        if (++read >= 65) mark("read$read")
                        if (read == 65) full.complete(Unit)
                    }
                }
            }
            repeat(70) { first.socket.send(ByteString.of(it.toByte())) }
            if (!local) first.socket.close(1000, "remote")
            withTimeout(2000) { full.await() }
            if (local) client.disconnect()
            withTimeout(2500) { closed.await() }
            withTimeout(2000) {
                while (reader.stackTrace.any { it.className.contains("GatewayListener") ||
                        it.className.contains("RealWebSocket") }) delay(1)
            }
            mark("readerExited")
            assertTrue(slot.isCompleted)
            b.ensureReady()
            assertNotEquals(epoch, b.connectionEpoch)
            b.protocol.audioStart(b.sessionId, "same", "turn")
            b.protocol.audioChunk(byteArrayOf(3))
            chat.appendRealtimeAudio(byteArrayOf(99))
            chat.finishRealtimeChat()
            a.close()
            assertTrue(b.ready)
            b.protocol.audioChunk(byteArrayOf(7))
            b.protocol.audioEnd(b.sessionId)
            client.send("barrier")
            withTimeout(2000) { next.barrier.await() }
            assertEquals(listOf(3, 7), next.received)
            slow.cancelAndJoin()
            observer.cancelAndJoin()
        } finally {
            gate.complete(Unit)
            chat.finishRealtimeChat()
            owner.close()
            server.shutdown()
        }
    }
}
