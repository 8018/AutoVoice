package com.autovoice.app

import com.autovoice.voicebusiness.dialog.DialogueSnapshot
import com.autovoice.voiceengine.api.*
import kotlinx.coroutines.flow.MutableStateFlow

internal class FakeVoiceSessionFactory : VoiceSessionFactory {
    val created = mutableListOf<FakeVoiceSession>()
    override suspend fun create(request: SessionRequest, callbacks: SessionCallbacks) =
        FakeVoiceSession(callbacks).also { created += it }
}

internal class FakeVoiceSession(val callbacks: SessionCallbacks) : VoiceSession {
    override val navigationGateway = null
    override fun navigationRecorder() = null
    override fun dismissNews() = Unit
    override val snapshot = MutableStateFlow(DialogueSnapshot())
    override val captureState = MutableStateFlow(CaptureState())
    override val playbackSpeaking = MutableStateFlow(false)
    var initialization: InitializationListener? = null
    var recognition: RecognitionListener? = null
    var closes = 0
    var zone = 0
    var weak = false
    var submission = TextSubmission.ACCEPTED
    override fun registerInitializationListener(listener: InitializationListener): Registration {
        initialization = listener
        return Registration { initialization = null }
    }
    override fun registerRecognitionListener(listener: RecognitionListener): Registration {
        recognition = listener
        return Registration { recognition = null }
    }
    override fun onForeground(audioPermissionGranted: Boolean) = Unit
    override fun onBackground() = Unit
    override fun onAudioPermissionGranted(foreground: Boolean) = Unit
    override fun onPermissionDenied() = Unit
    override fun startManualInput(doa: Int) = Unit
    override fun finishManualInput() = Unit
    override fun cancelManualInput() = Unit
    override fun startAssistantInput(doa: Int) = true
    override fun pauseGuideCapture() = Unit
    override fun setRealtimeInput(enabled: Boolean, doa: Int) = true
    override fun setInputZone(doa: Int) { zone = doa }
    override fun selectSimulatedDoa(doa: Int) { zone = doa }
    override fun setWeakNetwork(enabled: Boolean) { weak = enabled }
    override fun setPlaybackSpeaking(speaking: Boolean) = Unit
    override fun submitText(text: String) = submission
    override fun exitCurrentDialogue() = Unit
    override fun resetDialogue() = Unit
    override fun onSessionExpired(sessionId: String) = Unit
    override suspend fun close() { closes++ }
}
