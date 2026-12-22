package com.autovoice.gatewayclient

import com.autovoice.common.invite.VoiceTicket
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class GatewayInviteTest {
    @Test fun freshTicketPerSocketAndResumeOnlyForSameIdentity() = runBlocking {
        val frames = mutableListOf<JsonObject>()
        val errors = mutableListOf<String>()
        lateinit var end: (String) -> Unit
        val transport = GatewaySocketTransport { _, listener ->
            object : GatewaySocket {
                override fun send(text: String): Boolean {
                    end = { listener.onClosing(this, 4001, it) }
                    frames += JsonParser.parseString(text).asJsonObject.getAsJsonObject("payload")
                    listener.onText(this, """{"type":"ready","payload":{"sessionId":"s","resumeToken":"r"}}""")
                    return true
                }
                override fun send(bytes: ByteArray) = false
                override fun close(code: Int, reason: String) = true
                override fun cancel() {}
            }
        }
        var issued = 0
        val client = GatewayClient("wss://example.invalid/ws", transport, onAccessError = { errors += it }, ticketProvider = {
            VoiceTicket(if (++issued <= 2) "one" else "two", "ticket$issued")
        })
        repeat(3) {
            client.connect()
            client.connect()
            client.disconnect()
        }
        assertEquals(3, issued)
        assertEquals(listOf("ticket1", "ticket2", "ticket3"), frames.map { it["authToken"].asString })
        assertEquals(listOf("one", "one", "two"), frames.map { it["deviceId"].asString })
        assertEquals(listOf(null, "r", null), frames.map { it["resumeToken"]?.asString })
        assertFalse(frames.last().has("sessionId"))
        val reasons = listOf("ACCESS_UNAVAILABLE", "QUOTA_EXCEEDED", "DEVICE_REVOKED")
        for (reason in reasons) {
            client.connect()
            end(reason)
        }
        assertEquals(reasons, errors)
        assertNull(client.currentSessionId())
    }
}
