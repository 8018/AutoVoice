package com.autovoice.engine.channels

import com.autovoice.voiceengine.api.MicrophoneRoute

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
