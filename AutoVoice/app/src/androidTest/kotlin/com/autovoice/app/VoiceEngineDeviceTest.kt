package com.autovoice.app

import com.autovoice.app.presentation.DemoMode
import android.app.Application
import android.content.Context
import android.media.AudioManager
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.autovoice.app.health.ProcessComponentHealth
import com.autovoice.common.GatewayConnectionOwner
import com.autovoice.common.telemetry.TelemetryClient
import com.autovoice.common.telemetry.engineTelemetry
import com.autovoice.voicecore.health.ChannelComponentReporting
import com.autovoice.voicecore.health.ComponentScope
import com.autovoice.voicecore.health.ComponentStatusRegistry
import com.autovoice.voicecore.health.Health
import com.autovoice.voicecore.health.Lifecycle
import com.autovoice.voiceengine.android.EnginePlatformPorts
import com.autovoice.voiceengine.android.loadEngineConfiguration
import com.autovoice.voiceengine.android.VoiceEngineFactory
import com.autovoice.voiceengine.api.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.junit.Test

@RunWith(AndroidJUnit4::class)
class VoiceEngineDeviceTest {
    @Test fun offlineFacadeControlsThePhysicalMicrophone() = checkCapture(false)
    @Test fun refusedGatewayLeavesLocalRouteAvailable() = checkCapture(true)

