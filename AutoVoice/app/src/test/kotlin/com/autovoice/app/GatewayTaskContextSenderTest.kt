package com.autovoice.app

import com.autovoice.common.GatewayProtocolSender
import com.autovoice.gatewayclient.GatewayClient
import com.autovoice.gatewayclient.OkHttpGatewaySocketTransport
import com.google.gson.Gson
import com.google.gson.JsonObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class GatewayTaskContextSenderTest {
    private val gson = Gson()

    @Test
    fun `negotiated client publishes and closes task context with one identity envelope`() = runBlocking {
        val server = MockWebServer()
        val messages = LinkedBlockingQueue<String>()
        val hello = AtomicReference<JsonObject>()
        val helloReceived = CountDownLatch(1)
        val closed = CountDownLatch(1)
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                val frame = gson.fromJson(text, JsonObject::class.java)
                if (frame.get("type").asString == "hello") {
                    hello.set(frame)
                    helloReceived.countDown()
                    webSocket.send(
                        """{"type":"ready","payload":{"sessionId":"session-1","language":"zh-CN","protocolVersion":"1.2","capabilities":["task_context_v1"]}}""",
                    )
                } else messages.add(text)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, "close reply")
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                closed.countDown()
            }
        }))
        server.start()
        val http = OkHttpClient()
        val client = GatewayClient(
            "ws://localhost:${server.port}/", OkHttpGatewaySocketTransport(http), gson, taskContext = true,
        )
        try {
            client.connect()
            assertTrue(helloReceived.await(3, TimeUnit.SECONDS))
            assertTrue(hello.get().getAsJsonObject("payload").getAsJsonArray("capabilities")
                .any { it.asString == GatewayClient.TASK_CONTEXT_CAPABILITY })
            val sender = GatewayProtocolSender(client)
            assertTrue(sender.publishTaskContext("session-1", "record-1", 2, "seat",
                mapOf("domain" to "seat", "status" to "WAITING_INPUT")))
            val publish = gson.fromJson(messages.poll(3, TimeUnit.SECONDS), JsonObject::class.java)
            assertEquals("context_publish", publish.get("type").asString)
            val payload = publish.getAsJsonObject("payload")
            assertEquals("session-1", payload.get("sessionId").asString)
            assertEquals("record-1", payload.get("originRecordId").asString)
            assertEquals(2, payload.get("ver").asInt)
            assertEquals("seat", payload.get("domain").asString)

            assertTrue(sender.closeTaskContext("session-1", "record-1", 3, "completed"))
            val close = gson.fromJson(messages.poll(3, TimeUnit.SECONDS), JsonObject::class.java)
            assertEquals("context_close", close.get("type").asString)
            assertEquals(3, close.getAsJsonObject("payload").get("ver").asInt)
            assertEquals("completed", close.getAsJsonObject("payload").get("reason").asString)
        } finally {
            client.disconnect()
            assertTrue(closed.await(3, TimeUnit.SECONDS))
            server.shutdown()
            http.dispatcher.executorService.shutdown()
        }
    }

    @Test
    fun `context commands are best-effort no-ops unless the server negotiated the capability`() = runBlocking {
        val server = MockWebServer()
        val messages = LinkedBlockingQueue<String>()
        val closed = CountDownLatch(1)
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                val frame = gson.fromJson(text, JsonObject::class.java)
                if (frame.get("type").asString == "hello") {
                    webSocket.send(
                        """{"type":"ready","payload":{"sessionId":"session-1","language":"zh-CN","protocolVersion":"1.2"}}""",
                    )
                } else messages.add(text)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, "close reply")
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                closed.countDown()
            }
        }))
        server.start()
        val http = OkHttpClient()
        val client = GatewayClient(
            "ws://localhost:${server.port}/", OkHttpGatewaySocketTransport(http), gson, taskContext = true,
        )
        try {
            client.connect()
            val sender = GatewayProtocolSender(client)
            assertFalse(sender.publishTaskContext("session-1", "record-1", 1, "seat", emptyMap()))
            assertFalse(sender.closeTaskContext("session-1", "record-1", 1))
            assertEquals(null, messages.poll(100, TimeUnit.MILLISECONDS))
        } finally {
            client.disconnect()
            assertTrue(closed.await(3, TimeUnit.SECONDS))
            server.shutdown()
            http.dispatcher.executorService.shutdown()
        }
    }
}
