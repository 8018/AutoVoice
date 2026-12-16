package com.autovoice.app

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.SpeechRecognizer

internal fun selectRecognizer(ownPackage: String, systemServices: List<ServiceInfo>): ComponentName? =
    systemServices.firstOrNull { it.exported && it.packageName != ownPackage }
        ?.let { ComponentName(it.packageName, it.name) }

/** Dictation belongs exclusively to the requesting client. No command pipeline is involved. */
internal class DictationDelegate(
    private val context: Context,
    private val resolve: () -> ComponentName?,
) {
    private var active: SpeechRecognizer? = null

    fun start(intent: Intent, listener: RecognitionListener) {
        val system = resolve()
        if (system == null) {
            listener.onError(SpeechRecognizer.ERROR_CLIENT)
            return
        }
        val recognizer = SpeechRecognizer.createSpeechRecognizer(context, system)
        active = recognizer
        recognizer.setRecognitionListener(object : RecognitionListener by listener {
            override fun onError(error: Int) {
                if (active !== recognizer) return
                dispose()
                listener.onError(error)
            }

            override fun onResults(results: Bundle?) {
                if (active !== recognizer) return
                dispose()
                listener.onResults(results)
            }
        })
        recognizer.startListening(intent)
    }

    fun stop() { active?.stopListening() }

    fun dispose() {
        val old = active
        active = null
        old?.destroy()
    }
}
