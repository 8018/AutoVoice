package com.autovoice.app

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.autovoice.common.GatewayConnectionOwner
import com.autovoice.common.telemetry.TelemetryClient
import com.autovoice.common.telemetry.engineTelemetry
import com.autovoice.voicecore.health.ChannelComponentReporting
import com.autovoice.voicecore.health.ComponentStatusRegistry
import com.autovoice.voicecore.health.Lifecycle
import com.autovoice.voiceengine.android.EnginePlatformPorts
import com.autovoice.voiceengine.android.VoiceEngineFactory
import com.autovoice.voiceengine.android.loadEngineConfiguration
import com.autovoice.voiceengine.api.*
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class OfflineSemanticDeviceTest {
    @Test fun recordedCommandProducesOneOfflineWindowIntent() = runBlocking {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val channel = BuildConfig.FLAVOR
        val registry = ComponentStatusRegistry()
        val reporting = ChannelComponentReporting(registry, channel, registry.beginGeneration(channel))
        reporting.registerDefaults()
        val cfg = requireNotNull(reporting.readConfig {
            loadEngineConfiguration(target, "demo-offline.json", BuildConfig.ONLINE_CONFIG_ASSET, "")
        }).copy(testAudio = PCM_ASSET)
        assertFalse("Acceptance requires a disabled cloud route", cfg.cloud.enabled)
        assertEquals(if (channel == "open") "firered.ctc.int8" else "iflytek.offline", cfg.local.asr)
        // Production TestAudioSource reads target APK assets and falls back to the mic on a missing file.
        val hasFixture = target.assets.list("acceptance")?.contains("open-window.pcm") == true
        val fixtureHint = "Install target Debug APK built with -PengineDeviceTestFixtures=true"
        if (InstrumentationRegistry.getArguments().getString("requireOfflineSemanticFixture") == "true") {
            assertTrue(fixtureHint, hasFixture)
        } else {
            assumeTrue(fixtureHint, hasFixture)
        }
        val pcm = target.assets.open(PCM_ASSET).use { it.readBytes() }
        assertEquals(PCM_SHA256, MessageDigest.getInstance("SHA-256").digest(pcm).joinToString("") { "%02x".format(it) })
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val owner = GatewayConnectionOwner(cfg.cloud, scope)
        val telemetry = TelemetryClient(source = "device-test", okHttp = OkHttpClient(), baseUrl = "",
            deviceId = null, scope = scope, enabled = false)
        val voice = VoiceEngineFactory.create(target, EnginePlatformPorts(owner.recognitionLeases(telemetry::onSessionId), telemetry.engineTelemetry(), reporting))
        val engine = voice.engine
        val state = MutableStateFlow<EngineInitSnapshot?>(null)
        val recognition = CopyOnWriteArrayList<EngineEvent<RecognitionEvent>>()
        val semantics = CopyOnWriteArrayList<EngineEvent<SemanticEvent>>()
        val terminal = CompletableDeferred<Unit>()
        fun diagnostic(): String {
            val snapshot = state.value
            val components = registry.snapshot.value.components.values.sortedBy { it.componentId }
            return "channel=$channel lifecycle=${snapshot?.lifecycle} generation=${snapshot?.generation} " +
                "capture=${snapshot?.availability?.captureReady} local=${snapshot?.availability?.localReady} " +
                "cloud=${snapshot?.availability?.cloudReady} issue=${snapshot?.availability?.issue} " +
                components.joinToString { s -> "${s.componentId}=${s.lifecycle}/${s.health}/${s.stage}" +
                    "/${s.error?.code}/vendor=${s.error?.vendorCode}/root=${s.rootCauseId}" } +
                " input=${recognition.map { it.value }} output=${semantics.map { it.value }}"
        }
        engine.registerInitializationListener { state.value = it }
        engine.registerRecognitionListener {
            recognition += it
            if (it.value is RecognitionEvent.Unrecognized) terminal.complete(Unit)
        }
        engine.registerSemanticListener {
            semantics += it
            if (it.value is SemanticEvent.Winner) terminal.complete(Unit)
        }
        try {
            engine.initialize(cfg)
            val ready = withTimeoutOrNull(120_000) {
                state.filterNotNull().first { s ->
                    val components = s.availability.components
                    val local = components["local.asr"]
                    s.ready || s.lifecycle == EngineLifecycle.FAILED || local?.lifecycle == Lifecycle.FAILED ||
                        (local?.lifecycle == Lifecycle.BLOCKED && components[local.rootCauseId]?.lifecycle == Lifecycle.FAILED)
                }
            }
            assertTrue("Offline engine unavailable. ${diagnostic()}", ready?.ready == true)
            val generation = requireNotNull(ready).generation
            assertEquals(EngineCommandResult.Accepted, engine.startRecognition(MONO_INPUT_ZONE))
            assertEquals(EngineCommandResult.Accepted, engine.startRecording())
            voice.app.startManualInput(MONO_INPUT_ZONE)
            val opened = withTimeoutOrNull(5_000) { voice.app.captureState.first { it.recording } }
            assertNotNull("Manual capture did not start. ${diagnostic()}", opened)
            // Source contains 250 ms of silence, one 1.119 s utterance and 2 s of silence.
            // Release inside the trailing silence, before TestAudioSource loops.
            delay(2_100)
            voice.app.finishManualInput()
            assertEquals(EngineCommandResult.Accepted, engine.stopRecognition(MONO_INPUT_ZONE))
            assertEquals(EngineCommandResult.Accepted, engine.stopRecording())
            val outcome = withTimeoutOrNull(65_000) { terminal.await() }
            assertNotNull("No offline outcome. ${diagnostic()}", outcome)
            // Keep the listeners attached after the first terminal event to detect repeated output.
            delay(500)
            val details = diagnostic()
            val captures = recognition.mapNotNull { (it.value as? RecognitionEvent.Audio)?.event }
            val started = captures.filterIsInstance<CaptureEvent.Started>()
            val finalized = captures.filterIsInstance<CaptureEvent.Finalized>()
            assertEquals(details, 1, started.size)
            assertEquals(details, 1, finalized.size)
            val capture = started.single().capture
            assertEquals(details, capture, finalized.single().capture)
            assertEquals(details, MONO_INPUT_ZONE, capture.doa)
            assertTrue(details, capture.recordId.isNotBlank())
            val winners = semantics.filter { it.value is SemanticEvent.Winner }
            assertEquals(details, 1, winners.size)
            val envelope = winners.single()
            val winner = envelope.value as SemanticEvent.Winner
            assertEquals(details, generation, envelope.generation)
            assertEquals(details, capture.recordId, winner.recordId)
            assertEquals(details, capture.doa, winner.doa)
            assertTrue(details, winner.result is EngineResult.Local)
            val local = (winner.result as EngineResult.Local).nlu
            assertEquals(details, "window", local.intent.domain)
            assertEquals(details, "power_on", local.intent.intent)
            val transcripts = recognition.filter { it.value is RecognitionEvent.Transcript }
            if (channel == "open") {
                val finals = transcripts.filter { (it.value as RecognitionEvent.Transcript).event.isFinal }
                assertEquals(details, 1, finals.size)
                val final = finals.single()
                val asr = (final.value as RecognitionEvent.Transcript).event
                assertEquals(details, generation, final.generation)
                assertEquals(details, capture.recordId, asr.recordId)
                assertEquals(details, capture.doa, asr.doa)
                assertEquals(details, RecognitionSource.LOCAL, asr.source)
                assertEquals(details, COMMAND, asr.text)
                assertTrue(details, final.sequence < envelope.sequence)
            } else {
                // The offline 2C SDK returns recognized text inside the command result.
                assertEquals(details, COMMAND, local.recognizedText)
                assertTrue(details, transcripts.isEmpty())
            }
            Log.i("VoiceEngineAcceptance", "PASS $channel offline recordId=${capture.recordId} text=$COMMAND intent=window/power_on")
        } finally {
            try { engine.release() } finally { owner.close(); telemetry.close(); scope.cancel() }
        }
        assertEquals(EngineLifecycle.RELEASED, state.value?.lifecycle)
    }

    private companion object {
        const val COMMAND = "打开车窗"
        // Raw mono PCM16/16k from adapter-firered/src/androidTest/assets/open-window.wav;
        // its command-provenance.json identifies the synthetic source. Padding is digitally silent.
        const val PCM_ASSET = "acceptance/open-window.pcm"
        const val PCM_SHA256 = "8531f66019954c796b592a27c7e73b3cf42b8a1b308414f31b08f04cabb60e4b"
    }
}
