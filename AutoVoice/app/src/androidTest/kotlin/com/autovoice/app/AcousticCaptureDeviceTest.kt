package com.autovoice.app

import com.autovoice.app.presentation.DemoMode
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.autovoice.voicecore.audio.RenderReferenceSink
import com.autovoice.common.GatewayConnectionOwner
import com.autovoice.tts.PlaybackIdentity
import com.autovoice.tts.android.PlaybackDriverPorts
import com.autovoice.tts.android.createPlaybackDriver
import com.autovoice.voicecore.AudioReply
import com.autovoice.voicecore.health.Health
import com.autovoice.voicecore.health.Lifecycle as ComponentLifecycle
import com.autovoice.common.telemetry.TelemetryClient
import com.autovoice.common.telemetry.engineTelemetry
import com.autovoice.voicecore.health.ChannelComponentReporting
import com.autovoice.voicecore.health.ComponentStatusRegistry
import com.autovoice.voiceengine.android.EnginePlatformPorts
import com.autovoice.voiceengine.android.VoiceEngineFactory
import com.autovoice.voiceengine.android.loadEngineConfiguration
import com.autovoice.voiceengine.api.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Uses the real microphone and loudspeaker on the offline route. Stage two operator-supplied WAVs
 * at target filesDir/acoustic/{wake,command}.wav ("小麦小麦" and "打开车窗"). Set audible media volume,
 * grant the app permissions, and provision the channel's real models and IVW license before running.
 * External speakers can instead respond to PLAY prompts in logcat with -e acousticSource external.
 */
