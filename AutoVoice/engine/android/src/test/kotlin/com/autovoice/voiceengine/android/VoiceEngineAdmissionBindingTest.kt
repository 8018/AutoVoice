package com.autovoice.voiceengine.android

import android.content.ContextWrapper
import com.autovoice.voiceengine.health.EngineCapabilityEvaluator
import com.autovoice.voiceengine.api.*
import com.autovoice.common.GatewayConnectionOwner
import com.autovoice.common.telemetry.TelemetryClient
import com.autovoice.voicecore.audio.RenderReferenceSink
import com.autovoice.voicecore.audio.RenderReferenceFrame
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.OkHttpClient
import com.autovoice.engine.channels.LocalEngineAssembly
import com.autovoice.engine.channels.SelectedSpeechChannel
import com.autovoice.engine.channels.SpeechChannel
import com.autovoice.engine.channels.SpeechChannelCapabilities
import com.autovoice.voicecore.*
import com.autovoice.voicecore.health.*
import com.autovoice.voiceengine.local.TextRuleNluEngine
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

internal class FakeCapture : EngineCapture {
    override val captureState = MutableStateFlow(CaptureState())
    override val captureReady = true
    override val hasPermission = true
    override var recordingEnabled = false
    override val renderSink = object : RenderReferenceSink {
        override fun acceptRender(frame: RenderReferenceFrame) = false
        override fun invalidateRender(playbackId: Long) {}
    }
    override fun startRecording(): Boolean { recordingEnabled = true; return true }
    override fun stopRecording() { recordingEnabled = false }
    override fun startManualInput(doa: Int) {}
    override fun finishManualInput() {}
    override fun cancelManualInput() {}
    override fun setRoute(route: MicrophoneRoute) {}
    override fun setRealtimeInput(enabled: Boolean, doa: Int) = false
    override fun setPlaybackSpeaking(speaking: Boolean) {}
    override fun permissionChanged(granted: Boolean) {}
    override fun close() {}
}

class VoiceEngineAdmissionBindingTest {
    @TempDir lateinit var dir: File
    private fun ports(cfg: DemoConfig, reporting: ChannelComponentReporting, scope: CoroutineScope): EnginePlatformPorts =
        EnginePlatformPorts(GatewayConnectionOwner(cfg.cloud, scope), TelemetryClient(
            source = "test", okHttp = OkHttpClient(), baseUrl = "", deviceId = null, scope = scope, enabled = false
        ), reporting)

