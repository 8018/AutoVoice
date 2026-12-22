package com.autovoice.app

import com.autovoice.tts.TtsPlaybackOutput
import com.autovoice.voicebusiness.VoiceBusinessService
import com.autovoice.voicebusiness.dialog.DialogueSnapshot
import com.autovoice.voiceengine.api.ALL_INPUT_ZONES
import com.autovoice.voiceengine.api.CaptureState
import com.autovoice.voiceengine.api.EngineAppControl
import com.autovoice.voiceengine.api.InitializationListener
import com.autovoice.voiceengine.api.RecognitionListener
import com.autovoice.voiceengine.api.Registration
import com.autovoice.voiceengine.api.VoiceEngine
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Application-owned session facade unifying engine lifecycle, capture controls, dialogue and playback.
 * Keeps the underlying [VoiceEngine] and [EngineAppControl] handles encapsulated so UI callers
 * never split calls across two overlapping handles to the same engine generation.
 */
internal class AppVoiceSession(
    private val engine: VoiceEngine,
    private val app: EngineAppControl,
    private val dm: VoiceBusinessService,
    output: TtsPlaybackOutput,
    private val telemetry: com.autovoice.common.telemetry.TelemetryClient,
    override val navigationGateway: com.autovoice.common.GatewayConnectionOwner,
    private val release: suspend () -> Unit,
) : VoiceSession {
    private val closeMutex = Mutex()
    override fun navigationRecorder(): ((com.autovoice.app.navigation.NavigationOperationSample) -> Unit)? {
        // Snapshot the turn that triggered the operation when the operation starts (this method is
        // called from NavigationOperationTracker.begin), so late map callbacks still link to it.
        val record = telemetry.navigationOperationRecorder {
            val snapshot = dm.conversation.snapshot.value
            snapshot.recordId ?: dm.conversation.captureRecordId.takeIf { it.isNotBlank() }
        } ?: return null
        return { sample -> record(sample.id, sample.operation.name.lowercase(), sample.outcome.name.lowercase(), sample.durationMs) }
    }

    fun dismissNavigation(sessionId: String, originRecordId: String) = dm.dismissFollowUp(sessionId, originRecordId)
    val conversation get() = dm.conversation
    override val snapshot get() = dm.conversation.snapshot
    override val captureState: StateFlow<CaptureState> get() = app.captureState
    override val playbackSpeaking = output.speaking

    override fun registerInitializationListener(listener: InitializationListener): Registration =
        engine.registerInitializationListener(listener)

    override fun registerRecognitionListener(listener: RecognitionListener): Registration =
        engine.registerRecognitionListener(listener)

    override fun onForeground(audioPermissionGranted: Boolean) {
        app.onForeground()
        app.permissionChanged(audioPermissionGranted)
        engine.startRecording()
    }

    override fun onAudioPermissionGranted(foreground: Boolean) {
        app.permissionChanged(true)
        if (foreground) engine.startRecording()
    }

    override fun onPermissionDenied() = app.permissionChanged(false)

    override fun onBackground() {
        app.cancelManualInput()
        dm.resetDialogue()
        engine.stopRecording()
    }

    override fun startManualInput(doa: Int) = app.startManualInput(doa)
    override fun finishManualInput() = app.finishManualInput()
    override fun pauseGuideCapture() { engine.stopRecording() }
    override fun startAssistantInput(doa: Int): Boolean {
        if (engine.startRecording() is com.autovoice.voiceengine.api.EngineCommandResult.Rejected) return false
        return app.startAssistantInput(doa)
    }
    override fun cancelManualInput() = app.cancelManualInput()
    override fun setRealtimeInput(enabled: Boolean, doa: Int): Boolean {
        // The entry command completed its ordinary dialogue and retired that input permit.
        if (enabled && engine.startRecognition(doa) is com.autovoice.voiceengine.api.EngineCommandResult.Rejected) {
            return false
        }
        val applied = app.setRealtimeInput(enabled, doa)
        if (!enabled || !applied) engine.stopRecognition(doa)
        return applied
    }
    override fun setInputZone(doa: Int) = app.setInputZone(doa)
    override fun selectSimulatedDoa(doa: Int) {
        app.cancelManualInput()
        engine.stopRecognition(ALL_INPUT_ZONES)
        dm.resetDialogue()
        app.setInputZone(doa)
    }
    override fun setPlaybackSpeaking(speaking: Boolean) = app.setPlaybackSpeaking(speaking)
    override fun setWeakNetwork(enabled: Boolean) = app.setWeakNetwork(enabled)

    override fun submitText(text: String) = dm.submitText(text)
    override fun dismissNews() = dm.dismissDocument()

    fun stopPlayback() = dm.stopPlayback()
    override fun exitCurrentDialogue() = dm.exitCurrentDialogue()
    override fun resetDialogue() = dm.resetDialogue()
    fun dismissFollowUp(sessionId: String, originRecordId: String) = dm.dismissFollowUp(sessionId, originRecordId)
    fun onFollowUpExpired(sessionId: String, expected: DialogueSnapshot? = null) = dm.onFollowUpExpired(sessionId, expected)
    override fun onSessionExpired(sessionId: String) = dm.onSessionExpired(sessionId)
    override suspend fun close() = closeMutex.withLock { release() }
}
