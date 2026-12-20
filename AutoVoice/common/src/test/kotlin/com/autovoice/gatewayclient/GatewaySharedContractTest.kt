package com.autovoice.gatewayclient

import com.autovoice.voicecore.AudioStreamEnd
import com.google.gson.JsonParser
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * 端侧共享契约对齐测试：遍历 shared/fixtures 下的 gateway 有效夹具与 invalid 负例夹具，
 * 确保客户端 GatewayPayloadParser 与共享协议夹具持续同步，不发生静默漂移。
 */
class GatewaySharedContractTest {
    @Test fun handlerRecordingsMatchNegotiatedTerminalContract() {
        for ((name, reason) in mapOf("text-superseded" to "SUPERSEDED",
            "voice-cancelled" to "CANCELLED", "unnegotiated" to null)) {
            val file = File(sharedFixturesDir(), "protocol/terminal-$name.json")
            val frames = JsonParser.parseString(file.readText()).asJsonObject.getAsJsonArray("frames")
                .map { it.asJsonObject }
            val capabilities = frames.first()["payload"].asJsonObject.getAsJsonArray("capabilities")
            assertEquals(reason != null, capabilities?.any { it.asString == GatewayClient.TURN_TERMINAL_CAPABILITY } == true)
            val controls = frames.filter { it["type"].asString == "turn_terminal" }
            assertEquals(if (reason == null) 0 else 1, controls.size)
            if (reason != null) {
                val body = controls.single()["payload"].asJsonObject
                assertEquals(reason, com.autovoice.common.terminalReason(body))
                assertEquals(if (name == "text-superseded") "req-first" else null, body["requestId"]?.asString)
            }
        }
    }

    @Test fun terminalFixturesUseStrictCorrelationFields() {
        val dir = sharedFixturesDir()
        for (name in listOf("voice", "text", "no-id", "empty-id", "bad-reason")) {
            val valid = name == "voice" || name == "text"
            val file = File(if (valid) dir else File(dir, "invalid"), "gateway-turn-terminal-$name.json")
            val body = JsonParser.parseString(file.readText()).asJsonObject["payload"].asJsonObject
            assertEquals(valid, com.autovoice.common.terminalReason(body) != null)
            body.addProperty("extra", true)
            assertNull(com.autovoice.common.terminalReason(body))
        }
    }

    @Test fun initialNavigationContextKeepsAnExplicitNullBase() {
        val data = mapOf("navigationContext" to mapOf("turnId" to "t1", "base" to null))
        val encoded = JsonParser.parseString(NavigationProposalWire.encode("audio_start", data)).asJsonObject
        assertTrue(encoded.getAsJsonObject("payload").getAsJsonObject("navigationContext")["base"].isJsonNull)
    }

    private val parser = GatewayPayloadParser()

    private fun sharedFixturesDir(): File {
        val candidates = listOf(
            File("../../shared/fixtures"),
            File("../shared/fixtures"),
            File("shared/fixtures"),
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: error("Cannot locate shared/fixtures from ${File(".").absolutePath}")
    }

    @Test
    fun `a mixed navigation frame cannot leak an old action to the legacy parser`() {
        val bad = File(sharedFixturesDir(), "invalid/gateway-navigation-proposal-with-action.json")
        val frame = JsonParser.parseString(bad.readText()).asJsonObject["payload"].asJsonObject
        assertNull(parser.streamEnd(frame).intent)
        frame.addProperty("kind", "action")
        frame.addProperty("speakText", "已开始")
        assertNull(parser.reply(frame))
    }

    @Test
    fun `navigation proposals are checked before normal reply or streaming handlers`() {
        for (valid in listOf(true, false)) {
            val dir = if (valid) sharedFixturesDir() else File(sharedFixturesDir(), "invalid")
            val rows = requireNotNull(dir.listFiles { _, name ->
                name.startsWith("gateway-navigation-proposal-") && name.endsWith(".json")
            })
            assertTrue(rows.size >= 9)
            for (file in rows) {
                val frame = JsonParser.parseString(file.readText()).asJsonObject
                val result = NavigationProposalWire.decode(frame["type"].asString, frame["payload"].asJsonObject)
                assertEquals(valid, result != null, file.name)
                if (valid) {
                    val message = requireNotNull(result)
                    assertTrue(message.reference.turnId in setOf("t1", "t2"), file.name)
                    assertEquals(frame, JsonParser.parseString(NavigationProposalWire.encode(message)), file.name)
                }
            }
        }
    }

    @Test
    fun `all shared gateway fixtures decode cleanly on client parser`() {
        val dir = sharedFixturesDir()
        val files = dir.listFiles { _, name -> name.startsWith("gateway-") && name.endsWith(".json") }
            ?.sortedBy { it.name }
            ?: emptyList()
        assertTrue(files.isNotEmpty(), "shared/fixtures should contain gateway-*.json")

        var replyCount = 0
        var ttsCount = 0
        var streamStartCount = 0
        var streamEndCount = 0

        for (file in files) {
            val root = JsonParser.parseString(file.readText()).asJsonObject
            val type = root["type"]?.asString
            val payload = root["payload"]?.asJsonObject
            assertNotNull(type, "${file.name} missing type")
            assertNotNull(payload, "${file.name} missing payload")

            when (type) {
                "reply" -> {
                    val kind = payload!!["kind"]?.asString
                    if (kind in setOf("text", "audio", "action")) {
                        assertNotNull(parser.reply(payload), "${file.name} should decode via parser.reply")
                        replyCount++
                    }
                }
                "tts_response" -> {
                    assertNotNull(parser.tts(payload!!), "${file.name} should decode via parser.tts")
                    ttsCount++
                }
                "audio_reply_start" -> {
                    val chunks = Channel<ByteArray>(1)
                    val end = CompletableDeferred<AudioStreamEnd>()
                    assertNotNull(
                        parser.streamStart(payload!!, chunks, end),
                        "${file.name} should decode via parser.streamStart",
                    )
                    chunks.close()
                    streamStartCount++
                }
                "audio_reply_end" -> {
                    assertNotNull(parser.streamEnd(payload!!), "${file.name} should decode via parser.streamEnd")
                    streamEndCount++
                }
            }
        }

        assertTrue(replyCount >= 3, "Expected at least 3 reply fixtures, got $replyCount")
        assertTrue(ttsCount >= 1, "Expected at least 1 tts_response fixture, got $ttsCount")
        assertTrue(streamStartCount >= 1, "Expected at least 1 audio_reply_start fixture, got $streamStartCount")
        assertTrue(streamEndCount >= 1, "Expected at least 1 audio_reply_end fixture, got $streamEndCount")
    }

    @Test
    fun `invalid reply fixtures are rejected by client parser`() {
        val invalidDir = File(sharedFixturesDir(), "invalid")
        val replyFixtures = invalidDir.listFiles { _, name ->
            name.startsWith("gateway-reply-") && name.endsWith(".json")
        }?.sortedBy { it.name } ?: emptyList()
        assertTrue(replyFixtures.isNotEmpty(), "Expected invalid gateway-reply-*.json fixtures")

        for (file in replyFixtures) {
            val root = JsonParser.parseString(file.readText()).asJsonObject
            val type = root["type"]?.asString
            val payload = root["payload"]?.asJsonObject
            assertEquals("reply", type, file.name)
            assertNull(parser.reply(payload!!), "${file.name} must be rejected by GatewayPayloadParser.reply")
        }
    }
}
