package com.autovoice.voiceengine.api

sealed interface MicrophoneRoute {
    data object Idle : MicrophoneRoute
    data object Turn : MicrophoneRoute
    data class FollowUp(val sessionId: String, val originRecordId: String? = null) : MicrophoneRoute
}
