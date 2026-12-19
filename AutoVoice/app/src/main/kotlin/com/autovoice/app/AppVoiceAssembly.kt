package com.autovoice.app

import com.autovoice.common.SpeechPosition
import android.content.Context
import com.autovoice.audiofrontend.RenderReferenceFrame
import com.autovoice.audiofrontend.RenderReferenceSink
import com.autovoice.app.navigation.NavigationInputController
import com.autovoice.business.*
import com.autovoice.business.vehicle.MockVehicleState
import com.autovoice.business.vehicle.VehicleContextProvider
import com.autovoice.common.GatewayConnectionOwner
import com.autovoice.common.telemetry.TelemetryClient
import com.autovoice.common.telemetry.TelemetryStages
import com.autovoice.tts.*
import com.autovoice.tts.android.PlaybackDriverPorts
import com.autovoice.tts.android.createPlaybackDriver
import com.autovoice.voicebusiness.VoiceBusinessService
import com.autovoice.voicebusiness.ContextCoordinator
import com.autovoice.voicebusiness.ContextualInput
import com.autovoice.voicebusiness.bindTo
import com.autovoice.voicebusiness.dialog.DialogueSnapshot
import com.autovoice.voicebusiness.effect.EffectDispatcher
import com.autovoice.voicecore.DemoConfig
import com.autovoice.voicecore.health.ChannelComponentReporting
import com.autovoice.voiceengine.android.EnginePlatformPorts
import com.autovoice.voiceengine.android.VoiceEngineFactory
import com.autovoice.voiceengine.api.*
import com.autovoice.voiceengine.arbiter.DecisionSink
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import okhttp3.OkHttpClient