@RunWith(AndroidJUnit4::class)
class AcousticCaptureDeviceTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val audio get() = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val external get() = InstrumentationRegistry.getArguments().getString("acousticSource") == "external"
    private val tag = "VoiceAcousticTest"

    @Test fun acousticWakeAndFollowUp() = runBlocking {
        val wake = fixture("wake")
        val command = fixture("command")
        withProbe { p ->
            wakeFromSpeaker(p, wake)
            play(command)
            val first = p.awaitWindowCommand(0)
            followUp(p, command, first)
        }
    }

    @Test fun acousticWakeWithoutRecognitionRoute() = runBlocking {
        val wake = fixture("wake")
        withProbe(requireRecognition = false) { p ->
            wakeFromSpeaker(p, wake)
            assertEquals("Wake opened recognition without a permit", EngineCommandResult.AlreadyInState, p.engine.stopRecognition(ALL_INPUT_ZONES))
        }
    }

    private suspend fun wakeFromSpeaker(p: Probe, wake: File) {
        await("IVW armed for ${BuildConfig.FLAVOR}") {
            val wake = p.reporting.registry.snapshot.value.components["wake"]
            check(wake?.error == null) { "IVW unavailable for ${BuildConfig.FLAVOR}: ${wake?.error?.code}, vendorCode=${wake?.error?.vendorCode}" }
            p.capture.captureState.value.wakeListening
        }
        play(wake)
        await("recognized acoustic wake 小麦小麦; ${p.status()}") {
            p.events.filterIsInstance<RecognitionEvent.Wake>().any { it.event.keyword == "小麦小麦" }
        }
        await("wake input recording") { p.capture.captureState.value.recording }
    }

    /** The input listener applies the same interruptPlayback policy as the dialogue manager. */
    @Test fun acousticWakeInterruptsIdentifiedPlayback() = runBlocking {
        val wake = fixture("wake")
        withProbe(requireRecognition = false) { p ->
            await("IVW armed before starting playback") { p.capture.captureState.value.wakeListening }
            val identity = PlaybackIdentity("acoustic-interruption")
            val started = CompletableDeferred<Unit>()
            val terminal = CompletableDeferred<String>()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val events: (String, String, Map<String, Any?>) -> Unit = { stage, _, payload ->
                if (payload["playbackId"] == identity.playbackId && payload["turnId"] == identity.turnId) {
                    if (stage == "start") {
                        p.capture.setPlaybackSpeaking(true)
                        started.complete(Unit)
                    } else if (stage in setOf("completed", "failed", "interrupted")) {
                        p.capture.setPlaybackSpeaking(false)
                        terminal.complete(stage)
                    }
                }
            }
            val driver = createPlaybackDriver(
                PlaybackDriverPorts(context, scope, p.render.get(), events,
                    p.reporting.reporter("playback"), p.reporting.reporter("render_reference")))
            val interrupt = p.engine.registerRecognitionListener { envelope ->
                val capture = (envelope.value as? RecognitionEvent.Audio)?.event as? CaptureEvent.Started
                if (capture?.interruptPlayback == true && started.isCompleted && !terminal.isCompleted) driver.stop()
            }
            try {
                driver.play(quietPlayback(), identity)
                withTimeout(5_000) { started.await() }
                assertFalse("Playback ended before the acoustic wake stimulus", terminal.isCompleted)
                wakeFromSpeaker(p, wake)
                assertEquals("interrupted", withTimeout(5_000) { terminal.await() })
                assertTrue("Physical microphone closed during playback interruption", micActive())
            } finally {
                interrupt.unregister()
                try { driver.close() } finally { scope.cancel() }
            }
        }
    }

    private fun quietPlayback(): AudioReply {
        val sampleRate = 16_000
        val frames = sampleRate * 15
        val wave = ByteBuffer.allocate(44 + frames * 2).order(ByteOrder.LITTLE_ENDIAN)
        wave.put("RIFF".toByteArray()).putInt(36 + frames * 2).put("WAVEfmt ".toByteArray()).putInt(16)
            .putShort(1).putShort(1).putInt(sampleRate).putInt(sampleRate * 2).putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(frames * 2)
        repeat(frames) { wave.putShort(if (it % 80 < 40) 16 else -16) }
        return AudioReply("audio/wav", wave.array())
    }

    @Test fun acousticFollowUpFromManualInput() = runBlocking {
        val command = fixture("command")
        withProbe { p ->
            p.capture.startManualInput()
            await("manual input recording") { p.capture.captureState.value.recording }
            play(command)
            p.capture.finishManualInput()
            val first = p.awaitWindowCommand(0)
            followUp(p, command, first)
        }
    }

    /** Verifies physical AEC attachment/reference processing. Echo attenuation requires a calibrated acoustic measurement. */
    @Test fun activeMicUsesPlatformEchoCancellation() = runBlocking {
        withProbe(requireRecognition = false) { p ->
            if (BuildConfig.FLAVOR == "iflytek") {
                val aec = p.reporting.registry.snapshot.value.components["aec"]
                assertEquals("System echo canceller did not enable on this microphone: $aec",
                    ComponentLifecycle.READY, aec?.lifecycle)
            } else {
                await("native capture processed before the first playback reference") {
                    val aec = p.reporting.registry.snapshot.value.components["aec"]
                    aec?.lifecycle == ComponentLifecycle.READY && aec.health == Health.UNKNOWN
                }
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                val completion = CompletableDeferred<String>()
                val renderProcessed = scope.async(start = CoroutineStart.UNDISPATCHED) {
                    p.reporting.registry.snapshot.first { it.components["aec"]?.health == Health.HEALTHY }
                }
                val driver = createPlaybackDriver(
                    PlaybackDriverPorts(context, scope, p.render.get(), { stage, _, _ ->
                        if (stage in setOf("completed", "failed", "interrupted")) completion.complete(stage)
                    }, p.reporting.reporter("playback"), p.reporting.reporter("render_reference")))
                try {
                    val wav = InstrumentationRegistry.getInstrumentation().context.assets.open("cmd_open_ac.wav")
                        .use { it.readBytes() }
                    driver.play(AudioReply("audio/wav", wav), PlaybackIdentity("device-acoustic-reference"))
                    assertEquals("completed", withTimeout(15_000) { completion.await() })
                    val health = withTimeout(3_000) { renderProcessed.await() }
                    Log.i(tag, "Physically captured during real AudioTrack playback; aec=${health.components["aec"]}")
                } finally {
                    try { driver.close() } finally { scope.cancel() }
                }
            }
        }
    }

    private suspend fun followUp(p: Probe, command: File, first: String) {
        await("first input fully finalized") { !p.capture.captureState.value.recording }
        val wakeCount = p.events.filterIsInstance<RecognitionEvent.Wake>().size
        p.capture.setRoute(MicrophoneRoute.FollowUp("device-follow-up", "origin"))
        play(command)
        val second = p.awaitWindowCommand(1)
        assertNotEquals("follow-up reused original input", first, second)
        assertEquals("follow-up required another wake", wakeCount, p.events.filterIsInstance<RecognitionEvent.Wake>().size)
    }

    /** Exercise actual Activity.onStart/onStop and the retained production ViewModel. */
    @Test fun manualInputAcrossForegroundLifecycle() = runBlocking {
        val prefs = context.getSharedPreferences("autovoice_settings", Context.MODE_PRIVATE)
        val oldMode = prefs.getString("demo_mode", null)
        try {
            prefs.edit().putString("demo_mode", DemoMode.DEMO_OFFLINE.name).commit()
            ActivityScenario.launch(MainActivity::class.java).use { activity ->
                lateinit var vm: MainViewModel
                await("voice runtime bound") {
                    var bound = false
                    activity.onActivity { owner -> owner.runtime?.let { vm = it.model; bound = true } }
                    bound
                }
                await("foreground granted microphone and offline recognition route", 120_000) {
                    val ui = vm.uiState.value
                    val asr = ui.componentHealth.components["local.asr"]
                    check(!ui.assemblyReady || asr?.lifecycle != ComponentLifecycle.FAILED) {
                        "Offline recognition unavailable: ${asr?.error?.code} vendor=${asr?.error?.vendorCode}"
                    }
                    ui.engineReady && micActive()
                }
                activity.onActivity { vm.startManualInput() }
                await("manual turn opens") { vm.uiState.value.recording }
                activity.onActivity { vm.finishManualInput() }
                await("button release ends turn and retains microphone") { !vm.uiState.value.recording && micActive() }
                activity.onActivity { vm.startManualInput() }
                await("second manual turn opens") { vm.uiState.value.recording }
                activity.moveToState(Lifecycle.State.CREATED)
                await("background closes active microphone and cancels input") { !micActive() && !vm.uiState.value.recording }
                activity.moveToState(Lifecycle.State.RESUMED)
                await("foreground restores microphone without opening a turn") { micActive() && !vm.uiState.value.recording }
            }
            await("activity destroyed and released capture") { !micActive() }
        } finally {
            prefs.edit().putString("demo_mode", oldMode).commit()
        }
    }

    private fun micActive() = audio.activeRecordingConfigurations.any { it.clientAudioSessionId != 0 }

    private fun fixture(name: String): File = File(context.filesDir, "acoustic/$name.wav").also {
        assumeTrue("Stage ${it.absolutePath} or specify -e acousticSource external", external || it.isFile)
    }

    private suspend fun play(file: File) {
        Log.i(tag, "PLAY ${file.name}")
        if (external) {
            if (file.name != "wake.wav") delay(5_000)
            return
        }
        assertTrue("Set audible media volume before the acoustic test", audio.getStreamVolume(AudioManager.STREAM_MUSIC) > 0)
        val speaker = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .first { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
        val player = MediaPlayer()
        try {
            player.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            player.setDataSource(file.absolutePath)
            if (Build.VERSION.SDK_INT >= 28) assertTrue("Cannot select built-in speaker", player.setPreferredDevice(speaker))
            val completed = CompletableDeferred<Unit>()
            player.setOnCompletionListener { completed.complete(Unit) }
            player.setOnErrorListener { _, what, extra ->
                completed.completeExceptionally(IllegalStateException("MediaPlayer error $what/$extra"))
                true
            }
            player.prepare()
            player.start()
            if (Build.VERSION.SDK_INT >= 28) await("playback routed to speaker", 1_000) {
                player.routedDevice?.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
            }
            withTimeout(10_000) { completed.await() }
        } finally { player.release() }
    }

    private inner class Probe(val engine: VoiceEngine, val capture: EngineAppControl, val reporting: ChannelComponentReporting,
                              val render: AtomicReference<RenderReferenceSink?>) {
        val events = CopyOnWriteArrayList<RecognitionEvent>()
        val winners = CopyOnWriteArrayList<SemanticEvent.Winner>()
        fun status() = reporting.registry.snapshot.value.components.entries.joinToString { (key, s) ->
            "$key=${s.lifecycle}/${s.error?.code}/${s.error?.vendorCode}"
        }

        suspend fun awaitWindowCommand(index: Int): String {
            await("offline semantic for acoustic command ${index + 1}") { winners.size > index }
            val winner = winners[index]
            val local = winner.result as? EngineResult.Local ?: error("Offline command did not produce a local result")
            assertEquals("window", local.nlu.intent.domain)
            assertEquals("power_on", local.nlu.intent.intent)
            if (BuildConfig.FLAVOR == "iflytek") {
                assertEquals("打开车窗", local.nlu.recognizedText?.trim())
            } else {
                assertTrue("No final transcript for ${winner.recordId}", events.filterIsInstance<RecognitionEvent.Transcript>()
                    .any { it.event.recordId == winner.recordId && it.event.isFinal && it.event.text.isNotBlank() })
            }
            assertTrue("No finalized capture for ${winner.recordId}", events.filterIsInstance<RecognitionEvent.Audio>()
                .any { it.event is CaptureEvent.Finalized && it.event.capture.recordId == winner.recordId })
            Log.i(tag, "Accepted window/power_on id=${winner.recordId}")
            return winner.recordId
        }
    }

    private suspend fun withProbe(requireRecognition: Boolean = true, block: suspend (Probe) -> Unit) {
        val registry = ComponentStatusRegistry()
        val channel = BuildConfig.FLAVOR
        val reporting = ChannelComponentReporting(registry, channel, registry.beginGeneration(channel))
        reporting.registerDefaults()
        val config = requireNotNull(reporting.readConfig { loadEngineConfiguration(context, "demo-offline.json", "demo-dev.json", "") })
        require(!config.cloud.enabled && config.testAudio == null)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val owner = GatewayConnectionOwner(config.cloud, scope)
        val telemetry = TelemetryClient(source = "acoustic-test", okHttp = OkHttpClient(), baseUrl = "",
            deviceId = null, scope = scope, enabled = false)
        val render = AtomicReference<RenderReferenceSink?>()
        val voice = VoiceEngineFactory.create(context, EnginePlatformPorts(owner.recognitionLeases(telemetry::onSessionId), telemetry.engineTelemetry(), reporting, onRenderSink = render::set))
        val engine = voice.engine
        val p = Probe(engine, voice.app, reporting, render)
        try {
            engine.registerRecognitionListener {
                p.events.add(it.value)
                Log.i(tag, "recognition=${it.value.javaClass.simpleName}")
            }
            engine.registerSemanticListener {
                val event = it.value
                if (event is SemanticEvent.Winner) p.winners.add(event)
            }
            val initialized = engine.initialize(config)
            if (requireRecognition) {
                assertEquals(EngineLifecycle.INITIALIZED, initialized.lifecycle)
                await("offline route ready for ${BuildConfig.FLAVOR}", 120_000) {
                    val components = registry.snapshot.value.components
                    val failed = listOf("local.asr", "local.nlu", "frontend", "config").firstOrNull {
                        components[it]?.lifecycle == ComponentLifecycle.FAILED
                    }
                    check(failed == null) { "Offline prerequisite $failed failed: ${p.status()}" }
                    engine.isReady()
                }
                assertEquals(EngineCommandResult.Accepted, engine.startRecognition(MONO_INPUT_ZONE))
            }
            assertEquals(EngineCommandResult.Accepted, engine.startRecording())
            await("physical microphone active") { micActive() }
            block(p)
        } finally {
            Log.i(tag, "channel=$channel health=${p.status()}")
            try { engine.release() } finally { owner.close(); telemetry.close(); scope.cancel() }
        }
    }

    private suspend fun await(description: String, timeoutMs: Long = 20_000, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (!condition()) {
            if (SystemClock.elapsedRealtime() >= deadline) fail("Timed out waiting for $description")
            delay(25)
        }
    }
}
