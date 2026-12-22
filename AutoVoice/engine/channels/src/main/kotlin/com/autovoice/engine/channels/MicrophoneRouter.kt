package com.autovoice.engine.channels

import com.autovoice.voiceengine.api.ChatSignal

import com.autovoice.audiofrontend.capture.CaptureFrontendBatch
import com.autovoice.audiofrontend.capture.RecordingCapture
import com.autovoice.audiofrontend.vad.VadEvent
import com.autovoice.voiceengine.api.MicrophoneRoute
import com.autovoice.voicecore.health.rethrowCancellationOrFatal
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

data class RecordingLifecycleSnapshot(
    val recording: Boolean = false,
    val wakeListening: Boolean = false,
    val permissionRequired: Boolean = false,
    val vadUnavailable: Boolean = false,
    val openMicBargeInAvailable: Boolean = false,
    val wakeError: String? = null,
    val chatMode: Boolean = false,
    val chatReady: Boolean = false,
    val chatActivity: Long = 0,
)

/**
 * Owns the microphone-use lifecycle, not dialogue state, ASR/NLU, arbitration or playback.
 * Exactly one shared capture is routed to wake monitoring, a normal turn, follow-up VAD or realtime.
 */
class MicrophoneRouter(
    private val capture: RecordingCapture,
    private val wakeWord: WakeWordPort,
    private val pipeline: MicrophoneEvents,
    private val scope: CoroutineScope,
    private val isPlaybackSpeaking: () -> Boolean,
    private val onState: (RecordingLifecycleSnapshot) -> Unit,
    private val onLocalSegment: (ByteArray) -> Unit = {},
    private val onLog: (String) -> Unit = {},
    private val onWakeError: (Throwable) -> Unit = {},
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : AutoCloseable {
    private val trackStrategy: CaptureTrackStrategy = CaptureTrackStrategy.forCapture(capture)
    private val jobs = mutableListOf<Job>()
    private val denoisedBlocks = mutableListOf<ByteArray>()
    private val cloudStreamLock = Any()
    // Coordinator lock precedes Recorder locks. Recorder signals only outside its own locks.
    private val captureBatchLock = Any()
    private var activeInputEpoch: Long? = null
    private var chatGeneration = 0L
    private var realtimeSessionActive = false
    private var stopAfterOpenDrain = false
    private val cloudPreRoll = ArrayDeque<ByteArray>()

    @Volatile private var state = RecordingLifecycleSnapshot(vadUnavailable = !capture.vadAvailable)
    @Volatile private var foreground = false
    @Volatile private var recording = false
    @Volatile private var chatLocked = false
    @Volatile private var wakeTurn = false
    @Volatile private var startingTurn = false
    @Volatile private var cloudVadActive = false
    @Volatile private var route: MicrophoneRoute = MicrophoneRoute.Idle
    private var captureGeneration = 0L
    private var wakeInitialized = false
    private var wakeSetupJob: Job? = null

    val currentRoute: MicrophoneRoute get() = route
    val isRecording: Boolean get() = recording
    val isChatLocked: Boolean get() = chatLocked

    init {
        onState(state)
        capture.frontendBatchSignal?.let { signal -> jobs += scope.launch {
            signal.collect { synchronized(captureBatchLock) { consumeOpenBatches() } }
        } }
        jobs += scope.launch {
            capture.pcmBlocks.collect { block -> synchronized(captureBatchLock) { onDenoisedBlock(block) } }
        }
        jobs += scope.launch(ioDispatcher) {
            capture.rawPcmBlocks.collect(::onRawBlock)
        }
        jobs += scope.launch {
            capture.vadEvents.collect { event -> synchronized(captureBatchLock) { onVadEvent(event) } }
        }
    }

    fun startManualTurn(requirePhysicalCapture: Boolean = false) =
        openTurn(null, requirePhysicalCapture)

    fun startAssistantTurn() = openTurn(null, requirePhysicalCapture = true, stopOnSilence = true)

    /** DM may synchronously enable recognition and publish a new input route on another thread. */
    private fun openTurn(keyword: String?, requirePhysicalCapture: Boolean, stopOnSilence: Boolean = keyword != null) {
        val epoch = synchronized(captureBatchLock) {
            if (chatLocked || startingTurn || (requirePhysicalCapture && !foreground)) return
            // A provisional playback capture keeps IVW armed. A real keyword supersedes its
            // unconfirmed audio and opens a new input after the wake listener admits recognition.
            if (recording && (keyword == null || !state.wakeListening)) return
            startingTurn = true
            if (recording) cancelTurn(rearm = false)
            captureGeneration
        }
        try {
            pipeline.onWake(keyword.orEmpty())
            synchronized(captureBatchLock) {
                if (epoch == captureGeneration && !chatLocked && (!requirePhysicalCapture || foreground)) {
                    startTurn(
                        fromWake = stopOnSilence, includeBargeInPreRoll = false,
                        interruptPlayback = true, entryType = if (keyword != null) "wake" else "button",
                    )
                }
            }
        } finally {
            synchronized(captureBatchLock) {
                if (captureGeneration == epoch) startingTurn = false
            }
        }
    }

    /** Signature kept for existing reflective/test callers; manual starts use the button entry type. */
    private fun startTurn(fromWake: Boolean, includeBargeInPreRoll: Boolean, interruptPlayback: Boolean) =
        startTurn(fromWake, includeBargeInPreRoll, interruptPlayback, "button")

    private fun startTurn(
        fromWake: Boolean,
        includeBargeInPreRoll: Boolean,
        interruptPlayback: Boolean,
        entryType: String,
    ) {
        if (recording) return
        // Capture is not ASR admission: keep the DM listening deadline running.
        capture.setFollowUpListening(false)
        if (interruptPlayback) pauseWakeObservation()
        if (isPlaybackSpeaking() && interruptPlayback) {
            onLog("检测到新轮录音，停止旧轮播放（barge-in）")
        }
        recording = true
        resetCloudStreamGate()
        wakeTurn = fromWake
        synchronized(denoisedBlocks) { denoisedBlocks.clear() }
        pipeline.onListeningStart(interruptPlayback, entryType)
        if (!capture.start(includeBargeInPreRoll)) {
            recording = false
            wakeTurn = false
            pipeline.onListeningStop()
            pipeline.onCaptureStartFailed()
            updateState { it.copy(recording = false, permissionRequired = true) }
            rearmWakeWhenIdle()
            return
        }
        activeInputEpoch = capture.inputEpoch
        updateState {
            it.copy(
                permissionRequired = false,
                vadUnavailable = !capture.vadAvailable,
                recording = true,
            )
        }
        synchronized(captureBatchLock) { consumeOpenBatches() }
    }

    /** Arms physical capture without opening a recognition turn. */
    fun startRecording(): Boolean = synchronized(captureBatchLock) {
        if (!capture.startMonitoring()) return false
        foreground = true
        when {
            chatLocked -> startChatCapture()
            route is MicrophoneRoute.FollowUp -> applyRoute(route)
            else -> startWakeMonitoring()
        }
        true
    }

    /** Close the physical source before any delayed wake/follow-up callback can rearm it. */
    fun stopRecording() = synchronized(captureBatchLock) {
        foreground = false
        captureGeneration++
        startingTurn = false
        wakeSetupJob?.cancel()
        wakeSetupJob = null
        try {
            capture.setFollowUpListening(false)
            capture.setOpenMicBargeInListening(false)
            pauseWakeObservation()
            if (chatLocked) {
                endChatCapture(clearMode = true)
            } else if (recording) stopTurn()
        } finally {
            capture.stopMonitoring()
            updateState { it.copy(wakeListening = false, openMicBargeInAvailable = false) }
        }
    }

    fun onForeground() {
        foreground = true
        if (chatLocked) startChatCapture() else startWakeMonitoring()
    }

    fun clearPermissionHint() = updateState { it.copy(permissionRequired = false) }

    fun onAudioPermissionGranted() {
        updateState { it.copy(permissionRequired = false) }
        if (chatLocked) startChatCapture() else startWakeMonitoring()
    }

    fun onPermissionDenied() {
        updateState { it.copy(permissionRequired = true) }
    }

    /**
     * Pauses the shared microphone before replacing capture configuration. The caller rebuilds the
     * engine immediately afterwards and [applyRoute] rearms the appropriate idle listener.
     */
    fun reconfigureCapture(configure: () -> Unit) {
        require(!recording && !chatLocked) { "capture cannot be reconfigured while recording" }
        wakeSetupJob?.cancel()
        wakeSetupJob = null
        pauseWakeObservation()
        capture.stopMonitoring()
        configure()
        updateState {
            it.copy(
                vadUnavailable = !capture.vadAvailable,
                wakeListening = false,
                openMicBargeInAvailable = false,
            )
        }
    }

    fun onBackground() = synchronized(captureBatchLock) {
        foreground = false
        captureGeneration++
        startingTurn = false
        capture.setFollowUpListening(false)
        pipeline.onBackgrounded()
        wakeSetupJob?.cancel()
        wakeSetupJob = null
        if (chatLocked) {
            endChatCapture(clearMode = true)
        } else if (recording) {
            cancelTurn(rearm = false)
        }
        pauseWakeObservation()
        capture.stopMonitoring()
        updateState { it.copy(wakeListening = false, openMicBargeInAvailable = false) }
    }

    fun stopTurn() = synchronized(captureBatchLock) {
        consumeOpenBatches(allowStop = false)
        stopTurnAfterDrain()
    }

    private fun stopTurnAfterDrain() {
        if (!recording || chatLocked) return
        val completion = capture.stopAndSnapshot()
        if (completion != null) {
            if (completion.inputEpoch != activeInputEpoch || completion.failure != null) {
                cancelTurn(rearm = false)
                return
            }
            // Snapshot owns its accepted range even if ongoing idle capture fails now.
            consumeCapturedBatches(completion.batches,allowStop = false)
        }
        recording = false
        if (trackStrategy.resetCloudGateBeforeStop()) resetCloudStreamGate()
        wakeTurn = false
        if (completion == null) capture.stop()
        updateState { it.copy(recording = false) }
        val tail = completion?.tail ?: capture.finishProcessedAudio()
        if (!trackStrategy.resetCloudGateBeforeStop()) {
            if (cloudVadActive && tail.isNotEmpty()) pipeline.appendStreamingCloudAudio(tail)
            resetCloudStreamGate()
        }
        val denoised = synchronized(denoisedBlocks) {
            if (tail.isNotEmpty()) denoisedBlocks += tail
            concatBlocks(denoisedBlocks).also { denoisedBlocks.clear() }
        }
        val cloudSegments = completion?.segments ?: capture.finishSegments()
        if (denoised.size >= MIN_SEGMENT_BYTES && cloudSegments.isNotEmpty()) {
            pipeline.finishStreamingCloudAudio()
        } else {
            pipeline.cancelStreamingCloudAudio()
        }
        cloudSegments.forEach(pipeline::onCloudSegment)
        if (denoised.size >= MIN_SEGMENT_BYTES) {
            onLocalSegment(denoised)
            pipeline.onTurnSegment(denoised)
        } else {
            onLog("录音过短（${denoised.size}B < ${MIN_SEGMENT_BYTES}B），丢弃不送识别")
            pipeline.onListeningStop()
        }
        // The input capture has released the microphone. If it was only noise, the same
        // LISTENING snapshot can now start an actual follow-up window.
        if (route is MicrophoneRoute.FollowUp) {
            applyRoute(pipeline.microphoneRoute)
        }
        rearmWakeWhenIdle()
    }

    fun cancelTurn(rearm: Boolean = true): Unit = synchronized(captureBatchLock) {
        if (!recording || chatLocked) return
        recording = false
        resetCloudStreamGate()
        wakeTurn = false
        capture.abortInput()
        synchronized(denoisedBlocks) { denoisedBlocks.clear() }
        pipeline.cancelStreamingCloudAudio()
        pipeline.onListeningStop()
        updateState { it.copy(recording = false) }
        if (rearm) rearmWakeWhenIdle()
    }

    fun setPlaybackSpeaking(speaking: Boolean) {
        capture.setOpenMicBargeInListening(speaking && !chatLocked)
    }

    fun applyRoute(next: MicrophoneRoute): Unit = synchronized(captureBatchLock) {
        route = next
        if (next is MicrophoneRoute.FollowUp) {
            armFollowUpListening(next)
        } else {
            capture.setFollowUpListening(false)
        }
        if (next == MicrophoneRoute.Idle) {
            if (recording && !chatLocked) cancelTurn(rearm = false)
            rearmWakeWhenIdle()
        }
    }

    fun setChatMode(enabled: Boolean): Boolean = synchronized(captureBatchLock) {
        if (chatLocked == enabled) return false
        if (enabled && recording) cancelTurn(rearm = false)
        chatLocked = enabled
        updateState { it.copy(chatMode = enabled) }
        if (enabled) {
            capture.setFollowUpListening(false)
            capture.setOpenMicBargeInListening(false)
            startChatCapture()
            if (!recording) {
                endChatCapture(clearMode = true)
                rearmWakeWhenIdle()
                return false
            }
        } else {
            endChatCapture()
            pipeline.onChatModeEnded()
            rearmWakeWhenIdle()
        }
        return true
    }

    private fun consumeOpenBatches(allowStop: Boolean = true) {
        if (!trackStrategy.usesBatchSignal) return
        val failure = capture.frontendFailure
        if (failure != null) {
            capture.drainFrontendBatches()
            if (recording && failure.inputEpoch == activeInputEpoch) {
                onLog(failure.error.code.message)
                if (chatLocked) {
                    endChatCapture(clearMode = true)
                    capture.stopMonitoring()
                } else cancelTurn(rearm = false)
            }
            return
        }
        consumeCapturedBatches(capture.drainFrontendBatches(),allowStop)
    }

    private fun consumeCapturedBatches(batches: List<CaptureFrontendBatch>, allowStop: Boolean) {
        for (event in batches) {
            if (chatLocked) {
                if (recording && event.inputEpoch == activeInputEpoch && activeInputEpoch != null)
                    event.batch.processedBlocks.forEach { pipeline.appendRealtimeChatAudio(it.pcm) }
                continue
            }
            if (event.inputEpoch == null) {
                val window = route as? MicrophoneRoute.FollowUp
                if (!recording && capture.detectAuxiliarySpeech(event,com.autovoice.audiofrontend.VadPurpose.BARGE_IN)) onOpenMicBargeInDetected()
                else if (!recording && window != null && capture.detectAuxiliarySpeech(event,com.autovoice.audiofrontend.VadPurpose.FOLLOW_UP)) onFollowUpSpeechDetected(window)
                continue
            }
            if (!recording || event.inputEpoch != activeInputEpoch) continue
            if (event.speechConfirmedForInput && !cloudVadActive) onVadEvent(VadEvent.SpeechStart)
            for (block in event.batch.processedBlocks) {
                val observations = event.batch.vadObservations.filter {
                    it.purpose == com.autovoice.audiofrontend.VadPurpose.SEGMENTATION &&
                        it.startSample < block.startSample + block.validSamples &&
                        it.startSample + it.validSamples > block.startSample
                }
                observations.flatMap { it.events }.filter { it == VadEvent.SpeechStart }.forEach(::onVadEvent)
                onDenoisedBlock(block.pcm)
                observations.flatMap { it.events }.filter { it == VadEvent.SpeechEnd }.forEach(::onVadEvent)
            }
        }
        val stop = stopAfterOpenDrain
        stopAfterOpenDrain = false
        if (stop && allowStop && recording) stopTurn()
    }

    private fun onDenoisedBlock(block: ByteArray) {
        if (!recording || chatLocked) return
        synchronized(denoisedBlocks) { denoisedBlocks.add(block) }
        val streamNow = synchronized(cloudStreamLock) {
            if (cloudVadActive) true else {
                cloudPreRoll.addLast(block.copyOf())
                while (cloudPreRoll.size > CLOUD_PRE_ROLL_BLOCKS) cloudPreRoll.removeFirst()
                false
            }
        }
        if (streamNow) pipeline.appendStreamingCloudAudio(block)
    }

    private fun onRawBlock(block: ByteArray) {
        if (chatLocked) {
            if (recording && trackStrategy.shouldForwardRawBlockToChat()) pipeline.appendRealtimeChatAudio(block)
            return
        }
        if (state.wakeListening) {
            runCatching { wakeWord.accept(block) }.onFailure(::onWakeFailure)
        }
        if (recording) return
        if (!trackStrategy.shouldDetectAuxiliaryOnRawBlock()) return // Open auxiliary observations come from the same processed batch, never raw PCM.
        val window = route as? MicrophoneRoute.FollowUp
        if (capture.detectOpenMicBargeIn(block)) {
            scope.launch { synchronized(captureBatchLock) { onOpenMicBargeInDetected() } }
        } else if (window != null && capture.detectFollowUpSpeech(block)) {
            scope.launch { synchronized(captureBatchLock) { onFollowUpSpeechDetected(window) } }
        }
    }

    private fun onVadEvent(event: VadEvent) {
        if (!recording || chatLocked) return
        when (event) {
            VadEvent.SpeechStart -> {
                pipeline.onVadStart()
                val preRoll = synchronized(cloudStreamLock) {
                    cloudVadActive = true
                    cloudPreRoll.toList().also { cloudPreRoll.clear() }
                }
                preRoll.forEach(pipeline::appendStreamingCloudAudio)
            }
            VadEvent.SpeechEnd -> {
                synchronized(cloudStreamLock) {
                    cloudVadActive = false
                    cloudPreRoll.clear()
                }
                pipeline.onVadEnd()
                if (wakeTurn && recording) {
                    if (trackStrategy.deferWakeStopUntilBatchDrain()) stopAfterOpenDrain = true else stopTurn()
                }
            }
        }
    }

    private fun startWakeMonitoring() {
        if (chatLocked || !foreground || recording || wakeSetupJob?.isActive == true) return
        wakeSetupJob = scope.launch(ioDispatcher) {
            synchronized(captureBatchLock) {
                if (!canMonitorWake() || !capture.startMonitoring()) return@launch
            }
            try {
                if (!wakeInitialized) {
                    wakeWord.initialize()
                    currentCoroutineContext().ensureActive()
                    wakeInitialized = true
                }
                val context = currentCoroutineContext()
                synchronized(captureBatchLock) {
                    context.ensureActive()
                    if (!canMonitorWake()) return@launch
                    wakeWord.arm()
                    updateState {
                        it.copy(
                            wakeListening = true,
                            wakeError = null,
                            openMicBargeInAvailable = capture.openMicBargeInAvailable,
                        )
                    }
                }
                onLog("离线唤醒已启用：${wakeWord.keyword}")
            } catch (error: Throwable) {
                error.rethrowCancellationOrFatal()
                onWakeFailure(error)
            }
        }
    }

    private fun canMonitorWake(): Boolean = foreground && !recording && !chatLocked

    private fun pauseWakeObservation() {
        updateState { it.copy(wakeListening = false) }
        wakeWord.pause()
    }

    private fun onWakeDetected(keyword: String) {
        if (!foreground || chatLocked) return
        onLog("离线唤醒命中：$keyword${if (isPlaybackSpeaking()) "（barge-in）" else ""}")
        openTurn(keyword, requirePhysicalCapture = true)
    }

    fun deliverWake(keyword: String) = onWakeDetected(keyword)

    fun deliverWakeError(error: Throwable) = onWakeFailure(error)

    private fun onOpenMicBargeInDetected() {
        if (startingTurn || !foreground || recording || chatLocked || !isPlaybackSpeaking()) return
        onLog("播报期 VAD 命中，仅建立候选 capture；等待 ASR/NLU 确认为新会话")
        startTurn(fromWake = true, includeBargeInPreRoll = true, interruptPlayback = false, entryType = "wake")
    }

    private fun onFollowUpSpeechDetected(window: MicrophoneRoute.FollowUp) {
        if (startingTurn || !foreground || recording || chatLocked) return
        // Audio callbacks are queued onto the coordinator scope. The dialogue may have
        // exited before this callback runs; a stale VAD signal must not reopen capture.
        if (route != window || pipeline.microphoneRoute != window) return
        onLog("延时聆听检测到人声，建立临时 capture")
        startTurn(fromWake = true, includeBargeInPreRoll = true, interruptPlayback = true, entryType = "followup")
    }

    private fun armFollowUpListening(window: MicrophoneRoute.FollowUp) {
        if (startingTurn || chatLocked || !foreground || recording) return
        pauseWakeObservation()
        if (!capture.startMonitoring()) {
            updateState { it.copy(permissionRequired = true) }
            pipeline.onFollowUpUnavailable(window)
            return
        }
        capture.setFollowUpListening(true)
    }

    private fun onWakeFailure(error: Throwable) {
        onWakeError(error)
        runCatching { wakeWord.disarm() }
        updateState {
            it.copy(
                wakeListening = false,
                openMicBargeInAvailable = capture.openMicBargeInAvailable,
                wakeError = error.message ?: error.javaClass.simpleName,
            )
        }
    }

    private fun rearmWakeWhenIdle() {
        if (!chatLocked && foreground && !recording && !state.wakeListening && route == MicrophoneRoute.Idle) {
            startWakeMonitoring()
        }
    }

    private fun startChatCapture() = synchronized(captureBatchLock) {
        if (!chatLocked || !foreground || recording) return
        pauseWakeObservation()
        synchronized(denoisedBlocks) { denoisedBlocks.clear() }
        if (!capture.startMonitoring()) {
            updateState { it.copy(permissionRequired = true) }
            return
        }
        val (started, epoch) = trackStrategy.beginChatInput(capture)
        if (!started) {
            capture.stopMonitoring()
            updateState { it.copy(recording = false, permissionRequired = false) }
            return
        }
        if (epoch != null) activeInputEpoch = epoch
        recording = true
        realtimeSessionActive = true
        val generation = ++chatGeneration
        onLog("chat capture started generation=$generation")
        // Gateway callbacks may run under the bridge lock. Reenter the capture lock asynchronously.
        pipeline.startRealtimeChat { event ->
            scope.launch {
                kotlinx.coroutines.yield()
                synchronized(captureBatchLock) {
                    if (!realtimeSessionActive || chatGeneration != generation) return@synchronized
                    when (event) {
                        ChatSignal.READY -> updateState { it.copy(chatReady = true) }
                        ChatSignal.SPEECH -> updateState { it.copy(chatActivity = it.chatActivity + 1) }
                        ChatSignal.FAILED -> {
                            endChatCapture(clearMode = true)
                            pipeline.onChatModeEnded()
                            rearmWakeWhenIdle()
                        }
                    }
                }
            }
        }
        updateState {
            it.copy(
                chatMode = true,
                recording = true,
                wakeListening = false,
                permissionRequired = false,
                vadUnavailable = !capture.vadAvailable,
            )
        }
    }

    private fun endChatCapture(clearMode: Boolean = false) {
        if (recording) {
            recording = false
            trackStrategy.endChatInput(capture)
        }
        activeInputEpoch = null
        if (realtimeSessionActive) {
            realtimeSessionActive = false
            pipeline.finishRealtimeChat()
        }
        if (clearMode) chatLocked = false
        synchronized(denoisedBlocks) { denoisedBlocks.clear() }
        updateState { it.copy(recording = false, chatMode = chatLocked, chatReady = false) }
    }

    private fun resetCloudStreamGate() = synchronized(cloudStreamLock) {
        cloudVadActive = false
        cloudPreRoll.clear()
    }

    private fun updateState(transform: (RecordingLifecycleSnapshot) -> RecordingLifecycleSnapshot) {
        val next = synchronized(this) {
            transform(state).also { state = it }
        }
        onState(next)
    }

    override fun close() {
        synchronized(captureBatchLock) {
            foreground = false
            captureGeneration++
            startingTurn = false
        }
        wakeSetupJob?.cancel()
        jobs.forEach(Job::cancel)
        synchronized(captureBatchLock) { if (realtimeSessionActive) endChatCapture() }
        runCatching { wakeWord.close() }
        capture.close()
    }

    private companion object {
        const val MIN_SEGMENT_BYTES = 9_600
        const val CLOUD_PRE_ROLL_BLOCKS = 10

        fun concatBlocks(blocks: List<ByteArray>): ByteArray {
            val result = ByteArray(blocks.sumOf(ByteArray::size))
            var offset = 0
            blocks.forEach {
                it.copyInto(result, offset)
                offset += it.size
            }
            return result
        }
    }
}
