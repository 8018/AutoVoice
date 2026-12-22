package com.autovoice.voiceengine.api

import kotlinx.coroutines.flow.StateFlow

enum class ChatSignal { READY, SPEECH, FAILED }

/** Capture and input facts for the current engine generation. */
data class CaptureState(
    val recording: Boolean = false,
    val wakeListening: Boolean = false,
    val permissionRequired: Boolean = false,
    val vadUnavailable: Boolean = false,
    val openMicBargeInAvailable: Boolean = false,
    val wakeError: String? = null,
    val chatMode: Boolean = false,
    val frontendUnavailable: Boolean = false,
    val auxiliaryBridgeAvailable: Boolean = false,
    val localBridgeAvailable: Boolean = false,
    val openMicDeviceValidated: Boolean = false,
    val chatReady: Boolean = false,
    val chatActivity: Long = 0,
)

interface CaptureControl {
    val captureState: StateFlow<CaptureState>
    fun startManualInput(doa: Int = MONO_INPUT_ZONE)
    /** System invocation has no button-up event. End at the VAD boundary. */
    fun startAssistantInput(doa: Int): Boolean = false
    fun finishManualInput()
    fun cancelManualInput()
    fun setRoute(route: MicrophoneRoute)
    fun setRealtimeInput(enabled: Boolean, doa: Int = MONO_INPUT_ZONE): Boolean
    fun setInputZone(doa: Int) = Unit
    fun setPlaybackSpeaking(speaking: Boolean)
    fun permissionChanged(granted: Boolean)
}
