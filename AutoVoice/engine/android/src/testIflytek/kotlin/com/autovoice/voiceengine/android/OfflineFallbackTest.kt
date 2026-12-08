package com.autovoice.voiceengine.android

import android.content.ContextWrapper
import com.autovoice.common.GatewayConnectionOwner
import com.autovoice.common.telemetry.TelemetryClient
import com.autovoice.engine.channels.SelectedSpeechChannel
import com.autovoice.voicecore.health.ChannelComponentReporting
import com.autovoice.voicecore.health.ComponentStatusRegistry
import com.autovoice.voicecore.health.Lifecycle
import com.autovoice.voiceengine.api.EngineCommandResult
import com.autovoice.voiceengine.api.MONO_INPUT_ZONE
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class OfflineFallbackTest {
    @Test fun `explicit fake command route is ready without enabling the vendor component`() = runBlocking {
        val channel = SelectedSpeechChannel.create()
        val config = channel.missingAssetConfig("demo-offline.json", "demo-full.json")
        val registry = ComponentStatusRegistry()
        val health = ChannelComponentReporting(registry, channel.id, registry.beginGeneration(channel.id))
        health.registerDefaults()
        health.readConfig { config }
        val owner = GatewayConnectionOwner(config.cloud, this)
        val telemetry = TelemetryClient(source = "test", okHttp = OkHttpClient(), baseUrl = "",
            deviceId = null, scope = this, enabled = false)
        val ports = EnginePlatformPorts(owner, telemetry, health)
        val engine = DefaultVoiceEngine { cfg, events, changed ->
            VoiceEngineFactory.open(ContextWrapper(null), cfg, ports, events, changed, channel) { _, _ -> FakeCapture() }
        }
        try {
            val snapshot = engine.initialize(config)
            assertEquals(Lifecycle.DISABLED, registry.snapshot.value.components.getValue("local.asr").lifecycle)
            assertTrue(snapshot.availability.localReady)
            assertFalse(snapshot.availability.cloudReady)
            assertTrue(engine.isReady())
            assertEquals(EngineCommandResult.Accepted, engine.startRecognition(MONO_INPUT_ZONE))
        } finally {
            engine.release()
            telemetry.close()
            owner.close()
        }
    }
}
