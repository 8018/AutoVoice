package com.autovoice.voiceengine.arbiter

import com.autovoice.localcommandrules.CandidatePolicy.conflicts
import com.autovoice.localcommandrules.LocalCommandRules
import com.autovoice.voicecore.Intent
import com.autovoice.voicecore.SlotValue
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import com.autovoice.voicecore.AsrResult
import com.autovoice.voicecore.ActionReply
import com.autovoice.voicecore.AudioReply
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
    fun onlyStrictCommandsCanVetoOppositeActions() = runBlocking {
        val close = EngineResult.Cloud(ActionReply(LocalCommandRules.strict("关闭车窗"), "关闭"))
        val open = EngineResult.Cloud(ActionReply(LocalCommandRules.strict("打开车窗"), "打开"))
        for (text in listOf("不要打开车窗", "请打开车窗", "车窗打开")) {
            assertTrue(LocalCommandRules.strict(text).isUnknown())
            assertEquals("power_on", LocalCommandRules.legacy(text).intent)
            assertEquals(close, TranscriptArbiter(text).select(close, this))
        }
        val arbiter = TranscriptArbiter("打开车窗")
        assertNull(arbiter.select(close, this))
        assertEquals(open, arbiter.select(open, this))
    }

    @Test
    fun `final input rules out an unrelated action even if an older server echoes a different command`() = runBlocking {
        val arbiter = TranscriptArbiter()
        val open = LocalCommandRules.strict("打开车窗")
        val climate = open.copy(domain = "climate", intent = "apply")
        val correct = EngineResult.Cloud(ActionReply(climate, "已为您打开空调", "打开空调。"))
        for (source in listOf(LOCAL, CLOUD)) {
            arbiter.begin("climate")
            arbiter.submit("climate", source, AsrResult("打 开 空 调。")) {}
            assertNull(arbiter.select(EngineResult.Cloud(ActionReply(open, "已为您打开车窗", "打开车窗")), this))
            assertNull(arbiter.select(EngineResult.Cloud(AudioReply("audio/pcm", byteArrayOf(), intent = open)), this))
            assertEquals(correct, arbiter.select(correct, this))
        }
        arbiter.begin("fresh")
        assertNull(arbiter.select(EngineResult.Cloud(ActionReply(open, "", "打开空调。")), this))
        arbiter.submit("fresh", CLOUD, AsrResult("别开空调，打开车窗")) {}
        val allowed = EngineResult.Cloud(ActionReply(open, "已为您打开车窗"))
        assertEquals(allowed, arbiter.select(allowed, this))
    }

    @Test
    fun `stream completion cannot switch a climate request to a window action or announce success`() = runBlocking {
        val arbiter = TranscriptArbiter()
        val open = LocalCommandRules.strict("打开车窗")
        for (final in listOf("打开空调", "")) {
            arbiter.begin("climate")
            arbiter.submit("climate", CLOUD, AsrResult(final)) {}
            val end = CompletableDeferred<AudioStreamEnd>()
            val stream = StreamingAudioReply("audio/pcm", 16000, 1, "pcm16", Channel(), end)
            val selected = arbiter.select(EngineResult.Cloud(stream), this) as EngineResult.Cloud
            arbiter.begin("next")
            end.complete(AudioStreamEnd("已为您打开车窗", open, if (final.isBlank()) "打开空调。" else "打开车窗"))
            assertEquals(AudioStreamEnd(), (selected.reply as StreamingAudioReply).completion.await())
        }
    }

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
