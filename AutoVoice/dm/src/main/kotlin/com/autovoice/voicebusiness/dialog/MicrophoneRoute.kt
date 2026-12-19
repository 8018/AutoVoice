package com.autovoice.voicebusiness.dialog

import com.autovoice.voiceengine.api.MicrophoneRoute

fun DialogueSnapshot.microphoneRoute(): MicrophoneRoute = when {
    state == DialogueState.DORMANT -> MicrophoneRoute.Idle
    state == DialogueState.LISTENING && recordId == null && sessionId != null ->
        MicrophoneRoute.FollowUp(sessionId, followUpOriginRecordId)
    else -> MicrophoneRoute.Turn
}
