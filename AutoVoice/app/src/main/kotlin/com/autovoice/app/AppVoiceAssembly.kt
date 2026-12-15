package com.autovoice.app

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
import com.autovoice.voicebusiness.bindTo
import com.autovoice.voicebusiness.dialog.DialogueSnapshot
import com.autovoice.voicebusiness.navigation.AppDialogueManager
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

internal object AppVoiceAssembly {
    suspend fun create(
        cfg: DemoConfig,
        context: Context,
        reporting: ChannelComponentReporting,
        sink: DecisionSink,
        vehicle: MockVehicleState,
        scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        onVehicleApplied: () -> Unit = {},
        localNavigation: (String, String) -> String? = { _, _ -> null },
        onLocalRecognized: (String?) -> Unit = {},
        onReplyText: (String) -> Unit = {},
        onDocumentReply: (String, String, Boolean) -> Unit = { _, text, _ -> onReplyText(text) },
        dialogueManager: AppDialogueManager? = null,
        navigationInput: NavigationInputController? = null,
        onCloudPending: (Boolean) -> Unit = {},
        onConversationMode: (Boolean) -> Unit = {},
        onDialogueState: (DialogueSnapshot) -> Unit = {},
        onDialogueExit: () -> Unit = {},
        onTextInputError: (String) -> Unit = {},
        onGuideChanged: (TravelGuideSnapshot) -> Unit = {},
        onCommandAdmitted: (String) -> Unit = {},
        bindGuideDismiss: ((String) -> Unit) -> Unit = {},
        vehicleContext: VehicleContextProvider = PhoneVehicleContextProvider(context),
        onCaptureState: (CaptureState) -> Unit = {},
        onReset: () -> Unit = {},
        onFollowUpUnavailable: (MicrophoneRoute.FollowUp) -> Unit = {},
    ): AppVoiceSession {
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
                locationProvider = { vehicleContext.snapshot().position?.let { it.latitude to it.longitude } },
                navigationContextProvider = { dialogueManager?.navigationContext()?.toGatewayContext() },
                captureNavigation = navigationInput?.let { it::wireContext },
            )
            cleanup.addLast { owner.close() }
            val telemetryScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val telemetry = createTelemetry(cfg, owner, telemetryScope)
            cleanup.addLast {
                telemetry.finishOpenRounds("engine_closed")
                telemetry.close()
                telemetryScope.cancel()
            }
            val bindings = ApplicationGatewayBindings(owner, onGuideChanged,
                onNavigationContextMissing = { dialogueManager?.onContextMissing(it) },
                onSessionRecovery = { _, _ -> dialogueManager?.onTransportReady() },
                onLost = {
                    navigationInput?.connectionLost()
                    dialogueManager?.onTransportDisconnected()
                },
            )
            cleanup.addLast { bindings.close() }
            val render = AtomicReference<RenderReferenceSink?>()
            val voice = VoiceEngineFactory.create(context, EnginePlatformPorts(
                owner, telemetry, reporting, sink, BuildConfig.DEBUG, render::set,
                onCaptureState, onReset, onFollowUpUnavailable,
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
            val dmRef = AtomicReference<VoiceBusinessService?>()
            val output = createTtsOutput(
                synthesizer = bindings.ttsSynthesizer, cacheDir = File(context.filesDir, "tts_cache"),
                driver = driver, scope = scope,
                isCurrentTurn = { dmRef.get()?.conversation?.isCurrentTurn(it) == true },
                isCurrentRealtime = { voice.app.isCurrentRealtimeOutput(it.generation) },
                events = TtsEventSink { stage, level, payload ->
                    telemetry.recordFor(payload["turnId"] as? String ?: "", stage, level, payload - "turnId")
                },
                onPlaybackStage = { identity, stage -> dmRef.get()?.onPlaybackLifecycle(identity.turnId, stage) },
                onEmptyOutput = { id -> dmRef.get()?.conversation?.onPlaybackEnded(id) },
            )
            outputRef.set(output)
            val business = DefaultBusinessHandler(vehicle, dialogueManager?.navigationExecutor,
                onVehicleApplied = onVehicleApplied, onConversationMode = onConversationMode,
                onExitDialogue = {
                    dmRef.get()?.exitCurrentDialogue()
                    onDialogueExit()
                },
                onTravelGuideStarted = bindings::startTravelGuide)
            val dm = VoiceBusinessService(
                news = bindings.news,
                tts = output, business = business, scope = scope, engine = voice.dialogue,
                onTurnAdmitted = { turn ->
                    onCommandAdmitted(turn)
                    bindings.travelGuide.confirmTurn(turn)
                },
                onCurrentTextFailure = { onTextInputError("云端处理失败，请重试") },
                onExecution = { turnId, intent, result ->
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
                localNavigation = localNavigation,
                adoptedInput = navigationInput,
                onReplyText = onReplyText,
                onDocumentReply = onDocumentReply,
                onCloudPending = onCloudPending,
                onDialogueState = onDialogueState,
                finishOpenRounds = telemetry::finishOpenRounds,
                endRound = telemetry::end,
            )
            dmRef.set(dm)
            cleanup.addLast { dm.close() }
            val registration = dm.bindTo(voice.dialogue)
            cleanup.addLast { registration.unregister() }
            val initialized = engine.initialize(cfg)
            check(initialized.lifecycle == EngineLifecycle.INITIALIZED) { initialized.availability.issue ?: "Engine initialization failed" }
            bindGuideDismiss(bindings.travelGuide::dismiss)
            dialogueManager?.navigationExecutor?.recordStage = { id, stage ->
                telemetry.recordFor(id, stage, "info", emptyMap())
            }
            dialogueManager?.bindNavigationContextSender(bindings::sendNavigationSelectionStart)
            dialogueManager?.bindUiActions(business, dm::dismissFollowUp)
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
