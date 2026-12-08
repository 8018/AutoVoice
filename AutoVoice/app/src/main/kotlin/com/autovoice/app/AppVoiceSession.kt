package com.autovoice.app

import com.autovoice.tts.TtsPlaybackOutput
import com.autovoice.voicebusiness.VoiceBusinessService
import com.autovoice.voicebusiness.dialog.DialogueSnapshot
import com.autovoice.voiceengine.api.EngineAppControl
import com.autovoice.voiceengine.api.VoiceEngine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Application-owned dialogue and playback alongside the public speech engine. */
internal class AppVoiceSession(
    val engine: VoiceEngine,
    val capture: EngineAppControl,
    private val dm: VoiceBusinessService,
    output: TtsPlaybackOutput,
    private val release: suspend () -> Unit,
) {
    private val closeMutex = Mutex()
    val conversation get() = dm.conversation
    val snapshot get() = dm.conversation.snapshot
    val playbackSpeaking = output.speaking
    fun submitText(text: String) = dm.submitText(text)
    fun stopPlayback() = dm.stopPlayback()
    fun exitCurrentDialogue() = dm.exitCurrentDialogue()
    fun resetDialogue() = dm.resetDialogue()
    fun dismissFollowUp(interactionId: String, turnId: String) = dm.dismissFollowUp(interactionId, turnId)
    fun onFollowUpExpired(id: String, expected: DialogueSnapshot? = null) = dm.onFollowUpExpired(id, expected)
    fun onInteractionExpired(id: String) = dm.onInteractionExpired(id)
    suspend fun close() = closeMutex.withLock { release() }
}
