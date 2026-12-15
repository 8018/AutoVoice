package com.autovoice.app

import com.autovoice.tts.TtsPlaybackOutput
import com.autovoice.voicebusiness.VoiceBusinessService
import com.autovoice.voicebusiness.dialog.DialogueSnapshot
import com.autovoice.voiceengine.api.ALL_INPUT_ZONES
import com.autovoice.voiceengine.api.CaptureState
import com.autovoice.voiceengine.api.EngineAppControl
import com.autovoice.voiceengine.api.InitializationListener
import com.autovoice.voiceengine.api.MONO_INPUT_ZONE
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
    val navigationGateway: com.autovoice.common.GatewayConnectionOwner,
    private val release: suspend () -> Unit,
) {
    private val closeMutex = Mutex()
    fun navigationRecorder(): ((com.autovoice.app.navigation.NavigationOperationSample) -> Unit)? {
        val record = telemetry.navigationOperationRecorder() ?: return null
        return { sample -> record(sample.id, sample.operation.name.lowercase(), sample.outcome.name.lowercase(), sample.durationMs) }
    }

    fun dismissNavigation(interactionId: String, turnId: String) = dm.dismissFollowUp(interactionId, turnId)
    val conversation get() = dm.conversation
    val snapshot get() = dm.conversation.snapshot
    val captureState: StateFlow<CaptureState> get() = app.captureState
    val playbackSpeaking = output.speaking

    fun registerInitializationListener(listener: InitializationListener): Registration =
        engine.registerInitializationListener(listener)

    fun registerRecognitionListener(listener: RecognitionListener): Registration =
        engine.registerRecognitionListener(listener)

    fun onForeground(audioPermissionGranted: Boolean) {
        app.onForeground()
        app.permissionChanged(audioPermissionGranted)
        engine.startRecording()
    }

    fun onAudioPermissionGranted(foreground: Boolean) {
        app.permissionChanged(true)
        if (foreground) engine.startRecording()
    }

    fun onPermissionDenied() = app.permissionChanged(false)

    fun onBackground() {
        app.cancelManualInput()
        dm.resetDialogue()
        engine.stopRecording()
    }

    fun startManualInput(doa: Int = MONO_INPUT_ZONE) = app.startManualInput(doa)
    fun finishManualInput() = app.finishManualInput()
    fun pauseGuideCapture() { engine.stopRecording() }
    fun startAssistantInput(doa: Int): Boolean {
        if (engine.startRecording() is com.autovoice.voiceengine.api.EngineCommandResult.Rejected) return false
        return app.startAssistantInput(doa)
    }
    fun cancelManualInput() = app.cancelManualInput()
    fun setRealtimeInput(enabled: Boolean, doa: Int = MONO_INPUT_ZONE): Boolean = app.setRealtimeInput(enabled, doa)
    fun setInputZone(doa: Int) = app.setInputZone(doa)
    fun selectSimulatedDoa(doa: Int) {
        app.cancelManualInput()
        engine.stopRecognition(ALL_INPUT_ZONES)
        dm.resetDialogue()
        app.setInputZone(doa)
    }
    fun setPlaybackSpeaking(speaking: Boolean) = app.setPlaybackSpeaking(speaking)
    fun setWeakNetwork(enabled: Boolean) = app.setWeakNetwork(enabled)

    fun submitText(text: String) = dm.submitText(text)
    fun dismissNews() = dm.dismissNews()
    fun stopPlayback() = dm.stopPlayback()
    fun exitCurrentDialogue() = dm.exitCurrentDialogue()
    fun resetDialogue() = dm.resetDialogue()
    fun dismissFollowUp(interactionId: String, turnId: String) = dm.dismissFollowUp(interactionId, turnId)
    fun onFollowUpExpired(id: String, expected: DialogueSnapshot? = null) = dm.onFollowUpExpired(id, expected)
    fun onInteractionExpired(id: String) = dm.onInteractionExpired(id)
    suspend fun close() = closeMutex.withLock { release() }
}