internal class AppVoiceAssembly(private val context: Context) : VoiceSessionFactory {
    override suspend fun create(request: SessionRequest, callbacks: SessionCallbacks): AppVoiceSession {
        val cfg = request.cfg
        val reporting = request.reporting
        val vehicle = request.vehicle
        val vehicleContext = request.vehicleContext
        val navigationInput = request.navigationInput
        val contexts = ContextCoordinator(listOf(
            BusinessContextProvider(navigationInput::capturedSummary),
            BusinessContextProvider {
                if (vehicle.isAcOn) DomainSummary("climate", mapOf("power" to "on",
                    "driverCelsius" to vehicle.acTemperature.toString())) else null
            },
        ))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val sink = callbacks.sink
        val onVehicleApplied = callbacks.onVehicleApplied
        val onLocalRecognized = callbacks.onLocalRecognized
        val onDocumentReply = callbacks.onDocumentReply
        val onCommandAdmitted = callbacks.onCommandAdmitted
        val onReplyText = callbacks.onReplyText
        val onCloudPending = callbacks.onCloudPending
        val onConversationMode = callbacks.onConversationMode
        val onDialogueState = callbacks.onDialogueState
        val onDialogueExit = callbacks.onDialogueExit
        val onTextInputError = callbacks.onTextInputError
        val onGuideChanged = callbacks.onGuideChanged
        val bindGuideDismiss = callbacks.bindGuideDismiss
        val onReset = callbacks.onReset
        val onFollowUpUnavailable = callbacks.onFollowUpUnavailable
        val cleanup = ArrayDeque<suspend () -> Unit>()
        suspend fun release() {
            withContext(NonCancellable) {
                while (cleanup.isNotEmpty()) {
                    runCatching { cleanup.removeLast().invoke() }.onFailure { android.util.Log.w("AppVoiceAssembly", "Release failed", it) }
                }
            }
        }
        cleanup.addLast { scope.cancel() }
        try {
            val owner = GatewayConnectionOwner(cfg.cloud, scope, newsEnabled = BuildConfig.NEWS_STREAM,
                locationProvider = {
                    vehicleContext.snapshot().position?.let { point ->
                        SpeechPosition(point.latitude, point.longitude, point.phoneFix?.let {
                            SpeechPosition.GpsFix(it.capturedAtEpochMs, it.ageMs, it.accuracyMeters)
                        })
                    }
                },
                captureNavigation = navigationInput::wireContext,
                captureContext = contexts::freeze,
                taskContext = true,
            )
            cleanup.addLast { owner.close() }
            val telemetryScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val telemetry = createTelemetry(cfg, owner, telemetryScope)
            cleanup.addLast {
                telemetry.finishOpenRounds("engine_closed")
                telemetry.close()
                telemetryScope.cancel()
            }
            val dmRef = AtomicReference<VoiceBusinessService?>()
            val bindings = ApplicationGatewayBindings(owner, { guide ->
                onGuideChanged(guide)
                if (!guide.generating && guide.turnId.isNotBlank()) {
                    dmRef.get()?.completeExternalStream(guide.turnId, failed = guide.error != null)
                }
            },
                onLost = {
                    contexts.reset()
                    navigationInput.connectionLost()
                    dmRef.get()?.resetDialogue()
                },
            )
            cleanup.addLast { bindings.close() }
            val render = AtomicReference<RenderReferenceSink?>()
            val voice = VoiceEngineFactory.create(context, EnginePlatformPorts(
                owner, telemetry, reporting, sink, BuildConfig.DEBUG, render::set,
                {}, onReset, onFollowUpUnavailable,
            ))
            val engine = voice.engine
            cleanup.addLast { engine.release() }
            val outputRef = AtomicReference<TtsPlaybackOutput?>()
            val driver = createPlaybackDriver(
                PlaybackDriverPorts(context, scope, object : RenderReferenceSink {
                    override fun acceptRender(frame: RenderReferenceFrame) = render.get()?.acceptRender(frame) ?: false
                    override fun invalidateRender(playbackId: Long) { render.get()?.invalidateRender(playbackId) }
                }, { stage, level, data -> outputRef.get()?.acceptPlaybackEvent(stage, level, data) },
                    reporting.reporter("playback"), reporting.reporter("render_reference")))
            cleanup.addLast { driver.close() }
            val output = createTtsOutput(
                synthesizer = bindings.ttsSynthesizer, cacheDir = File(context.filesDir, "tts_cache"),
                driver = driver, scope = scope,
                isCurrentTurn = { dmRef.get()?.conversation?.isCurrentRecord(it) == true },
                isCurrentRealtime = { voice.app.isCurrentRealtimeOutput(it.generation) },
                events = TtsEventSink { stage, level, payload ->
                    telemetry.recordFor(payload["turnId"] as? String ?: "", stage, level, payload - "turnId")
                },
                onPlaybackStage = { identity, stage -> dmRef.get()?.onPlaybackLifecycle(identity.turnId, stage) },
                onEmptyOutput = { id -> dmRef.get()?.conversation?.onPlaybackEnded(id) },
            )
            outputRef.set(output)
            bindings.travelGuide.onNarration = output::narrate
            val business = DefaultBusinessHandler(vehicle,
                onVehicleApplied = onVehicleApplied,
                onConversationMode = { enabled ->
                    if (enabled) dmRef.get()?.resetDialogue()
                    onConversationMode(enabled)
                },
                onExitDialogue = {
                    dmRef.get()?.exitCurrentDialogue()
                    onDialogueExit()
                },
                onTravelGuideStarted = bindings::startTravelGuide)
            val adoptedInput = ContextualInput(navigationInput, contexts)
            val effectDispatcher = EffectDispatcher(output, voice.dialogue, business)
            val contextEffects = effectDispatcher.observeContext { effect ->
                when (effect) {
                    is com.autovoice.business.DmEffect.PublishContext -> {
                        val domain = effect.contextPayload["domain"] as? String ?: "task"
                        owner.publishTaskContext(effect.key.originRecordId, effect.key.ver, domain, effect.contextPayload)
                    }
                    is com.autovoice.business.DmEffect.CloseContext -> {
                        owner.closeTaskContext(effect.key.originRecordId, effect.key.ver)
                    }
                    else -> Unit
                }
            }
            cleanup.addLast { contextEffects.close() }
            val dm = VoiceBusinessService(
                documents = bindings.news,
                tts = output, business = business, scope = scope, engine = voice.dialogue,
                onTurnAdmitted = { turn ->
                    onCommandAdmitted(turn)
                    bindings.travelGuide.confirmTurn(turn)
                },
                onCurrentTextFailure = { onTextInputError("云端处理失败，请重试") },
                onExecution = { turnId, intent, result ->
                    if (result.status == BusinessResult.Status.APPLIED) contexts.applied(turnId, intent.domain)
                    telemetry.recordFor(
                        turnId,
                        TelemetryStages.EXECUTE,
                        "info",
                        mapOf(
                            "intent" to "${intent.domain}/${intent.intent}",
                            "operationId" to OperationId.from(intent)?.id,
                            "result" to result.status.name.lowercase(),
                            "speakText" to (result.speakText ?: ""),
                        ),
                    )
                },
                onExecutionFailure = { turnId ->
                    telemetry.recordFor(turnId, TelemetryStages.EXECUTE, "warn", mapOf("result" to "failed"))
                },
                onRecognizedText = onLocalRecognized,
                adoptedInput = adoptedInput,
                onInputZoneChanged = adoptedInput::endInteraction,
                onReplyText = onReplyText,
                onDocumentReply = onDocumentReply,
                onCloudPending = onCloudPending,
                onDialogueState = onDialogueState,
                finishOpenRounds = telemetry::finishOpenRounds,
                endRound = telemetry::end,
                effectDispatcher = effectDispatcher,
            )
            dmRef.set(dm)
            navigationInput.bindTaskCoordinator(dm.tasks) {
                dm.conversation.snapshot.value.sessionId
            }
            cleanup.addLast { dm.close() }
            val registration = dm.bindTo(voice.dialogue)
            cleanup.addLast { registration.unregister() }
            val initialized = engine.initialize(cfg)
            check(initialized.lifecycle == EngineLifecycle.INITIALIZED) { initialized.availability.issue ?: "Engine initialization failed" }
            bindGuideDismiss(bindings.travelGuide::dismiss)
            return AppVoiceSession(engine, voice.app, dm, output, telemetry, owner, ::release)
        } catch (error: Throwable) {
            release()
            throw error
        }
    }

