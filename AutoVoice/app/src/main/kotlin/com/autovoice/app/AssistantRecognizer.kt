package com.autovoice.app

import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognitionService

/**
 * Android voice-interaction metadata also requires a dictation component. Keep dictation
 * separate from command execution and never route another client's text into vehicle actions.
 */
class AssistantRecognizer : RecognitionService() {
    private val delegate = DictationDelegate(this) {
        val services = packageManager.queryIntentServices(Intent(SERVICE_INTERFACE), PackageManager.MATCH_SYSTEM_ONLY)
        selectRecognizer(packageName, services.mapNotNull { it.serviceInfo })
    }

    override fun onStartListening(intent: Intent, listener: Callback) {
        delegate.start(intent, object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) = listener.readyForSpeech(params)
            override fun onBeginningOfSpeech() = listener.beginningOfSpeech()
            override fun onRmsChanged(rmsdB: Float) = listener.rmsChanged(rmsdB)
            override fun onBufferReceived(buffer: ByteArray?) = listener.bufferReceived(buffer)
            override fun onEndOfSpeech() = listener.endOfSpeech()
            override fun onPartialResults(results: Bundle?) = listener.partialResults(results)
            override fun onEvent(eventType: Int, params: Bundle?) = Unit
            override fun onError(error: Int) = listener.error(error)
            override fun onResults(results: Bundle?) = listener.results(results)
        })
    }

    override fun onStopListening(listener: Callback) = delegate.stop()
    override fun onCancel(listener: Callback) = delegate.dispose()
    override fun onDestroy() {
        delegate.dispose()
        super.onDestroy()
    }
}
