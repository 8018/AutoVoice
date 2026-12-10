package com.autovoice.voicebusiness

import com.autovoice.voiceengine.api.*

/** Bind before initialization so the first wake opens its input zone before capture starts. */
fun VoiceBusinessService.bindTo(events: EngineEventSource): Registration {
    val recognition = events.registerRecognitionListener { envelope ->
        when (val event = envelope.value) {
            is RecognitionEvent.Audio -> onCapture(event.event)
            is RecognitionEvent.Wake -> onWake(event.event)
            is RecognitionEvent.Transcript -> onRecognized(event.event)
            is RecognitionEvent.Established -> onAsrTurnEstablished(event.recordId, event.source)
            is RecognitionEvent.Unrecognized -> onTurnUnrecognized(event.recordId)
        }
    }
    val semantic = try {
        events.registerSemanticListener { envelope ->
            when (val event = envelope.value) {
                is SemanticEvent.Winner -> onTurnResult(event.recordId, event.result)
                is SemanticEvent.Caption -> onReplyCaption(event.recordId, event.text)
                is SemanticEvent.Pending -> setCloudPending(event.recordId, event.pending)
                is SemanticEvent.TextFailure -> onTextFailure(event.recordId)
                SemanticEvent.RealtimeSpeechStarted -> onRealtimeSpeechStarted()
                is SemanticEvent.RealtimeReply -> onRealtimeReply(event.generation, event.responseId, event.reply)
            }
        }
    } catch (failure: Throwable) {
        recognition.unregister()
        throw failure
    }
    return Registration { recognition.unregister(); semantic.unregister() }
}