    private fun createTelemetry(cfg: DemoConfig, owner: GatewayConnectionOwner, telemetryScope: CoroutineScope) =
        TelemetryClient(
            source = "button",
            warn = { message, cause -> android.util.Log.w("TelemetryClient", message, cause) },
            okHttp = OkHttpClient.Builder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .callTimeout(20, TimeUnit.SECONDS)
                .retryOnConnectionFailure(false)
                .build(),
            baseUrl = cfg.cloud.telemetry?.url ?: telemetryBaseUrl(cfg.cloud.gatewayUrl),
            deviceId = cfg.cloud.deviceId,
            // Diagnostic close-out must survive VoiceEngine.close() cancelling its own scope;
            // telemetryScope is explicitly cancelled after telemetry.close() in release().
            scope = telemetryScope,
            enabled = cfg.cloud.telemetry?.enabled ?: false,
            elapsedMs = android.os.SystemClock::elapsedRealtime,
            deviceModel = android.os.Build.MODEL,
            clock = { System.currentTimeMillis() + owner.clockOffsetMs() },
        )
    private fun telemetryBaseUrl(gatewayUrl: String): String =
        when {
            gatewayUrl.startsWith("ws://") ->
                "http://" + gatewayUrl.removePrefix("ws://").removeSuffix("/ws")
            else -> gatewayUrl.removeSuffix("/ws")
        }

}
