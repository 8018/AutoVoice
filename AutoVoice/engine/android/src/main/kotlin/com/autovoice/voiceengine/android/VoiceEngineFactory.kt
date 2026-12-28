package com.autovoice.voiceengine.android

import android.content.Context
import android.net.ConnectivityManager
import android.util.Log
import com.autovoice.voicecore.audio.RenderReferenceSink
import com.autovoice.common.api.RecognitionLeaseFactory
import com.autovoice.common.api.EngineTelemetry
import com.autovoice.common.api.TelemetryStages
import com.autovoice.engine.channels.SelectedSpeechChannel
import com.autovoice.engine.channels.SpeechChannel
import com.autovoice.voicecore.LocalRequestAdmissionProvider
import com.autovoice.voicecore.health.*
import com.autovoice.voiceengine.AsrModule
import com.autovoice.voiceengine.NluModule
import com.autovoice.voiceengine.RecognitionGate
import com.autovoice.voiceengine.api.*
import com.autovoice.voiceengine.api.arbiter.DecisionSink
import com.autovoice.voiceengine.arbiter.createSemanticArbitration
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect

private const val FACTORY_TAG = "VoiceEngineFactory"

class EnginePlatformPorts(
    val gateway: RecognitionLeaseFactory,
    val telemetry: EngineTelemetry,
    val reporting: ChannelComponentReporting,
    val sink: DecisionSink = DecisionSink {},
    val debug: Boolean = false,
    val onRenderSink: (RenderReferenceSink?) -> Unit = {},
    val onCaptureState: (CaptureState) -> Unit = {},
    val onReset: () -> Unit = {},
    val onFollowUpUnavailable: (MicrophoneRoute.FollowUp) -> Unit = {},
)

internal interface EngineCapture : CaptureControl, AutoCloseable {
    val captureReady: Boolean
    val hasPermission: Boolean
    val recordingEnabled: Boolean
    val renderSink: RenderReferenceSink
    fun startRecording(): Boolean
    fun stopRecording()
}

object VoiceEngineFactory {
    /** Single factory entry returning strictly isolated role views for one engine generation. */
    fun create(context: Context, ports: EnginePlatformPorts): EngineBindings {
        val engine = newEngine(context, ports)
        return EngineBindings(engine = engine, dialogue = engine, app = engine)
    }

    private fun newEngine(context: Context, ports: EnginePlatformPorts): DefaultVoiceEngine {
        val application = context.applicationContext ?: context
        return DefaultVoiceEngine { config, events, changed ->
            open(application, config, ports, events, changed, SelectedSpeechChannel.create())
        }
    }

