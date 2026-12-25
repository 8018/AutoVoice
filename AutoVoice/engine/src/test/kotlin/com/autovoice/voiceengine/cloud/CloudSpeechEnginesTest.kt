package com.autovoice.voiceengine.cloud

import com.autovoice.common.api.SpeechAsrListener
import com.autovoice.common.api.SpeechCommunication
import com.autovoice.common.api.SpeechNluListener
import com.autovoice.common.api.SpeechSubscription
import com.autovoice.voicecore.AsrResult
import com.autovoice.voicecore.AsrSink
import com.autovoice.voicecore.DecisionEntry
import com.autovoice.voicecore.Reply
import com.autovoice.voicecore.TextReply
import com.autovoice.voiceengine.api.arbiter.DecisionSink
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CloudSpeechEnginesTest {
    @Test
    fun `ASR routes turn callbacks and realtime chat without uploading`() {
        val communication = FakeCommunication()
        val fallback = mutableListOf<Triple<String, Boolean, String>>()
        val fallbackStarts = mutableListOf<String>()
        val engine = CloudAsrEngine(communication, { text, final, id ->
            fallback += Triple(text, final, id)
        }, fallbackStarts::add)
        val registration = engine.register()
        val transcripts = mutableListOf<AsrResult>()
        var starts = 0
        assertNull(engine.recognize("turn", byteArrayOf(1), object : AsrSink {
            override fun onTurnEstablished() { starts++ }
            override fun onTranscript(result: AsrResult) { transcripts += result }
        }))
        val listener = requireNotNull(communication.asr)
        listener.onTurnEstablished("turn")
        listener.onTranscript("导航", false, "turn")
        listener.onTranscript("chat", true, "")
        engine.release("turn")
        listener.onTurnEstablished("turn")
        listener.onTranscript("机场", true, "turn")
        assertEquals(1, starts)
        assertEquals(listOf(AsrResult("导航", false)), transcripts)
        assertEquals(listOf("turn"), fallbackStarts)
        assertEquals(listOf(Triple("chat", true, ""), Triple("机场", true, "turn")), fallback)
        assertTrue(communication.uploads.isEmpty())
        registration.unregister()
        assertNull(communication.asr)
        engine.close()
    }

    @Test
    fun `NLU sends audio once and routes semantic events`() = runBlocking {
        val communication = FakeCommunication()
        val decisions = mutableListOf<DecisionEntry>()
        val partials = mutableListOf<Triple<String, Boolean, String>>()
        val pendingTurns = mutableListOf<String>()
        val pending = Channel<Unit>(Channel.BUFFERED)
        val engine = CloudNluEngine(communication, DecisionSink(decisions::add), pending,
            pendingTurns::add, { text, final, id -> partials += Triple(text, final, id) })
        val registration = engine.register()
        val segment = byteArrayOf(1, 2)
        assertSame(communication.reply, engine.understand("turn", segment, null))
        assertEquals(listOf("turn" to segment), communication.uploads)

        val decision = DecisionEntry("cloud", "llm", "model", "turn", 100)
        val listener = requireNotNull(communication.nlu)
        listener.onDecision(decision)
        listener.onPending("turn")
        listener.onReplyText("你好", false, "turn")
        listener.onReplyText("chat", true, "")
        assertEquals(listOf(decision), decisions)
        assertEquals(listOf("turn"), pendingTurns)
        assertTrue(pending.tryReceive().isSuccess)
        assertEquals(listOf(Triple("你好", false, "turn"), Triple("chat", true, "")), partials)
        registration.unregister()
        assertNull(communication.nlu)
    }

    private class FakeCommunication : SpeechCommunication {
        var asr: SpeechAsrListener? = null
        var nlu: SpeechNluListener? = null
        val uploads = mutableListOf<Pair<String, ByteArray>>()
        val reply = TextReply("reply")

        override fun subscribeAsr(listener: SpeechAsrListener): SpeechSubscription {
            asr = listener
            return SpeechSubscription { asr = null }
        }

        override fun subscribeNlu(listener: SpeechNluListener): SpeechSubscription {
            nlu = listener
            return SpeechSubscription { nlu = null }
        }

        override suspend fun requestText(turnId: String, text: String): Reply = reply

        override suspend fun requestAudio(segment: ByteArray, turnId: String): Reply {
            uploads += turnId to segment
            return reply
        }
    }
}
