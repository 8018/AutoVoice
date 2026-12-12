package com.autovoice.app

import com.autovoice.voicebusiness.dialog.DialogueSnapshot
import com.autovoice.voicebusiness.dialog.microphoneRoute

import com.autovoice.engine.channels.MicrophoneEvents
import com.autovoice.voiceengine.api.MicrophoneRoute

/** Translates dialogue state and microphone outcomes into session policy. */
internal abstract class RecordingSession : MicrophoneEvents {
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
