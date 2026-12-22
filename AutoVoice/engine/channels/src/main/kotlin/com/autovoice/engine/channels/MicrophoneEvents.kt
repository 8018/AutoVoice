package com.autovoice.engine.channels

import com.autovoice.voiceengine.api.ChatSignal

import com.autovoice.voiceengine.api.MicrophoneRoute

interface MicrophoneEvents {
    val microphoneRoute: MicrophoneRoute
    fun onWake(keyword: String = "")
    fun onListeningStart(interruptPlayback: Boolean)
    /**
     * Telemetry 2.0 entry type (wake / button / followup / text / realtime / unknown) for the
     * capture that is about to start. Older implementers keep using the one-arg callback.
     */
    fun onListeningStart(interruptPlayback: Boolean, entryType: String) = onListeningStart(interruptPlayback)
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
    fun startRealtimeChat(signal: (ChatSignal) -> Unit) = startRealtimeChat()
    fun finishRealtimeChat()
    fun onFollowUpUnavailable(route: MicrophoneRoute.FollowUp)
    fun onCaptureStartFailed()
    fun onBackgrounded()
    fun onChatModeEnded()
}
