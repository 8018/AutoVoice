package com.autovoice.app

import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.SpeechRecognizer

/**
 * Android voice-interaction metadata also requires a dictation component. Keep dictation
 * separate from command execution and never route another client's text into vehicle actions.
 */
class AssistantRecognizer : RecognitionService() {
    private var delegate: SpeechRecognizer? = null

    override fun onStartListening(intent: Intent, listener: Callback) {
        val system = packageManager.queryIntentServices(Intent(SERVICE_INTERFACE), PackageManager.MATCH_SYSTEM_ONLY)
            .map { it.serviceInfo }.firstOrNull { it.exported && it.packageName != packageName }
        if (system == null) {
            listener.error(SpeechRecognizer.ERROR_CLIENT)
            return
        }
        val recognizer = SpeechRecognizer.createSpeechRecognizer(this, ComponentName(system.packageName, system.name))
        delegate = recognizer
        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) = listener.readyForSpeech(params)
            override fun onBeginningOfSpeech() = listener.beginningOfSpeech()
            override fun onRmsChanged(rmsdB: Float) = listener.rmsChanged(rmsdB)
            override fun onBufferReceived(buffer: ByteArray?) = listener.bufferReceived(buffer)
            override fun onEndOfSpeech() = listener.endOfSpeech()
            override fun onPartialResults(results: Bundle?) = listener.partialResults(results)
            override fun onEvent(eventType: Int, params: Bundle?) = Unit
            override fun onError(error: Int) {
                if (delegate !== recognizer) return
                dispose()
                listener.error(error)
            }
            override fun onResults(results: Bundle?) {
                if (delegate !== recognizer) return
                dispose()
                listener.results(results)
            }
        })
        recognizer.startListening(intent)
    }

    private fun dispose() {
        val old = delegate
        delegate = null
        old?.destroy()
    }

    override fun onStopListening(listener: Callback) { delegate?.stopListening() }
    override fun onCancel(listener: Callback) = dispose()
    override fun onDestroy() {
        dispose()
        super.onDestroy()
    }
}