    private fun checkCapture(failGateway: Boolean) = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        fun recording() = audio.activeRecordingConfigurations.any { it.clientAudioSessionId != 0 }
        val registry = ComponentStatusRegistry()
        val channel = BuildConfig.FLAVOR
        val reporting = ChannelComponentReporting(registry, channel, registry.beginGeneration(channel))
        reporting.registerDefaults()
        val config = requireNotNull(reporting.readConfig {
            val offline = loadEngineConfiguration(context, "demo-offline.json", "demo-dev.json", "")
            if (failGateway) offline.copy(cloud = offline.cloud.copy(enabled = true, gatewayUrl = "ws://127.0.0.1:1/ws")) else offline
        })
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val owner = GatewayConnectionOwner(config.cloud, scope)
        val telemetry = TelemetryClient(source = "device-test", okHttp = OkHttpClient(), baseUrl = "",
            deviceId = null, scope = scope, enabled = false)
        val engine = VoiceEngineFactory.create(context, EnginePlatformPorts(owner.recognitionLeases(telemetry::onSessionId), telemetry.engineTelemetry(), reporting)).engine
        val lifecycle = java.util.concurrent.CopyOnWriteArrayList<EngineLifecycle>()
        val snapshots = MutableStateFlow<EngineInitSnapshot?>(null)
        engine.registerInitializationListener { lifecycle += it.lifecycle; snapshots.value = it }
        try {
            assertEquals(EngineLifecycle.INITIALIZED, engine.initialize(config).lifecycle)
            if (failGateway) {
                val settled = withTimeout(60000) {
                    requireNotNull(snapshots.first { state ->
                        if (state == null) return@first false
                        val components = state.availability.components
                        fun terminalFailure(id: String): Boolean {
                            val status = components[id] ?: return false
                            val cause = components[status.rootCauseId]
                            return status.lifecycle == Lifecycle.FAILED ||
                                status.lifecycle == Lifecycle.READY && status.health == Health.UNAVAILABLE ||
                                cause?.lifecycle == Lifecycle.FAILED ||
                                cause?.lifecycle == Lifecycle.READY && cause.health == Health.UNAVAILABLE
                        }
                        components["cloud"]?.lifecycle == Lifecycle.FAILED &&
                            (state.availability.localReady || terminalFailure("local.asr") || terminalFailure("local.nlu"))
                    })
                }
                val statuses = settled.availability.components.mapValues { (_, s) -> "${s.lifecycle}/${s.error?.code}/${s.rootCauseId}" }
                assertFalse("Refused cloud reported ready: $statuses", settled.availability.cloudReady)
                assertTrue("Local route unavailable after gateway refusal: $statuses", settled.availability.localReady)
                assertTrue("Capture prerequisites unavailable: $statuses", settled.ready)
                assertEquals(EngineCommandResult.Accepted, engine.startRecognition(1))
                assertFalse(recording())
                engine.stopRecognition(0)
            }
            assertFalse("Initialization started the microphone", recording())
            assertEquals(EngineCommandResult.Accepted, engine.startRecording())
            withTimeout(5000) { while (!recording()) delay(50) }
            assertEquals("Starting capture opened recognition", EngineCommandResult.AlreadyInState, engine.stopRecognition(0))
            assertTrue("Closing recognition stopped capture", recording())
            assertEquals(EngineCommandResult.Accepted, engine.stopRecording())
            withTimeout(5000) { while (recording()) delay(50) }
            assertEquals(EngineCommandResult.AlreadyInState, engine.stopRecording())
            val components = registry.snapshot.value.components
            android.util.Log.i("VoiceEngineAcceptance", "channel=$channel ready=${engine.isReady()} " +
                components.entries.joinToString { (id, s) -> "$id=${s.lifecycle}/${s.error?.code}" })
        } finally {
            try { engine.release() } finally {
                owner.close(); telemetry.close(); scope.cancel()
            }
        }
        assertEquals(EngineLifecycle.RELEASED, lifecycle.last())
        assertFalse(recording())
    }

    @Test fun modeChangeReplacesActiveGenerationAndBackgroundStopsCapture() = runBlocking {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val app = ctx.applicationContext as Application
        val prefs = ctx.getSharedPreferences("autovoice_settings", Context.MODE_PRIVATE)
        val previous = prefs.getString("demo_mode", null)
        val store = ViewModelStore()
        val audio = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        fun recording() = audio.activeRecordingConfigurations.any { it.clientAudioSessionId != 0 }
        try {
            prefs.edit().putString("demo_mode", DemoMode.DEMO_OFFLINE.name).commit()
            val vm = withContext(Dispatchers.Main) {
                ViewModelProvider(store, ViewModelProvider.AndroidViewModelFactory(app))[MainViewModel::class.java]
            }
            suspend fun waitFor(mode: DemoMode, after: Long): Long = withTimeout(60000) {
                while (true) {
                    val ui = vm.uiState.value
                    if (ui.mode == mode && ui.assemblyReady && ui.componentHealth.generation > after) break
                    delay(100)
                }
                vm.uiState.value.componentHealth.generation
            }
            val first = waitFor(DemoMode.DEMO_OFFLINE, 0)
            withContext(Dispatchers.Main) { vm.onForeground() }
            withTimeout(5000) { while (!recording()) delay(50) }
            withContext(Dispatchers.Main) { vm.onBackground() }
            withTimeout(5000) { while (recording()) delay(50) }
            withContext(Dispatchers.Main) { vm.setMode(DemoMode.DEMO_FULL) }
            val second = waitFor(DemoMode.DEMO_FULL, first)
            withContext(Dispatchers.Main) { vm.setMode(DemoMode.DEMO_OFFLINE) }
            waitFor(DemoMode.DEMO_OFFLINE, second)
            assertFalse("Switching mode in background opened the microphone", recording())
        } finally {
            val registry = ProcessComponentHealth.registry
            val releasedGeneration = registry.snapshot.value.generation
            try {
                withContext(Dispatchers.Main) { store.clear() }
                // onCleared schedules SDK shutdown. The next case shares this process.
                withTimeout(60000) {
                    registry.snapshot.first { snapshot ->
                        snapshot.generation == releasedGeneration && snapshot.components.values
                            .filter { it.descriptor.scope == ComponentScope.ASSEMBLY }
                            .all { it.lifecycle == Lifecycle.RELEASED }
                    }
                }
            } finally { prefs.edit().putString("demo_mode", previous).commit() }
        }
    }
}
