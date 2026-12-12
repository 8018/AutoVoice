package com.autovoice.voicebusiness.dialog

import com.autovoice.voiceengine.api.MicrophoneRoute

fun DialogueSnapshot.microphoneRoute(): MicrophoneRoute = when {
    state == DialogueState.DORMANT -> MicrophoneRoute.Idle
    state == DialogueState.LISTENING && turnId == null && interactionId != null ->
        MicrophoneRoute.FollowUp(interactionId, listenWindowGeneration)
    else -> MicrophoneRoute.Turn
}
