package com.autovoice.dm

import com.autovoice.business.api.BoundTaskPort
import com.autovoice.business.api.CommitResult
import com.autovoice.business.api.TaskStamp
import com.autovoice.business.api.TaskUpdate
import com.autovoice.business.api.BusinessHandler
import com.autovoice.business.api.AdoptedInputHandler
import com.autovoice.business.api.AdoptedTurn
import com.autovoice.business.api.BusinessResult
import com.autovoice.business.api.DialogueTask
import com.autovoice.business.api.GuardRejection
import com.autovoice.business.api.GuardRejectionReason
import com.autovoice.business.api.InputExpectation
import com.autovoice.business.api.TaskEnd
import com.autovoice.business.api.TaskEndReason
import com.autovoice.tts.api.PlaybackInterruptionReason
import com.autovoice.tts.api.PlaybackStage
import com.autovoice.tts.api.RealtimePlaybackToken
import com.autovoice.tts.api.TtsOutput
import com.autovoice.voiceengine.api.AsrEvent
import com.autovoice.voiceengine.api.Capture
import com.autovoice.voiceengine.api.CaptureEvent
import com.autovoice.voiceengine.api.EngineEvents
import com.autovoice.voiceengine.api.WakeEvent
import com.autovoice.voiceengine.api.RecognitionSource
import com.autovoice.dm.dialog.DialogueState
import com.autovoice.voicecore.AudioReply
import com.autovoice.voicecore.AudioStreamEnd
import com.autovoice.voicecore.Intent
import com.autovoice.voicecore.StreamingAudioReply
import com.autovoice.voicecore.TextReply
import com.autovoice.voiceengine.api.EngineResult
import com.autovoice.voiceengine.api.EngineCommandResult
import com.autovoice.voiceengine.api.EngineDialoguePort
import com.autovoice.voiceengine.api.MicrophoneRoute
import com.autovoice.voiceengine.api.RecognitionListener
import com.autovoice.voiceengine.api.Registration
import com.autovoice.voiceengine.api.SemanticListener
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
    @Test fun streamStartCannotReenterWakeOrCloseWithTheOutgoingRecord() = runTest {
        lateinit var service: VoiceBusinessService
        val attempts = mutableListOf<Boolean>()
        val published = mutableListOf<String>()
        service = VoiceBusinessService(
            tts = RecordingOutput(), scope = backgroundScope,
            business = BusinessHandler { error("unexpected business") },
            engine = object : FakeEngine() {
                override fun restartRecognitionForWake(doa: Int): EngineCommandResult {
                    if (doa == 2) attempts += service.beginExternalStream("old")
                    return EngineCommandResult.Accepted
                }
            },
            onTaskChanged = { task, end ->
                task?.let { published += it.key.originRecordId }
                if (end?.reason == TaskEndReason.CANCELLED) attempts += service.beginExternalStream("new")
            },
        )
        service.onWake(WakeEvent("", 1, "first"))
        assertTrue(service.conversation.beginExplicitText("old"))
        service.onWake(WakeEvent("", 2, "second"))
        assertEquals(listOf(false), attempts)
        assertEquals(null, service.activeTask)
        assertTrue(service.conversation.beginExplicitText("new"))
        assertTrue(service.beginExternalStream("new"))
        service.close()
        assertEquals(listOf(false, false), attempts)
        assertEquals(listOf("new"), published)
        assertEquals(null, service.activeTask)
    }

    @Test fun wakeRejectsPriorAndReentrantEmptySlotWritesUntilTheSessionChanges() = runTest {
        lateinit var port: BoundTaskPort<Any>
        lateinit var before: TaskStamp
        lateinit var during: TaskStamp
        val results = mutableListOf<CommitResult>()
        val effects = mutableListOf<String>()
        fun write(stamp: TaskStamp) = port.commit(stamp, stamp.recordId) {
            TaskUpdate("context", InputExpectation("ask", 1000)) { effects += stamp.recordId }
        }
        val service = VoiceBusinessService(
            tts = RecordingOutput(), scope = backgroundScope,
            business = BusinessHandler { error("unexpected business") },
            engine = object : FakeEngine() {
                override fun restartRecognitionForWake(doa: Int): EngineCommandResult {
                    results += write(before)
                    during = port.stamp("during")
                    results += write(during)
                    return EngineCommandResult.Accepted
                }
            },
        )
        port = service.taskPorts("example").open()
        before = port.stamp("old")
        service.onWake(WakeEvent("", 2, "wake"))
        assertEquals(listOf(CommitResult.STALE, CommitResult.STALE), results)
        assertEquals(CommitResult.STALE, write(during))
        assertEquals(null, service.activeTask)
        assertEquals(CommitResult.ACCEPTED, write(port.stamp("new")))
        assertEquals(listOf("new"), effects)
        service.close()
    }

    @Test fun onlyTheAdmittedTextCanCarryItsEmptyStampAcrossWake() = runTest {
        lateinit var port: BoundTaskPort<Any>
        lateinit var captured: TaskStamp
        val service = VoiceBusinessService(
            tts = RecordingOutput(), scope = backgroundScope,
            business = BusinessHandler { error("unexpected business") },
            engine = object : FakeEngine() {
                override fun reserveText(requestId: String, text: String) = TextSubmission.ACCEPTED
                override fun commitText(requestId: String) = true
            },
            adoptedInput = object : AdoptedInputHandler {
                override fun capture(turnId: String, text: String?) { captured = port.stamp(turnId) }
                override fun transcript(turnId: String, text: String) = Unit
                override fun adopt(turn: AdoptedTurn): String? = null
            },
        )
        port = service.taskPorts("example").open()
        val other = port.stamp("other")
        assertEquals(TextSubmission.ACCEPTED, service.submitText("request"))
        assertEquals(CommitResult.STALE, port.commit(other, "other") { error("stale") })
        assertEquals(CommitResult.ACCEPTED, port.commit(captured, captured.recordId) {
            TaskUpdate("choice", InputExpectation("ask", 1000))
        })
        assertEquals(service.conversation.snapshot.value.sessionId, requireNotNull(port.active).key.sessionId)
        service.close()
        assertEquals(null, port.active)
        assertEquals(CommitResult.STALE, port.commit(port.stamp("late"), "late") { error("closed") })
    }

    @Test fun zoneChangeRevokesTasksBeforeCaptureButManualAndTypedContinuationKeepThem() = runTest {
        val events = mutableListOf<String>()
        val input = HistoryInput(events)
        val port = object : FakeEngine() {
            override fun reserveText(requestId: String, text: String) = TextSubmission.ACCEPTED
            override fun commitText(requestId: String) = true
        }
        val service = VoiceBusinessService(
            tts = RecordingOutput(), engine = port, scope = backgroundScope,
            business = BusinessHandler { error("stale execution") },
            adoptedInput = input,
        )
        service.onWake(WakeEvent("", 2, "first"))
        input.record("导航", "选哪个")
        service.onWake(WakeEvent("", 2, "manual"))
        assertEquals(1, input.history.size)
        service.onFollowUpExpired(requireNotNull(service.conversation.snapshot.value.sessionId))
        assertEquals(TextSubmission.ACCEPTED, service.submitText("第二个"))
        assertEquals(2, port.startedZone)
        assertEquals(2, service.conversation.snapshot.value.doa)
        assertEquals(listOf("第二个"), events)
        input.record("查询天气", "晴天")
        service.onWake(WakeEvent("唤醒", 3, "change"))
        service.onCapture(CaptureEvent.Started(Capture("rear", 3), false))
        service.onCapture(CaptureEvent.Opened(Capture("rear", 3)))
        assertEquals(emptyList<Any>(), input.history)
        service.onCapture(CaptureEvent.Started(Capture("back", 2), false))
        assertEquals(2, service.conversation.snapshot.value.doa)
        service.onTurnResult("rear", EngineResult.Cloud(TextReply("迟到")))
        assertEquals(null, service.conversation.snapshot.value.recordId)
        service.exitCurrentDialogue()
        assertEquals(listOf("第二个", "reset", "rear", "reset", "back", "reset"), events)
        service.close()
    }

    @Test fun streamingHistoryRequiresCurrentTurnAndAppliedAction() = runTest {
        val intent = Intent("1.0", "climate", "apply", emptyMap(), 1.0, "climate")
        fun checkStream(result: BusinessResult?, stale: Boolean = false) {
            val input = HistoryInput(mutableListOf())
            val output = RecordingOutput()
            val captions = mutableListOf<String>()
            val recognized = mutableListOf<String?>()
            var executions = 0
            val service = VoiceBusinessService(
                tts = output, engine = FakeEngine(), scope = backgroundScope,
                business = BusinessHandler { executions++; requireNotNull(result) },
                onReplyText = captions::add, onRecognizedText = recognized::add,
                adoptedInput = input,
            )
            service.onWake(WakeEvent("wake", 1, "start"))
            val capture = Capture("voice", 1)
            service.onCapture(CaptureEvent.Started(capture, false))
            service.onCapture(CaptureEvent.Opened(capture))
            val asr = AsrEvent("voice", 1, RecognitionSource.CLOUD, "打开空调", true)
            service.onRecognized(asr)
            val reply = StreamingAudioReply("audio/pcm", 16000, 1, "pcm16",
                kotlinx.coroutines.channels.Channel(), kotlinx.coroutines.CompletableDeferred())
            service.onTurnResult("voice", EngineResult.Cloud(reply))
            service.onRecognized(asr.copy(text = "迟到的识别"))
            if (stale) service.onWake(WakeEvent("wake", 1, "next"))
            output.completeStream(AudioStreamEnd("已打开", result?.let { intent }, if (stale) "旧字幕" else ""))
            val accepted = !stale && (result == null || result.status == BusinessResult.Status.APPLIED)
            assertEquals(if (accepted) listOf(mapOf("user" to "打开空调", "assistant" to "已打开")) else emptyList(),
                input.history)
            assertEquals(if (accepted) listOf("已打开") else emptyList(), captions)
            assertEquals(listOf("打开空调"), recognized)
            assertEquals(if (stale || result == null) 0 else 1, executions)
            service.close()
        }
        checkStream(null)
        checkStream(BusinessResult.applied())
        checkStream(BusinessResult.failed())
        checkStream(BusinessResult.rejected())
        checkStream(BusinessResult(BusinessResult.Status.DUPLICATE))
        checkStream(BusinessResult.applied(), stale = true)
    }

    @Test fun onlyTheWinnerCanSubmitTheOriginalTextAndNoLegacyActionOrSpeechEscapes() = runTest {
        val events = mutableListOf<String>()
        val output = RecordingOutput()
        val capture = Capture("spoken", 1)
        val service = VoiceBusinessService(
            tts = output, engine = FakeEngine(), scope = backgroundScope,
            business = BusinessHandler { error("legacy navigation reached executor") },
            adoptedInput = object : AdoptedInputHandler {
                override fun capture(turnId: String, text: String?) { events += "capture-$turnId" }
                override fun transcript(turnId: String, text: String) { events += "asr-$text" }
                override fun adopt(turn: AdoptedTurn): String {
                    events += "winner-${turn.turnId}"
                    assertEquals("", turn.text)
                    assertEquals("navigate", turn.intent?.intent)
                    return "请选择地点"
                }
            },
        )
        service.onWake(WakeEvent("wake", 1, "wake"))
        service.onCapture(CaptureEvent.Started(capture, false))
        service.onCapture(CaptureEvent.Opened(capture))
        service.onRecognized(AsrEvent("spoken", 1, RecognitionSource.CLOUD, "确认", false))
        service.onRecognized(AsrEvent("spoken", 1, RecognitionSource.CLOUD, "示例站", true))
        val result = EngineResult.Cloud(AudioReply("audio/pcm", byteArrayOf(1), "已启动",
            Intent("1.0", "navigation", "navigate", emptyMap(), 1.0, "navigation.dialog"), "确认"))
        service.onTurnResult("spoken", result)
        service.onTurnResult("spoken", result)
        assertEquals(listOf("capture-spoken", "asr-示例站", "winner-spoken"), events)
        assertEquals(listOf("spoken" to "请选择地点"), output.spoken)
        service.close()
    }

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
            override fun restartRecognitionForWake(doa: Int): EngineCommandResult {
                calls += "wake:$doa"
                return super.restartRecognitionForWake(doa)
            }
        }
        val service = service(RecordingOutput(), engine = engine)
        service.onWake(WakeEvent("wake", 1, "first"))
        service.onWake(WakeEvent("wake", 2, "second"))
        assertEquals(listOf("wake:1", "wake:2"), calls)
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
            override fun reserveText(requestId: String, text: String): TextSubmission {
                calls += "submit:$text"
                return TextSubmission.ACCEPTED
            }
            override fun confirmTurn(recordId: String) { calls += "confirm:$recordId" }
            override fun releaseReplyText(recordId: String) { calls += "release:$recordId" }
            override fun commitText(requestId: String): Boolean {
                calls += "finalize:$requestId"
                return true
            }
        }

        val service = service(output, onRecognized = recognized::add, engine = port,
            onTurnAdmitted = { calls += "admitted:$it" })
        assertEquals(TextSubmission.ACCEPTED, service.submitText(" 导航到机场 ") { requestId = it })
        assertEquals(DialogueState.PROCESSING, service.conversation.snapshot.value.state)
        assertEquals(requestId, service.conversation.snapshot.value.recordId)
        assertEquals(listOf("导航到机场"), recognized)
        assertEquals(listOf("submit:导航到机场", "confirm:$requestId", "admitted:$requestId", "finalize:$requestId"), calls)

        service.onTurnResult("stale-turn", EngineResult.Cloud(TextReply("迟到")))
        service.onTurnResult(requestId, EngineResult.Cloud(TextReply("好的")))
        assertEquals(listOf("release:$requestId"), calls.filter { it.startsWith("release:") })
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

        assertEquals(current, service.conversation.snapshot.value.recordId)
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
    fun `long playback is not idle and follow up expires only after completion`() = runTest {
        val output = RecordingOutput()
        val replies = mutableListOf<String>()
        val service = service(output, onReply = replies::add, scope = backgroundScope)
        service.onWake(WakeEvent("wake", 1, "fixture"))
        val turn = service.conversation.beginCapture()
        service.conversation.openCapture(turn)
        service.onAsrTurnEstablished(turn, RecognitionSource.LOCAL)

        advanceTimeBy(9_000)
        service.conversation.onInputFinalized(turn)
        advanceTimeBy(9_000)
        assertEquals(DialogueState.PROCESSING, service.conversation.snapshot.value.state)
        service.onTurnResult(turn, EngineResult.Cloud(TextReply("## 本地新闻", speakText = "本地新闻")))
        assertEquals("## 本地新闻", replies.last())
        assertEquals(turn to "本地新闻", output.spoken.last())
        advanceTimeBy(14_900)
        assertEquals(DialogueState.RESPONDING, service.conversation.snapshot.value.state)
        service.onPlaybackLifecycle(turn, PlaybackStage.STARTED)
        advanceTimeBy(9_999)
        assertEquals(DialogueState.SPEAKING, service.conversation.snapshot.value.state)
        service.onPlaybackLifecycle(turn, PlaybackStage.STARTED)

        advanceTimeBy(180_000)
        runCurrent()
        assertEquals(DialogueState.SPEAKING, service.conversation.snapshot.value.state)
        assertTrue(PlaybackInterruptionReason.INTERACTION_CLOSED !in output.stops)
        service.onPlaybackLifecycle(turn, PlaybackStage.COMPLETED)
        advanceTimeBy(9_999)
        assertEquals(DialogueState.LISTENING, service.conversation.snapshot.value.state)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(DialogueState.DORMANT, service.conversation.snapshot.value.state)
        assertEquals(PlaybackInterruptionReason.INTERACTION_CLOSED, output.stops.last())
    }

    @Test
    fun `follow up speech just before timeout survives until recognition`() = runTest {
        val output = RecordingOutput()
        val service = service(output, scope = backgroundScope)
        service.onWake(WakeEvent("wake", 1, "fixture"))
        val first = service.conversation.beginCapture()
        service.conversation.openCapture(first)
        service.onAsrTurnEstablished(first, RecognitionSource.LOCAL)
        service.conversation.onInputFinalized(first)
        service.onTurnResult(first, EngineResult.Cloud(TextReply("新闻")))
        service.onPlaybackLifecycle(first, PlaybackStage.STARTED)
        service.onPlaybackLifecycle(first, PlaybackStage.COMPLETED)
        advanceTimeBy(9_900)
        val next = Capture("follow-up", 1)
        service.onCapture(CaptureEvent.Started(next, true))
        service.onCapture(CaptureEvent.Opened(next))
        advanceTimeBy(800)
        service.onAsrTurnEstablished(next.recordId, RecognitionSource.LOCAL)
        assertEquals(next.recordId, service.conversation.snapshot.value.recordId)
        service.onCapture(CaptureEvent.Finalized(next))
        service.onTurnResult(next.recordId, EngineResult.Cloud(TextReply("第二条")))
        assertEquals(next.recordId to "第二条", output.spoken.last())
    }

    @Test
    fun `interruption and failure release a speaking turn`() = runTest {
        for (stage in listOf(PlaybackStage.FAILED, PlaybackStage.INTERRUPTED)) {
            val service = service(RecordingOutput(), scope = backgroundScope)
            service.onWake(WakeEvent("wake", 1, "fixture"))
            val turn = service.conversation.beginCapture()
            service.conversation.openCapture(turn)
            service.onAsrTurnEstablished(turn, RecognitionSource.LOCAL)
            service.conversation.onInputFinalized(turn)
            service.onTurnResult(turn, EngineResult.Cloud(TextReply("新闻")))
            service.onPlaybackLifecycle(turn, PlaybackStage.STARTED)
            service.onPlaybackLifecycle(turn, stage)
            assertEquals(DialogueState.LISTENING, service.conversation.snapshot.value.state)
        }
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

    @Test
    fun `failed acceptance callback cancels the reserved text without committing`() {
        val calls = mutableListOf<String>()
        val port = object : FakeEngine() {
            override fun reserveText(requestId: String, text: String) = TextSubmission.ACCEPTED
            override fun commitText(requestId: String) = true.also { calls += "commit" }
            override fun cancelText(requestId: String) = true.also { calls += "cancel" }
        }
        val service = service(RecordingOutput(), engine = port)
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException::class.java) {
            service.submitText("导航") { error("subscriber failed") }
        }
        assertEquals(listOf("cancel"), calls)
    }

    @Test
    fun `text submitted from an admission callback is busy and releases its reservation`() {
        lateinit var service: VoiceBusinessService
        val committed = mutableListOf<String>()
        val cancelled = mutableListOf<String>()
        val port = object : FakeEngine() {
            override fun reserveText(requestId: String, text: String) = TextSubmission.ACCEPTED
            override fun commitText(requestId: String) = true.also { committed += requestId }
            override fun cancelText(requestId: String) = true.also { cancelled += requestId }
        }
        service = service(RecordingOutput(), engine = port, onTurnAdmitted = {
            assertEquals(TextSubmission.BUSY, service.submitText("nested request"))
        })
        assertEquals(TextSubmission.ACCEPTED, service.submitText("first request"))
        assertEquals(1, committed.size)
        assertEquals(1, cancelled.size)
        org.junit.jupiter.api.Assertions.assertNotEquals(committed.single(), cancelled.single())
        assertEquals(committed.single(), service.conversation.snapshot.value.recordId)
    }

    @Test
    fun admittedNewsHasIndependentPlaybackBudget() = runTest {
        val output = RecordingOutput()
        lateinit var emit: (String,String?) -> Unit
        val stream = object : com.autovoice.business.api.NewsOutput {
            override fun begin(turn: String, publish: (String,String?) -> Unit) { emit = publish }
            override fun cancel(turn: String): String? = null
        }
        val taskEvents = mutableListOf<TaskEnd>()
        val service = service(
            output, scope = backgroundScope, news = stream,
            onTaskChanged = { _, end -> end?.let(taskEvents::add) },
        )
        service.onWake(WakeEvent("wake", 1, "fixture"))
        val turn = service.conversation.beginCapture()
        service.conversation.openCapture(turn)
        service.onAsrTurnEstablished(turn, RecognitionSource.LOCAL)
        service.conversation.onInputFinalized(turn)
        val intent = com.autovoice.voicecore.Intent("1.0","news","read_briefing",emptyMap(),1.0,"llm.news")
        service.onTurnResult(turn,EngineResult.Cloud(com.autovoice.voicecore.ActionReply(intent,"正在整理新闻")))
        assertEquals(com.autovoice.business.api.TaskStatus.EXECUTING, service.activeTask?.status)
        assertEquals("document", service.activeTask?.domain)
        emit("今日", null)
        advanceTimeBy(17_900)
        assertEquals(0, output.spoken.size)
        repeat(2) { emit("今日新闻", "新闻口播") }
        assertEquals(null, service.activeTask)
        assertEquals(listOf(TaskEndReason.COMPLETED), taskEvents.map { it.reason })
        advanceTimeBy(12_000)
        assertEquals(listOf(turn to "新闻口播"),output.spoken)
        assertEquals(DialogueState.RESPONDING, service.conversation.snapshot.value.state)
        service.onPlaybackLifecycle(turn, com.autovoice.tts.api.PlaybackStage.STARTED)
        advanceTimeBy(16_000)
        assertEquals(DialogueState.SPEAKING, service.conversation.snapshot.value.state)
        service.close()
    }

    @Test
    fun `AC-RACE-1 retired session rejects late ASR and semantic with STALE_SESSION`() = runTest {
        val output = RecordingOutput()
        val rejections = mutableListOf<GuardRejection>()
        val recognized = mutableListOf<String?>()
        var executions = 0
        val service = service(
            output, onRecognized = recognized::add, onExecute = { executions++ },
            onGuardRejection = rejections::add,
        )
        service.onWake(WakeEvent("wake", 1, "first"))
        val old = Capture("old-record", 1)
        service.onCapture(CaptureEvent.Started(old, false))
        service.onCapture(CaptureEvent.Opened(old))
        service.onAsrTurnEstablished(old.recordId, RecognitionSource.LOCAL)
        service.onWake(WakeEvent("wake", 1, "second"))
        val newSession = service.conversation.snapshot.value.sessionId
        rejections.clear()

        service.onRecognized(AsrEvent(old.recordId, 1, RecognitionSource.CLOUD, "迟到文本", false))
        service.onTurnResult(old.recordId, EngineResult.Cloud(TextReply("不应播报")))

        assertEquals(listOf(GuardRejectionReason.STALE_SESSION, GuardRejectionReason.STALE_SESSION),
            rejections.map { it.reason })
        assertEquals(newSession, service.conversation.snapshot.value.sessionId)
        assertEquals(null, service.conversation.snapshot.value.recordId)
        assertTrue(output.spoken.isEmpty())
        assertTrue(recognized.isEmpty())
        assertEquals(0, executions)
        service.close()
    }

    @Test
    fun `AC-RACE-2 old record in live session rejects late semantic with STALE_RECORD`() = runTest {
        val output = RecordingOutput()
        val rejections = mutableListOf<GuardRejection>()
        var executions = 0
        val service = service(output, onExecute = { executions++ }, onGuardRejection = rejections::add)
        service.onWake(WakeEvent("wake", 1, "fixture"))
        val old = Capture("old-record", 1)
        service.onCapture(CaptureEvent.Started(old, false))
        service.onCapture(CaptureEvent.Opened(old))
        service.onAsrTurnEstablished(old.recordId, RecognitionSource.LOCAL)
        val current = Capture("current-record", 1)
        service.onCapture(CaptureEvent.Started(current, false))
        service.onCapture(CaptureEvent.Opened(current))
        service.onAsrTurnEstablished(current.recordId, RecognitionSource.LOCAL)
        rejections.clear()

        service.onTurnResult(old.recordId, EngineResult.Cloud(TextReply("不应播报")))

        assertEquals(listOf(GuardRejectionReason.STALE_RECORD), rejections.map { it.reason })
        assertEquals(current.recordId, service.conversation.snapshot.value.recordId)
        assertTrue(output.spoken.isEmpty())
        assertEquals(0, executions)
        service.close()
    }

    @Test
    fun `AC-RACE-6 old playback completion cannot settle the newer speaking record`() = runTest {
        val output = RecordingOutput()
        val rejections = mutableListOf<GuardRejection>()
        val service = service(output, onGuardRejection = rejections::add)
        service.onWake(WakeEvent("wake", 1, "fixture"))
        val old = Capture("old-record", 1)
        service.onCapture(CaptureEvent.Started(old, false))
        service.onCapture(CaptureEvent.Opened(old))
        service.onAsrTurnEstablished(old.recordId, RecognitionSource.LOCAL)
        service.onTurnResult(old.recordId, EngineResult.Cloud(TextReply("旧回复")))
        service.onPlaybackLifecycle(old.recordId, PlaybackStage.STARTED)

        val current = Capture("current-record", 1)
        service.onCapture(CaptureEvent.Started(current, false))
        service.onCapture(CaptureEvent.Opened(current))
        service.onAsrTurnEstablished(current.recordId, RecognitionSource.LOCAL)
        service.onTurnResult(current.recordId, EngineResult.Cloud(TextReply("新回复")))
        service.onPlaybackLifecycle(current.recordId, PlaybackStage.STARTED)
        val before = service.conversation.snapshot.value
        assertEquals(DialogueState.SPEAKING, before.state)
        rejections.clear()

        service.onPlaybackLifecycle(old.recordId, PlaybackStage.COMPLETED)
        service.onPlaybackLifecycle(old.recordId, PlaybackStage.FAILED)

        assertEquals(listOf(GuardRejectionReason.STALE_RECORD, GuardRejectionReason.STALE_RECORD),
            rejections.map { it.reason })
        assertEquals(before, service.conversation.snapshot.value)
        assertEquals(current.recordId, service.conversation.snapshot.value.recordId)
        service.close()
    }

    @Test
    fun `AC-RACE-7 exit ends an active task exactly once and never replays it`() = runTest {
        val ended = mutableListOf<TaskEnd>()
        val service = service(
            RecordingOutput(), scope = backgroundScope,
            onTaskChanged = { _, end -> end?.let(ended::add) },
        )
        service.onWake(WakeEvent("wake", 1, "fixture"))
        val tasks = service.taskPorts("navigation").open()
        tasks.commit(tasks.stamp("origin-record"), "origin-record") {
            TaskUpdate("context", InputExpectation("choice", 30_000))
        }
        val activeKey = requireNotNull(service.activeTask).key

        service.exitCurrentDialogue()
        service.exitCurrentDialogue()
        service.onWake(WakeEvent("wake", 1, "again"))

        assertEquals(listOf(activeKey to TaskEndReason.CANCELLED), ended.map { it.key to it.reason })
        assertEquals(DialogueState.LISTENING, service.conversation.snapshot.value.state)
        assertEquals(null, service.activeTask)
        service.close()
    }

    @Test
    fun `external domain stream uses the unified task slot and completes or expires`() = runTest {
        val ended = mutableListOf<TaskEnd>()
        val service = service(
            RecordingOutput(), scope = backgroundScope,
            onTaskChanged = { _, end -> end?.let(ended::add) },
        )
        service.onWake(WakeEvent("wake", 1, "fixture"))
        assertTrue(service.conversation.beginExplicitText("guide-request"))
        assertTrue(service.conversation.onFinalSemantic("guide-request"))
        val record = requireNotNull(service.conversation.snapshot.value.recordId)

        assertTrue(service.beginExternalStream(record))
        assertEquals("external_stream", service.activeTask?.domain)
        assertEquals(com.autovoice.business.api.TaskStatus.EXECUTING, service.activeTask?.status)
        service.completeExternalStream(record)
        assertEquals(null, service.activeTask)

        assertTrue(service.beginExternalStream(record))
        advanceTimeBy(60_001)
        assertEquals(null, service.activeTask)
        assertEquals(listOf(TaskEndReason.COMPLETED, TaskEndReason.EXPIRED), ended.map { it.reason })
        service.close()
    }

    @Test
    fun `cancelled responses cannot execute or consume a later generation completion`() = runTest {
        val output = RecordingOutput()
        var executions = 0
        val service = service(output, onExecute = { executions++ }, scope = backgroundScope)
        val end = AudioStreamEnd("退出闲聊", Intent("1.0", "conversation", "exit_chat", emptyMap(), 1.0, "test"))
        fun stream() = StreamingAudioReply(
            "audio/pcm", 16_000, 1, "pcm16",
            kotlinx.coroutines.channels.Channel(), kotlinx.coroutines.CompletableDeferred(),
        )
        val old = stream()
        service.onRealtimeReply(7, "same-id", old)
        val late = output.completeRealtime
        service.onRealtimeReply(8, "same-id", stream())
        old.completion.cancel()
        late(end)
        assertEquals(0, executions)
        output.completeRealtime(end)
        output.completeRealtime(end)
        assertEquals(1, executions)
        service.close()
    }

    @Test
    fun `realtime does not execute vehicle commands`() = runTest {
        val output = RecordingOutput()
        var executions = 0
        val service = service(output, onExecute = { executions++ }, scope = backgroundScope)
        val reply = StreamingAudioReply(
            "audio/pcm", 16_000, 1, "pcm16",
            kotlinx.coroutines.channels.Channel(), kotlinx.coroutines.CompletableDeferred(),
        )
        service.onRealtimeReply(7, "realtime-response", reply)
        val intent = Intent("1.0", "window", "power_on", emptyMap(), 1.0, "test")
        output.completeRealtime(AudioStreamEnd("开窗", intent))
        assertEquals(0, executions)
        service.close()
    }

    @Test
    fun `realtime intent executes with realtime scope while main dialogue is dormant`() = runTest {
        val output = RecordingOutput()
        var executions = 0
        val service = service(output, onExecute = { executions++ }, scope = backgroundScope)
        service.onWake(WakeEvent("wake", 1, "fixture"))
        service.resetDialogue()
        assertEquals(DialogueState.DORMANT, service.conversation.snapshot.value.state)
        assertEquals(null, service.conversation.snapshot.value.sessionId)

        val intent = Intent("1.0", "conversation", "exit_chat", emptyMap(), 1.0, "test")
        val reply = StreamingAudioReply(
            "audio/pcm", 16_000, 1, "pcm16",
            kotlinx.coroutines.channels.Channel(),
            kotlinx.coroutines.CompletableDeferred(),
        )
        service.onRealtimeReply(7, "realtime-response", reply)
        output.completeRealtime(AudioStreamEnd("退出闲聊", intent))

        assertEquals(1, executions)
        service.close()
    }

    @Test
    fun `follow up idle timeout preserves a task with its own longer lifetime until new wake`() = runTest {
        val ended = mutableListOf<TaskEnd>()
        val service = service(
            RecordingOutput(), scope = backgroundScope,
            onTaskChanged = { _, end -> end?.let(ended::add) },
        )
        service.onWake(WakeEvent("wake", 1, "fixture"))
        val turn = service.conversation.beginCapture()
        service.conversation.openCapture(turn)
        service.onAsrTurnEstablished(turn, RecognitionSource.LOCAL)
        assertTrue(service.beginExternalStream(turn))
        assertEquals("external_stream", service.activeTask?.domain)

        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(DialogueState.DORMANT, service.conversation.snapshot.value.state)
        assertEquals("external_stream", service.activeTask?.domain)
        assertEquals(com.autovoice.business.api.TaskStatus.EXECUTING, service.activeTask?.status)

        service.onWake(WakeEvent("wake", 2, "fixture"))
        assertEquals(null, service.activeTask)
        assertEquals(TaskEndReason.ABORTED, ended.last().reason)
        service.close()
    }

    @Test
    fun `session boundary result still reports execution and reply after self reset`() = runTest {
        val output = RecordingOutput()
        val texts = mutableListOf<String>()
        val executions = mutableListOf<String>()
        lateinit var serviceRef: VoiceBusinessService
        val handler = BusinessHandler {
            serviceRef.resetDialogue()
            BusinessResult.applied(speakText = "好的，已退出当前对话", sessionBoundary = true)
        }
        val service = service(
            output, onReply = texts::add, scope = backgroundScope,
            businessHandler = handler,
            onExecution = { recordId, _, result -> executions += "$recordId:${result.status}" },
        )
        serviceRef = service
        service.onWake(WakeEvent("wake", 1, "fixture"))
        val turn = service.conversation.beginCapture()
        service.conversation.openCapture(turn)
        service.onAsrTurnEstablished(turn, RecognitionSource.LOCAL)
        service.conversation.onInputFinalized(turn)
        val intent = Intent("1.0", "conversation", "exit_dialogue", emptyMap(), 1.0, "test")
        service.onTurnResult(turn, EngineResult.Cloud(com.autovoice.voicecore.ActionReply(intent, "fallback")))

        assertEquals(DialogueState.DORMANT, service.conversation.snapshot.value.state)
        assertEquals(listOf("$turn:APPLIED"), executions)
        assertEquals(listOf("好的，已退出当前对话"), texts)
        assertEquals(turn to "好的，已退出当前对话", output.spoken.lastOrNull())
        service.close()
    }

    @Test fun acceptedTextReadReplacesExistingTaskOnce() = runTest {
        val ended = mutableListOf<TaskEnd>()
        val port = object : FakeEngine() {
            override fun reserveText(requestId: String, text: String) = TextSubmission.ACCEPTED
            override fun commitText(requestId: String) = true
        }
        val service = service(RecordingOutput(), engine = port, scope = backgroundScope,
            onTaskChanged = { _, end -> end?.let(ended::add) })
        service.onWake(WakeEvent("wake", 1, "fixture"))
        val navigation = service.taskPorts("navigation").open()
        navigation.commit(navigation.stamp("origin-record"), "origin-record") {
            TaskUpdate("context", InputExpectation("choice", 30_000))
        }
        val key = requireNotNull(service.activeTask).key
        assertEquals(TextSubmission.ACCEPTED, service.submitText("杭州明天会下雨吗"))
        val id = requireNotNull(service.conversation.snapshot.value.recordId)
        service.onTurnResult(id, EngineResult.Cloud(TextReply("杭州明天小雨")))
        assertEquals(listOf(key to TaskEndReason.REPLACED), ended.map { it.key to it.reason })
        assertEquals(null, service.activeTask)
        service.close()
    }

    @Test fun queryDoesNotClaimTaskSlot() = runTest {
        val output = RecordingOutput()
        val captions = mutableListOf<String>()
        var changes = 0
        val service = service(output, onReply = captions::add, onTaskChanged = { _, _ -> changes++ },
            onExecute = { error("a read cannot execute a command") }, scope = backgroundScope)
        service.onWake(WakeEvent("wake", 1, "weather"))
        val record = service.conversation.beginCapture()
        service.conversation.openCapture(record)
        service.conversation.onInputFinalized(record)
        val answer = "今天是十二月十五日，要查哪个城市的天气？"
        service.onTurnResult(record, EngineResult.Cloud(TextReply(answer, asrText = "今天几号，明天会下雨吗")))
        assertEquals(listOf(answer), captions)
        assertEquals(listOf(record to answer), output.spoken)
        assertEquals(0, changes)
        service.close()
    }

    @Test fun shortReplyCannotCrossSession() = runTest {
        val output = RecordingOutput()
        val service = service(output, scope = backgroundScope, onExecute = { error("old answer adopted") })
        service.onWake(WakeEvent("wake", 1, "old"))
        val old = Capture("old-weather", 1)
        service.onCapture(CaptureEvent.Started(old, false))
        service.onCapture(CaptureEvent.Opened(old))
        service.onAsrTurnEstablished(old.recordId, RecognitionSource.LOCAL)
        service.onWake(WakeEvent("wake", 2, "new"))
        val snapshot = service.conversation.snapshot.value
        service.onTurnResult(old.recordId, EngineResult.Cloud(TextReply("杭州明天有小雨", asrText = "杭州")))
        assertEquals(snapshot, service.conversation.snapshot.value)
        assertTrue(output.spoken.isEmpty())
        service.close()
    }

    private fun service(
        output: RecordingOutput,
        onRecognized: (String?) -> Unit = {},
        onReply: (String) -> Unit = {},
        onExecute: () -> Unit = {},
        engine: FakeEngine = FakeEngine(),
        onTurnAdmitted: (String) -> Unit = {},
        scope: CoroutineScope = CoroutineScope(kotlinx.coroutines.test.StandardTestDispatcher()),
        news: com.autovoice.business.api.NewsOutput? = null,
        onGuardRejection: (GuardRejection) -> Unit = {},
        onTaskChanged: (DialogueTask<Any>?, TaskEnd?) -> Unit = { _, _ -> },
        businessHandler: BusinessHandler? = null,
        onExecution: (String, Intent, BusinessResult) -> Unit = { _, _, _ -> },
    ): VoiceBusinessService = VoiceBusinessService(
        documents = news,
        tts = output,
        engine = engine,
        onTurnAdmitted = onTurnAdmitted,
        business = businessHandler ?: BusinessHandler { command ->
            onExecute()
            BusinessResult.applied(
                continuation = if (command.intent.domain == "news" &&
                    command.intent.intent == "read_briefing"
                ) BusinessResult.Continuation.STREAM_DOCUMENT else BusinessResult.Continuation.SPEAK,
            )
        },
        onExecution = onExecution,
        scope = scope,
        onRecognizedText = onRecognized,
        onReplyText = onReply,
        onGuardRejection = onGuardRejection,
        onTaskChanged = onTaskChanged,
    )

    private open class FakeEngine : EngineDialoguePort {
        override fun restartRecognitionForWake(doa: Int) = startRecognition(doa)
        override fun cancelText(requestId: String) = false
        override fun confirmTurn(recordId: String) = Unit
        override fun releaseReplyText(recordId: String) = Unit
        var startedZone: Int? = null
        var stoppedZone: Int? = null
        var lastRoute: MicrophoneRoute = MicrophoneRoute.Idle
        override fun startRecognition(doa: Int): EngineCommandResult {
            startedZone = doa
            return EngineCommandResult.Accepted
        }
        override fun stopRecognition(doa: Int): EngineCommandResult {
            stoppedZone = doa
            return EngineCommandResult.Accepted
        }
        override fun reserveText(requestId: String, text: String) = TextSubmission.NO_ROUTE
        override fun commitText(requestId: String) = false
        override fun setRoute(route: MicrophoneRoute) { lastRoute = route }
        override fun registerRecognitionListener(listener: RecognitionListener) = Registration {}
        override fun registerSemanticListener(listener: SemanticListener) = Registration {}
    }

    private class RecordingOutput : TtsOutput {
        override val speaking = kotlinx.coroutines.flow.MutableStateFlow(false)
        val spoken = mutableListOf<Pair<String, String>>()
        val stops = mutableListOf<PlaybackInterruptionReason>()

        override fun speak(turnId: String, text: String) { spoken += turnId to text }
        override fun play(turnId: String, reply: AudioReply) = Unit
        lateinit var completeStream: (AudioStreamEnd) -> Unit
        override fun playStream(turnId: String, reply: StreamingAudioReply, onComplete: (AudioStreamEnd) -> Unit) {
            completeStream = onComplete
        }
        override fun playRealtimeStream(
            token: RealtimePlaybackToken,
            reply: StreamingAudioReply,
            onComplete: (AudioStreamEnd) -> Unit,
        ) {
            completeRealtime = onComplete
        }
        lateinit var completeRealtime: (AudioStreamEnd) -> Unit
        override fun stop(reason: PlaybackInterruptionReason) { stops += reason }
    }

    /** Test-local memory seam; the production coordinator now lives in :business. */
    private class HistoryInput(private val events: MutableList<String>) : AdoptedInputHandler {
        val history = mutableListOf<Map<String, String>>()
        private val users = linkedMapOf<String, String>()
        private val adopted = mutableSetOf<String>()

        override fun capture(turnId: String, text: String?) {
            events += text ?: turnId
            users[turnId] = text.orEmpty()
        }

        override fun transcript(turnId: String, text: String) {
            if (turnId !in adopted) users[turnId] = text
        }

        override fun adopt(turn: AdoptedTurn): String? {
            adopted += turn.turnId
            if (!turn.cloud && turn.text.isNotBlank()) users[turn.turnId] = turn.text
            return null
        }

        override fun reply(turnId: String, text: String) {
            val user = users[turnId].orEmpty()
            if (turnId in adopted && user.isNotBlank() && text.isNotBlank()) {
                history += mapOf("user" to user, "assistant" to text)
            }
        }

        override fun resetMemory() {
            history.clear()
            users.clear()
            adopted.clear()
        }

        override fun endInteraction() {
            events += "reset"
            resetMemory()
        }

        fun record(user: String, assistant: String) {
            history += mapOf("user" to user, "assistant" to assistant)
        }
    }
}