    internal suspend fun open(
        context: Context, cfg: EngineConfig, ports: EnginePlatformPorts, events: EngineEvents,
        changed: (EngineAvailability) -> Unit, channel: SpeechChannel,
        createCapture: (CoroutineScope, SpeechPipeline) -> EngineCapture = { scope, pipeline ->
            AndroidCapture(context, cfg, channel, ports.reporting, scope, pipeline, ports.onCaptureState,
                ports.onReset, ports.onFollowUpUnavailable, ports.debug)
        },
    ): EngineRuntime {
        channel.validateConfig(cfg)
        val reporting = ports.reporting
        channel.attachReporting(reporting)
        val telemetry = ports.telemetry
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val cleanup = ArrayDeque<suspend () -> Unit>()
        suspend fun release() = withContext(NonCancellable) {
            while (cleanup.isNotEmpty()) {
                runCatching { cleanup.removeLast().invoke() }.onFailure { Log.w(FACTORY_TAG, "Engine cleanup failed", it) }
            }
        }
        cleanup.addLast { scope.cancel() }
        try {
            val telemetrySink = DecisionSink { entry ->
                telemetry.recordFor(
                    entry.utteranceId,
                    if (entry.arbiter == "on-device") {
                        TelemetryStages.DEVICE_ARBITER
                    } else {
                        TelemetryStages.CLOUD_ARBITER
                    },
                    "info",
                    mapOf("route" to entry.route, "reason" to entry.reason),
                )
                ports.sink.onDecision(entry)
            }

            val recognitionGate = RecognitionGate()
            val asrModule = AsrModule()
            val nluModule = NluModule()
            val lease = ports.gateway.acquire()
            val cloudRunner = try {
                GatewayRecognitionRuntime(lease, cfg.cloud, telemetrySink, scope,
                    recognitionGate = recognitionGate, asrModule = asrModule, nluModule = nluModule)
            } catch (error: Throwable) {
                lease.close()
                throw error
            }
            cleanup.addLast { cloudRunner.close() }
            val cloudHealth = bindCloudHealth(cloudRunner, reporting.reporter("cloud"), cfg.cloud.enabled)
            cleanup.addLast { cloudHealth.close() }
            if (!cfg.cloud.enabled) reporting.disabled("cloud")
            cloudRunner.onConnectionEvent = { stage, level, payload -> telemetry.record(stage, level, payload) }
            val localEngines = channel.createLocalEngines(context, cfg, scope)
            cleanup.addLast { localEngines.shutdown() }
            val onDeviceArbiter = createSemanticArbitration(cfg.cloud.waitMs, telemetrySink, telemetry::recordFor)
            val arbiterCleanup: suspend () -> Unit = { onDeviceArbiter.close() }
            cleanup.addLast(arbiterCleanup)
            val engineRef = AtomicReference<SpeechPipeline?>()
            val pipeline = SpeechPipeline(
                cfg = cfg, arbiter = onDeviceArbiter, telemetry = telemetry, events = { events },
                networkAvailable = { (context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager)?.activeNetwork != null },
                local = localEngines.createRoute(
                    asrModule = asrModule,
                    nluModule = nluModule,
                    onRecognized = { turnId, result ->
                        engineRef.get()?.onRecognized(turnId, result.text, result.isFinal, RecognitionSource.LOCAL)
                        telemetry.record(
                            TelemetryStages.LOCAL_ASR,
                            "info",
                            mapOf("text" to result.text, "isFinal" to result.isFinal),
                        )
                    },
                    onTurnEstablished = { engineRef.get()?.onAsrTurnEstablished(it, RecognitionSource.LOCAL) },
                    onResult = { _, result, durationMs ->
                        val intent = result.intent
                        Log.i(FACTORY_TAG, "本地 NLU 意图: ${intent.domain}/${intent.intent} (${intent.slots})")
                        telemetry.record(
                            TelemetryStages.LOCAL_NLU,
                            "info",
                            mapOf(
                                "text" to (result.recognizedText ?: ""),
                                "intent" to "${intent.domain}/${intent.intent}",
                                "durationMs" to durationMs,
                            ),
                        )
                    },
                    onFailure = { _, error, durationMs ->
                        Log.w(FACTORY_TAG, "本地链路异常，降级 unknown 意图", error)
                        telemetry.record(
                            TelemetryStages.LOCAL_NLU,
                            "warn",
                            mapOf("intent" to "unknown/vehicle", "durationMs" to durationMs),
                        )
                    },
                ),
                cloud = cloudRunner,

                scope = scope, recognitionGate = recognitionGate, debugBuild = ports.debug,
                emitsUnrecognizedOnEmptyTurn = channel.capabilities.emitsUnrecognizedOnEmptyTurn,
            )
            // CandidateCoordinator now owns the arbiter; remove by explicit reference rather than stack position.
            cleanup.remove(arbiterCleanup)
            cleanup.addLast { pipeline.close() }
            engineRef.set(pipeline)
            localEngines.bindAdmission(LocalRequestAdmissionProvider(pipeline::localAdmission))
            cloudRunner.onAsrResult = { text, final, id -> if (text.isNotBlank()) pipeline.onRecognized(id, text, final, RecognitionSource.CLOUD) }
            cloudRunner.onAsrTurnEstablished = { pipeline.onAsrTurnEstablished(it, RecognitionSource.CLOUD) }
            cloudRunner.onReplyText = pipeline::acceptReplyText
            cloudRunner.onCaptionReset = pipeline::resetReplyText
            cloudRunner.onRealtimeReply = events::onRealtimeReply
            cloudRunner.onRealtimeSpeechStarted = events::onRealtimeSpeechStarted
            cloudRunner.onCloudUnavailable = pipeline::onCloudUnavailable
            cloudRunner.onPendingReceived = { id ->
                onDeviceArbiter.submitPending(id)
                pipeline.setCloudPending(id, true)
            }
            cloudRunner.utteranceIdProvider = { pipeline.currentUtteranceId }
            val capture = createCapture(scope, pipeline)
            cleanup.addLast { capture.close() }
            cleanup.addLast { ports.onRenderSink(null) }
            ports.onRenderSink(capture.renderSink)
            if (cfg.cloud.enabled) {
                try { cloudRunner.ensureReady() }
                catch (cancel: CancellationException) { throw cancel }
                catch (error: Exception) { Log.w(FACTORY_TAG, "Cloud route unavailable at initialization", error) }
            }
            fun currentAvailability(): EngineAvailability {
                val components = reporting.registry.snapshot.value.components
                fun ready(id: String) = components[id]?.let { it.lifecycle == Lifecycle.READY && it.health != Health.UNAVAILABLE } == true
                return EngineAvailability(
                    captureReady = capture.captureReady,
                    localReady = channel.capabilities.localBridgeAvailable && ready("local.nlu") &&
                        (cfg.local.asr == com.autovoice.voicecore.DemoConfig.LOCAL_ASR_FAKE || ready("local.asr")),
                    cloudReady = cfg.cloud.enabled && ready("cloud"),
                    issue = if (!capture.hasPermission) "microphone_permission_denied" else null,
                    components = components,
                )
            }
            val observer = scope.launch {
                reporting.registry.snapshot.collect { changed(currentAvailability()) }
            }
            cleanup.addLast { observer.cancel() }
            return EngineRuntime(
                capture = capture,
                dialogue = pipeline,
                text = pipeline,
                availability = ::currentAvailability,
                setWeakNetwork = { pipeline.weakNetwork = it },
                warmUp = cloudRunner::warmUp,
                isCurrentRealtimeOutput = cloudRunner::isCurrentRealtimeOutput,
                shutdown = ::release,
            )
        } catch (error: Throwable) {
            release()
            throw error
        }
    }

    internal fun bindCloudHealth(runner: GatewayRecognitionRuntime, reporter: ComponentReporter, enabled: Boolean): CloudConnectionReporting =
        CloudConnectionReporting(reporter).also { binding ->
            runner.onConnectionDiagnostic = { event -> if (enabled) binding.accept(event) }
        }
}
