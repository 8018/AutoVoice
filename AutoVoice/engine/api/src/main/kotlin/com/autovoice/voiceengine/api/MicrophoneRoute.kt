package com.autovoice.voiceengine.api

sealed interface MicrophoneRoute {
    data object Idle : MicrophoneRoute
    data object Turn : MicrophoneRoute
    data class FollowUp(val interactionId: String, val generation: Long) : MicrophoneRoute
}
