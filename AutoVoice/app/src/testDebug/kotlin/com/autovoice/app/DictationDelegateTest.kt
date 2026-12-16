package com.autovoice.app

import android.content.ComponentName
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Bundle
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.SpeechRecognizer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowSpeechRecognizer

@RunWith(RobolectricTestRunner::class)
class DictationDelegateTest {
    private val app = RuntimeEnvironment.getApplication()
    private val events = mutableListOf<String>()
    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) = Unit
        override fun onBeginningOfSpeech() = Unit
        override fun onRmsChanged(rmsdB: Float) = Unit
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() = Unit
        override fun onEvent(eventType: Int, params: Bundle?) = Unit
        override fun onError(error: Int) { events += "error:$error" }
        override fun onResults(results: Bundle) { events += results.getString("text")!! }
        override fun onPartialResults(results: Bundle) { events += results.getString("text")!! }
    }

    @Test fun skipsSelfAndPrivateServices() {
        fun service(pkg: String, visible: Boolean) = ServiceInfo().apply {
            packageName = pkg
            name = "Recognizer"
            exported = visible
        }
        val excluded = listOf(service(app.packageName, true), service("private", false))
        assertNull(selectRecognizer(app.packageName, excluded))
        assertEquals(ComponentName("system", "Recognizer"),
            selectRecognizer(app.packageName, excluded + service("system", true)))
    }

    @Test fun missingServiceReportsClientErrorWithoutStartingRecognition() {
        DictationDelegate(app) { null }.start(Intent(), listener)
        assertEquals(listOf("error:${SpeechRecognizer.ERROR_CLIENT}"), events)
        assertNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
    }

    private val delegate = DictationDelegate(app) { ComponentName("system", "Recognizer") }

    private fun start(): ShadowSpeechRecognizer {
        delegate.start(Intent("dictate"), listener)
        shadowOf(Looper.getMainLooper()).idle()
        return shadowOf(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
    }

    @Test fun forwardsPartialAndFinalTextAndReleasesOnCompletion() {
        val speech = start()
        assertEquals("dictate", speech.lastRecognizerIntent.action)
        speech.triggerOnPartialResults(Bundle().apply { putString("text", "打开") })
        speech.triggerOnResults(Bundle().apply { putString("text", "打开车窗") })
        assertEquals(listOf("打开", "打开车窗"), events)
        assertTrue(speech.isDestroyed)
    }

    @Test fun cancelledRequestCannotTerminateItsReplacement() {
        val old = start()
        delegate.dispose()
        assertTrue(old.isDestroyed)
        val next = start()
        old.triggerOnError(SpeechRecognizer.ERROR_CLIENT)
        assertFalse(next.isDestroyed)
        next.triggerOnError(SpeechRecognizer.ERROR_NETWORK)
        assertTrue(next.isDestroyed)
        assertEquals(listOf("error:${SpeechRecognizer.ERROR_NETWORK}"), events)
    }
}
