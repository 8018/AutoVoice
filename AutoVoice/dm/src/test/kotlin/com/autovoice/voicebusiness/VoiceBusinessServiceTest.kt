package com.autovoice.voicebusiness

import com.autovoice.business.BusinessHandler
import com.autovoice.business.BusinessResult
import com.autovoice.tts.PlaybackInterruptionReason
import com.autovoice.tts.PlaybackStage
import com.autovoice.tts.RealtimePlaybackToken
import com.autovoice.tts.TtsOutput
import com.autovoice.voiceengine.api.AsrEvent
import com.autovoice.voiceengine.api.Capture
import com.autovoice.voiceengine.api.CaptureEvent
import com.autovoice.voiceengine.api.EngineEvents
import com.autovoice.voiceengine.api.WakeEvent
import com.autovoice.voiceengine.api.RecognitionSource
import com.autovoice.voicebusiness.dialog.DialogueState
import com.autovoice.voicecore.AudioReply
import com.autovoice.voicecore.AudioStreamEnd
import com.autovoice.voicecore.Intent
import com.autovoice.voicecore.StreamingAudioReply
import com.autovoice.voicecore.TextReply
import com.autovoice.voiceengine.api.EngineResult
import com.autovoice.voiceengine.api.EngineCommandResult
import com.autovoice.voiceengine.api.EngineSessionControl
import com.autovoice.voiceengine.api.TextSubmission
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceBusinessServiceTest {
    @Test
    fun `accepted semantics retire same-record ASR while a new capture can publish`() {
        val recognized = mutableListOf<String?>()
        val service = service(RecordingOutput(), onRecognized = recognized::add)
        service.onWake(WakeEvent("wake", 1, "wake-1"))
        val first = Capture("first", 1)
        service.onCapture(CaptureEvent.Started(first, false))
        service.onCapture(CaptureEvent.Opened(first))
        val transcript = AsrEvent(first.recordId, first.doa, RecognitionSource.LOCAL, "导航", false)
        service.onRecognized(transcript)
        service.onTurnResult(first.recordId, EngineResult.Cloud(TextReply("好的")))
        service.onRecognized(transcript.copy(text = "迟到的中间结果"))
        service.onPlaybackLifecycle(first.recordId, PlaybackStage.STARTED)
        service.onRecognized(transcript.copy(text = "迟到的最终结果", isFinal = true))
        val second = Capture("second", 1)
        service.onCapture(CaptureEvent.Started(second, false))
        service.onCapture(CaptureEvent.Opened(second))
        service.onRecognized(transcript.copy(recordId = second.recordId, text = "取消"))
        assertEquals(listOf("导航", "取消"), recognized)
    }

    @Test
    fun `new wake takes microphone from previously enabled zones`() {
        val calls = mutableListOf<String>()
        val engine = object : FakeEngine() {
            override fun startRecognition(doa: Int): EngineCommandResult {
                calls += "start:$doa"
                return super.startRecognition(doa)
            }
            override fun stopRecognition(doa: Int): EngineCommandResult {
                calls += "stop:$doa"
                return super.stopRecognition(doa)
            }
        }
        val service = service(RecordingOutput(), engine = engine)
        service.onWake(WakeEvent("wake", 1, "first"))
        service.onWake(WakeEvent("wake", 2, "second"))
        assertEquals(listOf("start:1", "stop:0", "start:2"), calls)
    }

    @Test
    fun `wake zone and selected capture events use a single engine boundary`() {
        val engine = FakeEngine()
        val recognized = mutableListOf<String?>()
        val captions = mutableListOf<String>()
        val service = service(RecordingOutput(), recognized::add, captions::add, engine = engine)
        val events: EngineEvents = service
        events.onWake(WakeEvent("小助手", 2, "wake-1"))
        assertEquals(2, engine.startedZone)
        val capture = Capture("record-2", 2)
        events.onCapture(CaptureEvent.Started(capture, interruptPlayback = false))
        events.onCapture(CaptureEvent.Opened(capture))
        events.onAsrTurnEstablished(capture.recordId, RecognitionSource.LOCAL)
        events.onRecognized(AsrEvent(capture.recordId, capture.doa, RecognitionSource.LOCAL, "导航", false))
        events.onRecognized(AsrEvent(capture.recordId, capture.doa, RecognitionSource.CLOUD, "导航回家", true))
        events.onCapture(CaptureEvent.Finalized(capture))
        events.onReplyCaption("old-record", "迟到字幕")
        events.onReplyCaption(capture.recordId, "好的")
        assertEquals(listOf("导航", "导航回家"), recognized)
        assertEquals(listOf("好的"), captions)
        assertEquals(DialogueState.PROCESSING, service.conversation.snapshot.value.state)
        service.exitCurrentDialogue()
        assertEquals(0, engine.stoppedZone)
    }

    @Test
    fun `typed input uses engine port without ASR and adopts cloud result`() = runTest {
        val output = RecordingOutput()
        val recognized = mutableListOf<String?>()
        val calls = mutableListOf<String>()
        var requestId = ""
        val port = object : FakeEngine() {
            override fun submitText(requestId: String, text: String): TextSubmission {
                calls += "submit:$text"
                return TextSubmission.ACCEPTED
            }
            override fun finalizeTextInput(requestId: String): Boolean {
                calls += "finalize:$requestId"
                return true
            }
        }

        val service = service(output, onRecognized = recognized::add, engine = port)
        assertEquals(TextSubmission.ACCEPTED, service.submitText(" 导航到机场 ") { requestId = it })
        assertEquals(DialogueState.PROCESSING, service.conversation.snapshot.value.state)
        assertEquals(requestId, service.conversation.snapshot.value.turnId)
        assertEquals(listOf("导航到机场"), recognized)
        assertEquals("submit:导航到机场", calls.first())
        assertEquals("finalize:$requestId", calls.last())

        service.onTurnResult(requestId, EngineResult.Cloud(TextReply("好的")))
        assertEquals(DialogueState.RESPONDING, service.conversation.snapshot.value.state)
        assertEquals(listOf(requestId to "好的"), output.spoken)
    }

    @Test
    fun `current cloud reply reaches output and advances dialogue`() = runTest {
        val output = RecordingOutput()
        val recognized = mutableListOf<String?>()
        val replies = mutableListOf<String>()
        val service = service(output, onRecognized = recognized::add, onReply = replies::add)

        service.onWake(WakeEvent("wake", 1, "fixture"))
        val turn = service.conversation.beginCapture()
        service.conversation.openCapture(turn)
        service.conversation.onInputFinalized(turn)
        service.onTurnResult(turn, EngineResult.Cloud(TextReply("你好", asrText = "今天天气")))

        assertEquals(listOf("今天天气"), recognized)
        assertEquals(listOf("你好"), replies)
        assertEquals(listOf(turn to "你好"), output.spoken)
        assertEquals(DialogueState.RESPONDING, service.conversation.snapshot.value.state)
    }

    @Test
    fun `late semantic from old turn cannot execute or speak`() = runTest {
        val output = RecordingOutput()
        var executions = 0
        val service = service(output, onExecute = { executions++ })
        service.onWake(WakeEvent("wake", 1, "fixture"))

        val old = service.conversation.beginCapture()
        service.conversation.openCapture(old)
        service.onAsrTurnEstablished(old, RecognitionSource.LOCAL)
        val current = service.conversation.beginCapture()
        service.conversation.openCapture(current)
        service.onAsrTurnEstablished(current, RecognitionSource.CLOUD)
        service.onTurnResult(old, EngineResult.Cloud(TextReply("不应播报")))

        assertEquals(current, service.conversation.snapshot.value.turnId)
        assertTrue(output.spoken.isEmpty())
        assertEquals(0, executions)
    }

    @Test
    fun `exit closes dialogue and late semantic remains inert`() = runTest {
        val output = RecordingOutput()
        val service = service(output)
        service.onWake(WakeEvent("wake", 1, "fixture"))
        val turn = service.conversation.beginCapture()
        service.conversation.openCapture(turn)
        service.onAsrTurnEstablished(turn, RecognitionSource.LOCAL)

        service.exitCurrentDialogue()
        service.onTurnResult(turn, EngineResult.Cloud(TextReply("不应播报")))

        assertEquals(DialogueState.DORMANT, service.conversation.snapshot.value.state)
        assertTrue(output.spoken.isEmpty())
        assertTrue(PlaybackInterruptionReason.INTERACTION_CLOSED in output.stops)
    }

    @Test
    fun `each dialogue transition renews ten seconds and repeated playback state does not`() = runTest {
        val output = RecordingOutput()
        val service = service(output, scope = backgroundScope)
        service.onWake(WakeEvent("wake", 1, "fixture"))
        val turn = service.conversation.beginCapture()
        service.conversation.openCapture(turn)
        service.onAsrTurnEstablished(turn, RecognitionSource.LOCAL)

        advanceTimeBy(9_000)
        service.conversation.onInputFinalized(turn)
        advanceTimeBy(9_000)
        assertEquals(DialogueState.PROCESSING, service.conversation.snapshot.value.state)
        service.onTurnResult(turn, EngineResult.Cloud(TextReply("好的")))
        advanceTimeBy(9_000)
        assertEquals(DialogueState.RESPONDING, service.conversation.snapshot.value.state)
        service.onPlaybackLifecycle(turn, PlaybackStage.STARTED)
        advanceTimeBy(9_999)
        assertEquals(DialogueState.SPEAKING, service.conversation.snapshot.value.state)
        service.onPlaybackLifecycle(turn, PlaybackStage.STARTED)

        advanceTimeBy(1)
        runCurrent()
        assertEquals(DialogueState.DORMANT, service.conversation.snapshot.value.state)
        assertEquals(PlaybackInterruptionReason.INTERACTION_CLOSED, output.stops.last())
    }

    @Test
    fun `ten seconds of processing expires the turn and discards late semantic`() = runTest {
        val output = RecordingOutput()
        val service = service(output, scope = backgroundScope)
        service.onWake(WakeEvent("wake", 1, "fixture"))
        val turn = service.conversation.beginCapture()
        service.conversation.openCapture(turn)
        service.onAsrTurnEstablished(turn, RecognitionSource.LOCAL)
        service.conversation.onInputFinalized(turn)

        advanceTimeBy(9_999)
        assertEquals(DialogueState.PROCESSING, service.conversation.snapshot.value.state)
        advanceTimeBy(1)
        runCurrent()
        service.onTurnResult(turn, EngineResult.Cloud(TextReply("迟到的结果")))

        assertEquals(DialogueState.DORMANT, service.conversation.snapshot.value.state)
        assertTrue(output.spoken.isEmpty())
    }

    @Test
    fun `ten seconds after wake exits an unanswered dialogue`() = runTest {
        val service = service(RecordingOutput(), scope = backgroundScope)
        service.onWake(WakeEvent("wake", 1, "fixture"))

        advanceTimeBy(9_999)
        assertEquals(DialogueState.LISTENING, service.conversation.snapshot.value.state)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(DialogueState.DORMANT, service.conversation.snapshot.value.state)
    }

    private fun service(
        output: RecordingOutput,
        onRecognized: (String?) -> Unit = {},
        onReply: (String) -> Unit = {},
        onExecute: () -> Unit = {},
        engine: EngineSessionControl = FakeEngine(),
        scope: CoroutineScope = CoroutineScope(kotlinx.coroutines.test.StandardTestDispatcher()),
    ): VoiceBusinessService = VoiceBusinessService(
        tts = output,
        engine = engine,
        business = BusinessHandler {
            onExecute()
            BusinessResult.applied()
        },
        scope = scope,
        onRecognizedText = onRecognized,
        onReplyText = onReply,
    )

    private open class FakeEngine : EngineSessionControl {
        override var recognitionEnabled = false
        override fun confirmTurn(recordId: String) = Unit
        override fun releaseReplyText(recordId: String) = Unit
        var startedZone: Int? = null
        var stoppedZone: Int? = null
        override fun startRecognition(doa: Int): EngineCommandResult {
            startedZone = doa
            recognitionEnabled = true
            return EngineCommandResult.Accepted
        }
        override fun stopRecognition(doa: Int): EngineCommandResult {
            stoppedZone = doa
            recognitionEnabled = false
            return EngineCommandResult.Accepted
        }
        override fun submitText(requestId: String, text: String) = TextSubmission.NO_ROUTE
        override fun finalizeTextInput(requestId: String) = false
    }

    private class RecordingOutput : TtsOutput {
        override val speaking = kotlinx.coroutines.flow.MutableStateFlow(false)
        val spoken = mutableListOf<Pair<String, String>>()
        val stops = mutableListOf<PlaybackInterruptionReason>()

        override fun speak(turnId: String, text: String) { spoken += turnId to text }
        override fun play(turnId: String, reply: AudioReply) = Unit
        override fun playStream(turnId: String, reply: StreamingAudioReply, onComplete: (AudioStreamEnd) -> Unit) = Unit
        override fun playRealtimeStream(
            token: RealtimePlaybackToken,
            reply: StreamingAudioReply,
            onComplete: (AudioStreamEnd) -> Unit,
        ) = Unit
        override fun stop(reason: PlaybackInterruptionReason) { stops += reason }
    }
}
