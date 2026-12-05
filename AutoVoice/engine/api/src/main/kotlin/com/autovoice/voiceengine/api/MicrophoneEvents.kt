package com.autovoice.voiceengine.api

sealed interface MicrophoneRoute {
    data object Idle : MicrophoneRoute
    data object Turn : MicrophoneRoute
    data class FollowUp(val interactionId: String, val generation: Long) : MicrophoneRoute
}

interface MicrophoneEvents {
    val microphoneRoute: MicrophoneRoute
    fun onWake(keyword: String = "")
    fun onListeningStart(interruptPlayback: Boolean)
    fun onListeningStop()
    fun onVadStart()
    fun onVadEnd()
    fun appendStreamingCloudAudio(block: ByteArray)
    fun finishStreamingCloudAudio()
    fun cancelStreamingCloudAudio()
    fun onCloudSegment(segment: ByteArray)
    fun onTurnSegment(segment: ByteArray)
    fun appendRealtimeChatAudio(block: ByteArray)
    fun startRealtimeChat()
    fun finishRealtimeChat()
    fun onFollowUpUnavailable(route: MicrophoneRoute.FollowUp)
    fun onCaptureStartFailed()
    fun onBackgrounded()
    fun onChatModeEnded()
}