    @Test fun `factory failure releases the local runtime and its owned scope`() = runBlocking {
        val selected = SelectedSpeechChannel.create()
        val cfg = DemoConfig.fromJson(File("../../app/src/${selected.id}/assets/demo-offline.json").readText())
        var closes = 0
        lateinit var engineScope: CoroutineScope
        val channel = object : SpeechChannel by selected {
            override fun createLocalEngines(context: android.content.Context, config: DemoConfig, scope: CoroutineScope): LocalEngineAssembly {
                engineScope = scope
                return LocalEngineAssembly(AsrEngine { _, _, _ -> null }, TextRuleNluEngine()) { closes++ }
            }
        }
        val context = object : ContextWrapper(null) { override fun getFilesDir() = dir; override fun getSystemService(name: String): Any? = null }
        val registry = ComponentStatusRegistry()
        val reporting = ChannelComponentReporting(registry,channel.id,registry.beginGeneration(channel.id))
        reporting.registerDefaults()
        val ports = ports(cfg, reporting, this)
        try {
            val dispatcher = EngineEventDispatcher(1) {}
            try {
            assertThrows(IllegalStateException::class.java) {
                runBlocking { VoiceEngineFactory.open(context, cfg, ports, dispatcher, {}, channel) { _, _ ->
                    error("controlled assembly failure")
                } }
            }
            } finally { dispatcher.close() }
            assertEquals(1, closes)
            assertFalse(engineScope.isActive)
        } finally { ports.gateway.close(); ports.telemetry.close() }
    }
    @Test fun `actual offline factory binds accepted facts before local work and final output is observed once`() = runBlocking {
        val selected = SelectedSpeechChannel.create()
        val cfg = DemoConfig.fromJson(File("../../app/src/${selected.id}/assets/demo-offline.json").readText())
        val provider = AtomicReference<LocalRequestAdmissionProvider?>()
        val entered = CompletableDeferred<LocalRequestAdmission>()
        val executed = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val recognized = java.util.concurrent.CopyOnWriteArrayList<String?>()
        val bound = java.util.concurrent.atomic.AtomicBoolean(false)
        val asr = object : AsrEngine {
            override fun recognize(turnId: String,segment: ByteArray,sink: AsrSink): AsrResult? {
                val facts = requireNotNull(provider.get()?.capture(turnId));entered.complete(facts)
                check(release.await(2,TimeUnit.SECONDS))
                if (!facts.valid(System.nanoTime()/1_000_000)) return null
                return AsrResult("打开车窗",isFinal = true).also { sink.onTranscript(it);sink.onTurnEstablished() }
            }
        }
        val channel = object : SpeechChannel by selected {
            override val capabilities get() = SpeechChannelCapabilities(localBridgeAvailable = bound.get(),
                auxiliaryBridgeAvailable = bound.get(),openMicDeviceValidated = false)
            override fun createLocalEngines(context: android.content.Context,config: DemoConfig,scope: CoroutineScope) =
                LocalEngineAssembly(asr,TextRuleNluEngine(),bindAdmission = { provider.set(it);bound.set(true) }) { provider.set(null) }
        }
        val context = object : ContextWrapper(null) { override fun getFilesDir() = dir; override fun getSystemService(name: String): Any? = null }
        val registry = ComponentStatusRegistry();val reporting = ChannelComponentReporting(registry,channel.id,registry.beginGeneration(channel.id))
        reporting.registerDefaults()
        for (id in listOf("config","iflytek.runtime","frontend","local.asr","local.nlu","vad.aux","aec")) {
            val r = reporting.reporter(id);r.report(r.start("fixture"),ComponentUpdate.ready())
        }
        val scope = CoroutineScope(SupervisorJob()+Dispatchers.Default)
        val ports = ports(cfg, reporting, scope)
        lateinit var pipeline: SpeechPipeline
        val engine = DefaultVoiceEngine { config, events, changed ->
            VoiceEngineFactory.open(context, config, ports, events, changed, channel) { _, boundPipeline ->
                pipeline = boundPipeline
                FakeCapture()
            }
        }
        engine.registerRecognitionListener {
            val value = it.value
            if (value is RecognitionEvent.Transcript) recognized.add(value.event.text)
        }
        engine.registerSemanticListener { if (it.value is SemanticEvent.Winner) executed.complete(Unit) }
        assertEquals(EngineLifecycle.INITIALIZED, engine.initialize(cfg).lifecycle)
        try {
            assertTrue(bound.get());assertNull(provider.get()!!.capture("unknown"))
            val caps = EngineCapabilityEvaluator.evaluate(registry.snapshot.value,false,channel.capabilities.auxiliaryBridgeAvailable,
                channel.capabilities.localBridgeAvailable,openMicDeviceValidated = channel.capabilities.openMicDeviceValidated)
            assertEquals(CapabilityAvailability.AVAILABLE,caps.features["local"])
            assertEquals(CapabilityAvailability.AVAILABLE,caps.features["follow_up"])
            assertEquals(CapabilityAvailability.UNAVAILABLE,caps.features["barge_in"])
            assertEquals(EngineCommandResult.Accepted, engine.startRecognition(MONO_INPUT_ZONE))
            assertEquals(EngineCommandResult.Rejected("unsupported_zone"), engine.startRecognition(ALL_INPUT_ZONES))
            assertEquals(EngineCommandResult.Rejected("unsupported_zone"), engine.startRecognition(5))
            assertEquals(EngineCommandResult.Rejected("unsupported_zone"), engine.restartRecognitionForWake(5))
            assertEquals(EngineCommandResult.Accepted, engine.restartRecognitionForWake(2))
            assertEquals(EngineCommandResult.Accepted, engine.restartRecognitionForWake(MONO_INPUT_ZONE))
            assertEquals(EngineCommandResult.AlreadyInState, engine.startRecognition(MONO_INPUT_ZONE))
            pipeline.onListeningStart()
            pipeline.onTurnSegment(ByteArray(1024))
            val facts = withTimeout(2000) { entered.await() }
            assertTrue(facts.finalized());engine.stopRecognition(ALL_INPUT_ZONES);assertTrue(facts.valid(System.nanoTime()/1_000_000))
            release.countDown()
            withTimeout(2000) { executed.await() }
            assertEquals(listOf("打开车窗"),recognized)
        } finally { release.countDown();engine.release();ports.gateway.close();ports.telemetry.close();scope.cancel() }
    }
}
