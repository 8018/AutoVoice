package com.autovoice.common.api

import com.autovoice.voicecore.DecisionEntry
import com.autovoice.voicecore.Reply

fun interface SpeechSubscription {
    fun unregister()
}

interface SpeechAsrListener {
    fun onTurnEstablished(turnId: String)

    /** Realtime chat transcripts use an empty turn identifier. */
    fun onTranscript(text: String, isFinal: Boolean, turnId: String)
}

interface SpeechNluListener {
    fun onDecision(entry: DecisionEntry)
    fun onPending(turnId: String)

    /** Realtime chat reply text uses an empty turn identifier. */
    fun onReplyText(text: String, isFinal: Boolean, turnId: String)
}

interface SpeechCommunication {
    fun subscribeAsr(listener: SpeechAsrListener): SpeechSubscription
    fun subscribeNlu(listener: SpeechNluListener): SpeechSubscription

    suspend fun requestText(turnId: String, text: String): Reply

    /** Sends the shared ASR/NLU audio request and awaits its semantic reply. */
    suspend fun requestAudio(segment: ByteArray, turnId: String): Reply
}
