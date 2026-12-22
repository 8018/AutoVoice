package com.autovoice.app

import com.autovoice.engine.channels.MicrophoneRouter
import com.autovoice.app.RecordingSession
import com.autovoice.voicebusiness.dialog.microphoneRoute
import com.autovoice.engine.channels.RecordingLifecycleSnapshot
import com.autovoice.audiofrontend.capture.RecordingCapture
import com.autovoice.audiofrontend.vad.VadEvent
import com.autovoice.engine.channels.WakeWordPort
import com.autovoice.voicebusiness.dialog.DialogueSnapshot
import com.autovoice.voicebusiness.dialog.DialogueState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RecordingCoordinatorTest {
    @Test fun rejectedChatAndLateSignalsCannotReopenCapture() = runTest {
        val capture = FakeCapture()
        val pipeline = FakePipeline()
        var last = RecordingLifecycleSnapshot()
        val router = coordinator(capture, FakeWakeWord(), pipeline) { last = it }
        router.onForeground()
        runCurrent()
        capture.monitoringResult = false
        assertFalse(router.setChatMode(true))
        assertFalse(router.isChatLocked)
        capture.monitoringResult = true
        assertTrue(router.setChatMode(true))
        val old = pipeline.signal
        assertFalse(last.chatReady)
        old(com.autovoice.voiceengine.api.ChatSignal.FAILED)
        runCurrent()
        assertFalse(last.recording)
        assertTrue(router.setChatMode(true))
        old(com.autovoice.voiceengine.api.ChatSignal.READY)
        runCurrent()
        assertFalse(last.chatReady)
        pipeline.signal(com.autovoice.voiceengine.api.ChatSignal.READY)
        runCurrent()
        assertTrue(last.chatReady)
        router.stopRecording()
        assertFalse(last.chatMode)
        assertEquals(2, pipeline.finishRealtime)
    }

    @Test fun `assistant requires monitoring and one invocation stops at speech end`() = runTest {
        val capture = FakeCapture()
        val pipeline = FakePipeline()
        val router = coordinator(capture, FakeWakeWord(), pipeline) {}
        router.startAssistantTurn()
        assertFalse(router.isRecording)
        router.onForeground()
        runCurrent()
        router.startAssistantTurn()
        router.startAssistantTurn()
        assertTrue(router.isRecording)
        assertEquals(1, pipeline.events.count { it == "wake" })
        capture.vad.emit(VadEvent.SpeechStart)
        runCurrent()
        capture.vad.emit(VadEvent.SpeechEnd)
        runCurrent()
        assertFalse(router.isRecording)
    }

    @Test fun `wake turn owns capture then routes vad and completed audio in order`() = runTest {
        val capture = FakeCapture().apply {
            segments = listOf(byteArrayOf(7, 8))
            processedTail = ByteArray(64) { 2 }
        }
        val wake = FakeWakeWord()
        val pipeline = FakePipeline()
        val states = mutableListOf<RecordingLifecycleSnapshot>()
        val coordinator = coordinator(capture, wake, pipeline) { states += it }
        runCurrent()

        coordinator.onForeground()
        runCurrent()
        assertTrue(wake.armed)

        coordinator.deliverWake("小麦小麦")
        assertEquals(listOf(false), capture.startPreRoll)
        assertEquals(listOf("wake", "listening:true"), pipeline.events.take(2))

        repeat(10) { capture.pcm.emit(ByteArray(960) { 1 }) }
        runCurrent()
        capture.vad.emit(VadEvent.SpeechStart)
        runCurrent()
        capture.vad.emit(VadEvent.SpeechEnd)
        runCurrent()

        assertEquals(10, pipeline.streamingBlocks)
        assertEquals(1, pipeline.finishStreaming)
        assertEquals(listOf(byteArrayOf(7, 8).toList()), pipeline.cloudSegments.map(ByteArray::toList))
        assertEquals(9_664, pipeline.turnSegments.single().size)
        assertFalse(states.last().recording)
    }

    @Test fun `wake phrase supersedes a provisional playback capture before it can submit audio`() = runTest {
        val capture = FakeCapture()
        val wake = FakeWakeWord()
        val pipeline = FakePipeline()
        val router = coordinator(capture, wake, pipeline, isSpeaking = { true }) {}
        router.onForeground()
        runCurrent()
        router.setPlaybackSpeaking(true)
        capture.raw.emit(byteArrayOf(1))
        runCurrent()
        assertEquals(listOf("listening:false"), pipeline.events)

        // IVW needs the rest of the phrase after the auxiliary VAD has detected speech.
        wake.onAudio = { router.deliverWake(wake.keyword) }
        capture.raw.emit(byteArrayOf(2))
        runCurrent()
        router.deliverWake(wake.keyword)
        assertEquals(listOf("listening:false", "stream:cancel", "listening:false", "wake", "listening:true"), pipeline.events)
        assertEquals(listOf(true, false), capture.startPreRoll)
        assertTrue(pipeline.turnSegments.isEmpty())
        assertTrue(router.isRecording)
        assertFalse(wake.armed)
    }

    @Test fun `realtime chat exclusively receives raw pcm and resumes wake after exit`() = runTest {
        val capture = FakeCapture()
        val wake = FakeWakeWord()
        val pipeline = FakePipeline()
        val coordinator = coordinator(capture, wake, pipeline) {}
        runCurrent()
        coordinator.onForeground()
        runCurrent()

        assertTrue(coordinator.setChatMode(true))
        capture.raw.emit(byteArrayOf(1, 2, 3))
        capture.pcm.emit(ByteArray(960))
        runCurrent()

        assertEquals(1, pipeline.startRealtime)
        assertEquals(listOf(listOf<Byte>(1, 2, 3)), pipeline.realtimeBlocks.map(ByteArray::toList))
        assertTrue(pipeline.turnSegments.isEmpty())

        assertTrue(coordinator.setChatMode(false))
        runCurrent()
        assertEquals(1, pipeline.finishRealtime)
        assertEquals(1, pipeline.dialogueResets)
        assertTrue(wake.armed)
    }

    @Test fun `dialogue exit disables follow up and rearms wake`() = runTest {
        val capture = FakeCapture()
        val wake = FakeWakeWord()
        val pipeline = FakePipeline()
        val coordinator = coordinator(capture, wake, pipeline) {}
        runCurrent()
        coordinator.onForeground()
        runCurrent()

        val waiting = DialogueSnapshot(DialogueState.LISTENING, "interaction")
        pipeline.dialogueSnapshot = waiting
        coordinator.applyRoute(waiting.microphoneRoute())
        assertTrue(capture.followUpEnabled)

        pipeline.dialogueSnapshot = DialogueSnapshot()
        coordinator.applyRoute(pipeline.dialogueSnapshot.microphoneRoute())
        runCurrent()

        assertFalse(capture.followUpEnabled)
        assertTrue(wake.armed)
    }

    @Test fun `microphone readiness failure closes the interaction`() = runTest {
        val capture = FakeCapture()
        val pipeline = FakePipeline()
        val coordinator = coordinator(capture, FakeWakeWord(), pipeline) {}
        runCurrent()
        coordinator.onForeground()
        runCurrent()
        capture.monitoringResult = false
        val waiting = DialogueSnapshot(DialogueState.LISTENING, "interaction")
        pipeline.dialogueSnapshot = waiting
        coordinator.applyRoute(waiting.microphoneRoute())
        assertEquals(listOf("interaction"), pipeline.hardExpiredInteractions)
        assertFalse(capture.followUpEnabled)
    }

    @Test fun `queued follow up detection cannot reopen capture after dialogue exit`() = runTest {
        val capture = FakeCapture()
        val wake = FakeWakeWord()
        val pipeline = FakePipeline()
        val coordinator = coordinator(capture, wake, pipeline) {}
        runCurrent()
        coordinator.onForeground()
        runCurrent()
        val waiting = DialogueSnapshot(DialogueState.LISTENING, "interaction")
        pipeline.dialogueSnapshot = waiting
        coordinator.applyRoute(waiting.microphoneRoute())
        capture.detectFollowUp = {
            // Detection was already in flight when the exit semantic reset the dialogue.
            pipeline.dialogueSnapshot = DialogueSnapshot()
            coordinator.applyRoute(pipeline.dialogueSnapshot.microphoneRoute())
            true
        }
        capture.raw.emit(byteArrayOf(1, 2))
        runCurrent()

        assertFalse(coordinator.isRecording)
        assertFalse(capture.followUpEnabled)
        assertTrue(capture.startPreRoll.isEmpty())
        assertTrue(wake.armed)
    }

    @Test fun `queued speech from an earlier listening window cannot start the next one`() = runTest {
        val capture = FakeCapture()
        val pipeline = FakePipeline()
        val coordinator = coordinator(capture, FakeWakeWord(), pipeline) {}
        coordinator.onForeground()
        runCurrent()
        val first = DialogueSnapshot(
            DialogueState.LISTENING,
            sessionId = "interaction",
            followUpOriginRecordId = "old-origin",
        )
        pipeline.dialogueSnapshot = first
        coordinator.applyRoute(first.microphoneRoute())
        capture.detectFollowUp = {
            pipeline.dialogueSnapshot = first.copy(followUpOriginRecordId = "new-origin")
            coordinator.applyRoute(pipeline.microphoneRoute)
            true
        }
        capture.raw.emit(byteArrayOf(1, 2))
        runCurrent()
        assertFalse(coordinator.isRecording)
        assertTrue(capture.followUpEnabled)
    }

    @Test fun `follow up detection still starts capture while dialogue is listening`() = runTest {
        val capture = FakeCapture().apply { detectFollowUp = { true } }
        val pipeline = FakePipeline()
        val coordinator = coordinator(capture, FakeWakeWord(), pipeline) {}
        runCurrent()
        coordinator.onForeground()
        runCurrent()
        val waiting = DialogueSnapshot(DialogueState.LISTENING, "interaction")
        pipeline.dialogueSnapshot = waiting
        coordinator.applyRoute(waiting.microphoneRoute())
        capture.raw.emit(byteArrayOf(1, 2))
        runCurrent()
        assertTrue(coordinator.isRecording)
        assertEquals(listOf(true), capture.startPreRoll)
    }

    @Test fun `capture start failure rolls back pipeline and reports permission`() = runTest {
        val capture = FakeCapture().apply { startResult = false }
        val pipeline = FakePipeline()
        val states = mutableListOf<RecordingLifecycleSnapshot>()
        val coordinator = coordinator(capture, FakeWakeWord(), pipeline) { states += it }
        runCurrent()

        coordinator.startManualTurn()

        assertEquals(listOf("wake", "listening:true", "listening:false"), pipeline.events)
        assertEquals(1, pipeline.dialogueResets)
        assertTrue(states.last().permissionRequired)
        assertFalse(coordinator.isRecording)
    }

    @Test fun `capture configuration pauses monitoring and reports new capability before rearm`() = runTest {
        val capture = FakeCapture()
        val wake = FakeWakeWord()
        val pipeline = FakePipeline()
        val states = mutableListOf<RecordingLifecycleSnapshot>()
        val coordinator = coordinator(capture, wake, pipeline) { states += it }
        runCurrent()
        coordinator.onForeground()
        runCurrent()
        assertTrue(capture.monitoring)
        assertTrue(wake.armed)

        coordinator.reconfigureCapture {
            assertFalse(capture.monitoring, "配置替换前必须先释放共享麦克风")
            capture.vadAvailable = false
        }

        assertFalse(wake.armed)
        assertTrue(states.last().vadUnavailable)
        coordinator.applyRoute(DialogueSnapshot().microphoneRoute())
        runCurrent()
        assertTrue(capture.monitoring)
        assertTrue(wake.armed)
    }

    @Test fun `cancelled wake setup cannot arm or stop a replacement setup`() = runTest {
        val capture = FakeCapture()
        val wake = FakeWakeWord()
        val states = mutableListOf<RecordingLifecycleSnapshot>()
        val coordinator = coordinator(capture, wake, FakePipeline()) { states += it }
        wake.onInitialize = {
            wake.onInitialize = {}
            coordinator.reconfigureCapture {}
            coordinator.onForeground()
        }
        coordinator.onForeground()
        runCurrent()
        assertEquals(1, wake.armCalls)
        assertTrue(capture.monitoring)
        assertTrue(wake.armed)
        assertTrue(states.none { it.wakeError != null })
    }

    @Test fun `physical stop finalizes accepted audio and keeps wake and follow-up off until restart`() = runTest {
        val capture = FakeCapture().apply {
            segments = listOf(byteArrayOf(5))
            processedTail = ByteArray(9600)
        }
        val wake = FakeWakeWord()
        val pipeline = FakePipeline()
        val router = coordinator(capture, wake, pipeline) {}
        assertFalse(capture.monitoring)
        assertTrue(router.startRecording())
        runCurrent()
        assertTrue(wake.armed)
        assertTrue(pipeline.events.isEmpty())
        router.startManualTurn(requirePhysicalCapture = true)
        router.stopRecording()
        assertEquals(9600, pipeline.turnSegments.single().size)
        assertEquals(1, pipeline.finishStreaming)
        assertEquals(0, pipeline.dialogueResets)
        router.applyRoute(com.autovoice.voiceengine.api.MicrophoneRoute.FollowUp("interaction", "origin"))
        router.applyRoute(com.autovoice.voiceengine.api.MicrophoneRoute.Idle)
        router.deliverWake("late")
        router.startManualTurn(requirePhysicalCapture = true)
        runCurrent()
        assertEquals(1, capture.startPreRoll.size)
        assertFalse(wake.armed)
        assertFalse(capture.monitoring)
        assertFalse(capture.followUpEnabled)
        assertTrue(router.startRecording())
        runCurrent()
        assertTrue(wake.armed)
    }

    @Test fun `physical stop during wake admission invalidates the pending input`() = runTest {
        val capture = FakeCapture()
        val pipeline = FakePipeline()
        val router = coordinator(capture, FakeWakeWord(), pipeline) {}
        pipeline.duringWake = { router.stopRecording() }
        assertTrue(router.startRecording())
        router.deliverWake("late")
        runCurrent()
        assertTrue(capture.startPreRoll.isEmpty())
        assertFalse(capture.monitoring)
        assertFalse(router.isRecording)
    }

    private fun kotlinx.coroutines.test.TestScope.coordinator(
        capture: FakeCapture,
        wake: FakeWakeWord,
        pipeline: FakePipeline,
        isSpeaking: () -> Boolean = { false },
        onState: (RecordingLifecycleSnapshot) -> Unit,
    ) = MicrophoneRouter(
        capture = capture,
        wakeWord = wake,
        pipeline = pipeline,
        // 协调器持有常驻监控任务,注入 backgroundScope(共享调度器,测试体结束自动取消)
        scope = backgroundScope,
        isPlaybackSpeaking = isSpeaking,
        onState = onState,
        ioDispatcher = StandardTestDispatcher(testScheduler),
    )

    private class FakeCapture : RecordingCapture {
        val pcm = MutableSharedFlow<ByteArray>(extraBufferCapacity = 16)
        val raw = MutableSharedFlow<ByteArray>(extraBufferCapacity = 16)
        val vad = MutableSharedFlow<VadEvent>(extraBufferCapacity = 16)
        override val pcmBlocks = pcm
        override val rawPcmBlocks = raw
        override val vadEvents = vad
        override var vadAvailable = true
        override var openMicBargeInAvailable = true
        var startResult = true
        var segments = emptyList<ByteArray>()
        var processedTail = byteArrayOf()
        var monitoring = false
        var followUpEnabled = false
        var bargeInListening = false
        var detectFollowUp: () -> Boolean = { false }
        val startPreRoll = mutableListOf<Boolean>()

        var monitoringResult = true
        override fun startMonitoring(): Boolean {
            monitoring = monitoringResult
            return monitoringResult
        }
        override fun stopMonitoring() { monitoring = false }
        override fun setOpenMicBargeInListening(enabled: Boolean) { bargeInListening = enabled }
        override fun setFollowUpListening(enabled: Boolean) { followUpEnabled = enabled }
        override fun detectOpenMicBargeIn(block: ByteArray) = bargeInListening
        override fun detectFollowUpSpeech(block: ByteArray) = detectFollowUp()
        override fun start(includeBargeInPreRoll: Boolean): Boolean {
            startPreRoll += includeBargeInPreRoll
            return startResult
        }
        override fun stop() = Unit
        override fun finishProcessedAudio() = processedTail
        override fun finishSegments() = segments
        override fun close() = Unit
    }

    private class FakeWakeWord : WakeWordPort {
        override val keyword = "小麦小麦"
        var initialized = false
        var armed = false
        var armCalls = 0
        var onInitialize: () -> Unit = {}
        override fun initialize() { initialized = true;onInitialize() }
        override fun arm() { armed = true;armCalls++ }
        var onAudio: () -> Unit = {}
        override fun accept(pcm: ByteArray) { if (armed) onAudio() }
        override fun pause() { armed = false }
        override fun disarm() { armed = false }
        override fun close() = Unit
    }

    private class FakePipeline : RecordingSession() {
        override var dialogueSnapshot = DialogueSnapshot()
        val events = mutableListOf<String>()
        var streamingBlocks = 0
        var finishStreaming = 0
        val cloudSegments = mutableListOf<ByteArray>()
        val turnSegments = mutableListOf<ByteArray>()
        val realtimeBlocks = mutableListOf<ByteArray>()
        var startRealtime = 0
        var finishRealtime = 0
        var dialogueResets = 0
        val hardExpiredInteractions = mutableListOf<String>()

        var duringWake: () -> Unit = {}
        override fun onWake(keyword: String) { events += "wake"; duringWake() }
        override fun onListeningStart(interruptPlayback: Boolean) { events += "listening:$interruptPlayback" }
        override fun onListeningStop() { events += "listening:false" }
        override fun onVadStart() { events += "vad:start" }
        override fun onVadEnd() { events += "vad:end" }
        override fun appendStreamingCloudAudio(block: ByteArray) { streamingBlocks++ }
        override fun finishStreamingCloudAudio() { finishStreaming++ }
        override fun cancelStreamingCloudAudio() { events += "stream:cancel" }
        override fun onCloudSegment(segment: ByteArray) { cloudSegments += segment }
        override fun onTurnSegment(segment: ByteArray) { turnSegments += segment }
        override fun appendRealtimeChatAudio(block: ByteArray) { realtimeBlocks += block }
        lateinit var signal: (com.autovoice.voiceengine.api.ChatSignal) -> Unit
        override fun startRealtimeChat(signal: (com.autovoice.voiceengine.api.ChatSignal) -> Unit) {
            this.signal = signal
            startRealtimeChat()
        }
        override fun startRealtimeChat() { startRealtime++ }
        override fun finishRealtimeChat() { finishRealtime++ }
        override fun onSessionExpired(interactionId: String) {
            hardExpiredInteractions += interactionId
        }
        override fun resetDialogue() {
            dialogueResets++
            dialogueSnapshot = DialogueSnapshot()
        }
    }
}
