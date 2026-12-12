package com.autovoice.voiceengine.arbiter

import com.autovoice.localcommandrules.LocalCommandRules
import com.autovoice.voicecore.Intent
import com.autovoice.voicecore.SlotValue
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import com.autovoice.voicecore.AsrResult
import com.autovoice.voicecore.AudioStreamEnd
import com.autovoice.voicecore.StreamingAudioReply
import com.autovoice.voiceengine.api.EngineResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertNull
import com.autovoice.voiceengine.api.AsrEvent
import com.autovoice.voiceengine.api.RecognitionSource.CLOUD
import com.autovoice.voiceengine.api.RecognitionSource.LOCAL
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class TranscriptArbiterTest {
    @Test
    fun `local final stops partials and accepts one cloud correction before semantics`() {
        val arbiter = TranscriptArbiter()
        val seen = mutableListOf<AsrEvent>()
        arbiter.begin("a", 3)
        arbiter.submit("a", LOCAL, AsrResult(" ", false), seen::add)
        arbiter.submit("a", CLOUD, AsrResult("导", false), seen::add)
        arbiter.submit("a", LOCAL, AsrResult("打开", false), seen::add)
        arbiter.submit("a", CLOUD, AsrResult("导", false), seen::add)
        arbiter.submit("a", CLOUD, AsrResult("导航", false), seen::add)
        arbiter.submit("a", LOCAL, AsrResult("导航去机场"), seen::add)
        arbiter.submit("a", CLOUD, AsrResult("late partial", false), seen::add)
        arbiter.submit("a", LOCAL, AsrResult("duplicate local"), seen::add)
        arbiter.submit("a", CLOUD, AsrResult("导航到家"), seen::add)
        arbiter.submit("a", CLOUD, AsrResult("duplicate cloud"), seen::add)
        assertEquals(listOf("导", "导航", "导航去机场", "导航到家"), seen.map { it.text })
        assertEquals(listOf(CLOUD, CLOUD, LOCAL, CLOUD), seen.map { it.source })
        assertEquals(setOf("a" to 3), seen.map { it.recordId to it.doa }.toSet())
    }

    @Test
    fun `matching action names cannot hide conflicting explicit slot values`() {
        val expected = Intent("1.0", "climate", "set_temperature",
            mapOf("temperature" to SlotValue.Number(21.0, "C")), 1.0, "test")
        assertTrue(conflicts(expected, expected.copy(slots = mapOf("temperature" to SlotValue.Number(25.0, "C")))))
        assertFalse(conflicts(expected, expected.copy(slots = emptyMap())))
        assertFalse(conflicts(expected, expected.copy(source = "cloud")))
    }

    @Test
    fun `stream ending cannot execute a command that contradicts the winning capture`() = runBlocking {
        val arbiter = TranscriptArbiter()
        arbiter.begin("a", 2)
        arbiter.submit("a", CLOUD, AsrResult("打开车窗")) {}
        val end = CompletableDeferred<AudioStreamEnd>()
        val stream = StreamingAudioReply("audio/pcm", 16000, 1, "pcm16", Channel(), end)
        val selected = arbiter.select(EngineResult.Cloud(stream), this) as EngineResult.Cloud
        end.complete(AudioStreamEnd(intent = LocalCommandRules.strict("关闭车窗"), asrText = "关闭车窗"))
        val safe = (selected.reply as StreamingAudioReply).completion.await()
        assertNull(safe.intent)
        assertEquals("", safe.asrText)
    }

    @Test
    fun `replaced revoked and semantically completed inputs cannot publish`() {
        val arbiter = TranscriptArbiter()
        val seen = mutableListOf<AsrEvent>()
        arbiter.begin("a", 3)
        var valid = true
        arbiter.begin("b") { valid }
        arbiter.submit("a", LOCAL, AsrResult("stale"), seen::add)
        arbiter.finish("a")
        arbiter.submit("b", CLOUD, AsrResult("current", false), seen::add)
        valid = false
        arbiter.submit("b", LOCAL, AsrResult("revoked"), seen::add)
        arbiter.begin("c")
        arbiter.finish("c")
        arbiter.submit("c", LOCAL, AsrResult("late"), seen::add)
        assertEquals(listOf("current"), seen.map { it.text })
    }
}
