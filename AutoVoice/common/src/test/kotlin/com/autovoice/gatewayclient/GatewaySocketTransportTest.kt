package com.autovoice.gatewayclient

import com.autovoice.common.CloudConnectionOutcome
import com.autovoice.common.GatewaySession
import com.autovoice.common.GatewayProtocolSender
import com.autovoice.protocol.navigation.NavigationWire
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class GatewaySocketTransportTest {
    private class FakeSocket(
        private val listener: GatewaySocketListener,
        private val readyPayload: String = """{"sessionId":"session-1"}""",
    ) : GatewaySocket {
        val texts = mutableListOf<String>()
        val binaries = mutableListOf<ByteArray>()
        var closed = false
        var cancelled = false

        override fun send(text: String): Boolean {
            texts += text
            if (text.contains("\"type\":\"hello\"")) {
                listener.onText(this, """{"type":"ready","payload":$readyPayload}""")
            }
            return true
        }

        override fun send(bytes: ByteArray): Boolean {
            binaries += bytes.copyOf()
            return true
        }

        override fun close(code: Int, reason: String): Boolean {
            closed = true
            return true
        }

        override fun cancel() { cancelled = true }

        fun payload(index: Int = texts.lastIndex) =
            JsonParser.parseString(texts[index]).asJsonObject["payload"].asJsonObject
    }

    @Test
    fun `both inputs send frozen context only on the negotiated connection`() = runBlocking {
        lateinit var socket: FakeSocket
        var ready = """{"sessionId":"s","capabilities":["navigation_proposal_v1","turn_context_v1","navigation_edit_v1","text_recognition_v1"]}"""
        val client = GatewayClient("ws://gateway.test/ws", GatewaySocketTransport { _, listener ->
            FakeSocket(listener, ready).also { socket = it }
        }, navigationProposals = true, turnContext = true)
        val navigation = mutableMapOf("destination" to "西湖")
        val sender = GatewayProtocolSender(client,
            captureNavigation = { NavigationWire.Reference(it, null, null) },
            captureContext = { mapOf("turnId" to it, "focus" to "navigation",
                "domains" to mapOf("navigation" to navigation), "history" to emptyList<String>()) },
        )
        val frozen = sender.capture("turn")
        navigation["destination"] = "故宫"
        client.connect()
        val offered = socket.payload()["capabilities"].asJsonArray.map { it.asString }
        assertTrue(offered.containsAll(listOf("turn_context_v1", "navigation_edit_v1")))
        assertTrue(client.supportsCapability("navigation_edit_v1"))
        sender.audioStart("s", "seg", "turn", proposal = frozen)
        val audio = socket.payload()
        assertTrue(audio["navigationContext"].asJsonObject["base"].isJsonNull)
        val context = audio["turnContext"].asJsonObject
        assertEquals("西湖", context["domains"].asJsonObject["navigation"].asJsonObject["destination"].asString)
        sender.textRequest("s", "turn", "turn", "other", "继续", "zh-CN", frozen)
        assertEquals(context, socket.payload()["turnContext"])
        client.disconnect()
        ready = """{"sessionId":"s","capabilities":["navigation_proposal_v1","navigation_edit_v1"]}"""
        client.connect()
        assertFalse(client.supportsCapability("navigation_edit_v1"))
        sender.audioStart("s", "seg", "turn", proposal = frozen)
        assertFalse(socket.payload().has("turnContext"))
        assertTrue(socket.payload().has("navigationContext"))
        client.disconnect()
    }

    @Test
    fun `context without navigation rejects cross-turn and oversized UTF8 snapshots`() = runBlocking {
        lateinit var socket: FakeSocket
        val client = GatewayClient("ws://gateway.test/ws", GatewaySocketTransport { _, listener ->
            FakeSocket(listener, """{"sessionId":"s","capabilities":["turn_context_v1","navigation_edit_v1"]}""")
                .also { socket = it }
        }, turnContext = true)
        client.connect()
        assertFalse(client.supportsCapability("navigation_edit_v1"))
        assertFalse(socket.payload()["capabilities"].asJsonArray.any { it.asString == "navigation_edit_v1" })
        var user = "继续"
        val sender = GatewayProtocolSender(client, captureContext = {
            mapOf("turnId" to it, "domains" to emptyMap<String, String>(),
                "history" to listOf(mapOf("user" to user, "assistant" to "好的")))
        })
        sender.audioStart("s", "seg", "turn")
        assertTrue(socket.payload().has("turnContext"))
        sender.audioStart("s", "seg", "turn", proposal = sender.capture("other"))
        assertFalse(socket.payload().has("turnContext"))
        val longHistory = GatewayProtocolSender(client, captureContext = {
            mapOf("turnId" to it, "focus" to "navigation",
                "domains" to mapOf("navigation" to mapOf("status" to "ACTIVE")),
                "history" to listOf("中".repeat(1400), "第二个").map { text ->
                    mapOf("user" to text, "assistant" to "好的")
                })
        })
        longHistory.audioStart("s", "seg", "turn")
        val reduced = socket.payload()["turnContext"].asJsonObject
        assertEquals("navigation", reduced["focus"].asString)
        assertEquals("第二个", reduced["history"].asJsonArray.single().asJsonObject["user"].asString)
        for ((domains, length) in listOf(emptyMap<String, Any>() to 40,
            mapOf("navigation" to mapOf("status" to "ACTIVE")) to 300)) {
            val budgeted = GatewayProtocolSender(client, captureContext = {
                mapOf("turnId" to it, "domains" to domains, "history" to listOf("甲", "乙", "丙").map { key ->
                    mapOf("user" to key, "assistant" to "中".repeat(length))
                })
            })
            budgeted.audioStart("s", "seg", "turn")
            val snapshot = socket.payload()["turnContext"].asJsonObject
            val target = if (domains.isEmpty()) 300 else 2048
            assertTrue(snapshot.toString().toByteArray().size <= target)
            assertEquals("丙", snapshot.getAsJsonArray("history").last().asJsonObject["user"].asString)
        }
        user = "中".repeat(1400)
        sender.audioStart("s", "seg", "turn")
        assertFalse(socket.payload().has("turnContext"))
        val malformed = GatewayProtocolSender(client, captureContext = {
            mapOf("turnId" to it, "domains" to mapOf("navigation" to mapOf("destination" to 1)),
                "history" to emptyList<String>())
        })
        malformed.audioStart("s", "seg", "turn")
        assertFalse(socket.payload().has("turnContext"))
        client.disconnect()
    }

    @Test
    fun `unsolicited ready cannot enable context for a legacy client`() = runBlocking {
        lateinit var socket: FakeSocket
        val client = GatewayClient("ws://gateway.test/ws", GatewaySocketTransport { _, listener ->
            FakeSocket(listener, """{"sessionId":"s","capabilities":["turn_context_v1","navigation_edit_v1"]}""")
                .also { socket = it }
        })
        client.connect()
        assertFalse(socket.payload()["capabilities"].asJsonArray.any { it.asString == "turn_context_v1" })
        assertFalse(client.supportsCapability("turn_context_v1"))
        assertFalse(client.supportsCapability("navigation_edit_v1"))
        client.disconnect()
    }

    @Test
    fun `malformed ready retires its socket and late failure leaves the retry connected`() = runBlocking {
        val sockets = mutableListOf<FakeSocket>()
        val transport = GatewaySocketTransport { _, listener ->
            val payload = if (sockets.isEmpty()) "{}" else """{"sessionId":"retry"}"""
            FakeSocket(listener, payload).also(sockets::add)
        }
        val client = GatewayClient("ws://gateway.test/ws", transport, maxRetries = 0)
        val outcomes = mutableListOf<CloudConnectionOutcome>()
        var losses = 0
        val session = GatewaySession(client, this, { outcomes += it.outcome }, {}, { _, _ -> }, { losses++ })
        try {
            val failure = requireNotNull(runCatching { session.ensureReady() }.exceptionOrNull())
            assertTrue(failure is GatewayException)
            assertTrue(sockets.single().cancelled)
            assertEquals(GatewayConnectionState.DISCONNECTED, client.connectionState.value)
            session.ensureReady()
            session.transportFailed(failure)
            assertTrue(session.ready)
            assertEquals("retry", session.sessionId)
            assertFalse(sockets.last().closed)
            assertEquals(2, sockets.size)
            assertEquals(0, losses)
            assertEquals(listOf(CloudConnectionOutcome.STARTED, CloudConnectionOutcome.FAILED,
                CloudConnectionOutcome.STARTED, CloudConnectionOutcome.READY), outcomes)
        } finally {
            session.close()
        }
    }

    @Test
    fun `gateway client uses socket contract for handshake frames and disconnect`() = runBlocking {
        lateinit var socket: FakeSocket
        val transport = GatewaySocketTransport { _, listener ->
            FakeSocket(listener).also { socket = it }
        }
        val client = GatewayClient("ws://gateway.test/ws", transport, maxRetries = 0)

        client.connect()
        assertEquals(GatewayConnectionState.READY, client.connectionState.value)
        val hello = com.google.gson.Gson().fromJson(socket.texts.single(), JsonObject::class.java)
        assertEquals("hello", hello.get("type").asString)
        assertEquals("session-1", client.currentSessionId())

        client.send("ping", mapOf("value" to 1))
        client.send(byteArrayOf(1, 2, 3))
        assertEquals(2, socket.texts.size)
        assertTrue(socket.binaries.single().contentEquals(byteArrayOf(1, 2, 3)))

        client.disconnect()
        assertTrue(socket.closed)
        assertFalse(socket.cancelled)
        assertEquals(GatewayConnectionState.DISCONNECTED, client.connectionState.value)
    }
}
