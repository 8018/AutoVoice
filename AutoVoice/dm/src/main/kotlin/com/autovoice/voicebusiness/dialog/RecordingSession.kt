package com.autovoice.voicebusiness.dialog

import com.autovoice.voiceengine.api.MicrophoneEvents
import com.autovoice.voiceengine.api.MicrophoneRoute

/** Translates dialogue state and microphone outcomes into session policy. */
abstract class RecordingSession : MicrophoneEvents {
    abstract val dialogueSnapshot: DialogueSnapshot
    abstract fun onInteractionExpired(interactionId: String)
    abstract fun resetDialogue()

    final override val microphoneRoute get() = dialogueSnapshot.microphoneRoute()
    final override fun onCaptureStartFailed() = resetDialogue()
    final override fun onBackgrounded() = resetDialogue()
    final override fun onChatModeEnded() = resetDialogue()
    final override fun onFollowUpUnavailable(route: MicrophoneRoute.FollowUp) {
        if (microphoneRoute == route) onInteractionExpired(route.interactionId)
    }
}

fun DialogueSnapshot.microphoneRoute(): MicrophoneRoute = when {
    state == DialogueState.DORMANT -> MicrophoneRoute.Idle
    state == DialogueState.LISTENING && turnId == null && interactionId != null ->
        MicrophoneRoute.FollowUp(interactionId, listenWindowGeneration)
    else -> MicrophoneRoute.Turn
}
