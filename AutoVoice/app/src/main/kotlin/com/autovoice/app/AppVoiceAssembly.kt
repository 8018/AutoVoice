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
        // Old queues predate consent and have no authenticated owner. Never replay them.
        withContext(Dispatchers.IO) {
            File(context.filesDir, "telemetry-v2/telemetry-queue.ndjson").delete()
        }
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
            val cloud = request.cloudSession
            val invited = cloud?.takeIf { it.invite != null }
            val owner = GatewayConnectionOwner(cfg.cloud, scope, newsEnabled = BuildConfig.NEWS_STREAM,
                ticketProvider = invited?.let { it::ticket },
                onAccessError = { cloud?.error(it) },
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
            val telemetry = createTelemetry(cfg, owner, telemetryScope, cloud)
            cloud?.telemetry = telemetry
            cleanup.addLast {
                cloud?.telemetry = null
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
                    val eventTurnId = payload["turnId"] as? String ?: ""
                    telemetry.recordFor(eventTurnId, stage, level, payload - "turnId")
                    // First audible output is a first-feedback anchor (first per turn is kept by TelemetryClient).
                    if (stage == TelemetryStages.TTS_PLAY_START && eventTurnId.isNotBlank()) {
                        if (eventTurnId.startsWith("chat:")) {
                            android.util.Log.i("RealtimeChat", "playback_start owner=$eventTurnId")
                        }
                        telemetry.recordFor(
                            eventTurnId, TelemetryStages.FIRST_FEEDBACK, "info",
                            mapOf("anchor" to "tts_play_start", "turnId" to eventTurnId),
                        )
                    }
                },
                onPlaybackStage = { identity, stage -> dmRef.get()?.onPlaybackLifecycle(identity.turnId, stage) },
                onEmptyOutput = { id -> dmRef.get()?.conversation?.onPlaybackEnded(id) },
            )
            outputRef.set(output)
            bindings.travelGuide.onNarration = output::narrate
            val business = DefaultBusinessHandler(vehicle,
                onVehicleApplied = onVehicleApplied,
                onConversationMode = { enabled ->
                    if (enabled) dmRef.get()?.resetDialogue { onConversationMode(true) }
                    else onConversationMode(false)
                },
                onExitDialogue = {
                    dmRef.get()?.exitCurrentDialogue()
                    onDialogueExit()
                },
                onTravelGuideStarted = bindings::startTravelGuide)
            val tracedNavigationInput = object : com.autovoice.business.AdoptedInputHandler {
                override fun capture(turnId: String, text: String?) = navigationInput.capture(turnId, text)
                override fun transcript(turnId: String, text: String) = navigationInput.transcript(turnId, text)
                override fun reply(turnId: String, text: String) = navigationInput.reply(turnId, text)
                override fun adopt(turn: com.autovoice.business.AdoptedTurn): String? {
                    val response = navigationInput.adopt(turn)
                    if (!response.isNullOrBlank() && turn.turnId.isNotBlank()) {
                        telemetry.recordFor(
                            turn.turnId,
                            TelemetryStages.NAVIGATION_RESULT,
                            "info",
                            mapOf("domain" to "navigation", "result" to "adopted"),
                        )
                    }
                    return response
                }
            }
            val adoptedInput = ContextualInput(tracedNavigationInput, contexts)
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
                    val applied = result.status == BusinessResult.Status.APPLIED
                    if (applied) contexts.applied(turnId, intent.domain)
                    val operation = OperationId.from(intent)?.id ?: intent.intent
                    telemetry.recordFor(
                        turnId,
                        TelemetryStages.EXECUTE,
                        "info",
                        mapOf(
                            "intent" to "${intent.domain}/${intent.intent}",
                            "domain" to intent.domain,
                            "operationId" to operation,
                            "result" to result.status.name.lowercase(),
                            "speakText" to (result.speakText ?: ""),
                        ),
                    )
                    if (applied) {
                        telemetry.recordFor(
                            turnId, TelemetryStages.FIRST_FEEDBACK, "info",
                            mapOf(
                                "anchor" to "execute_applied", "turnId" to turnId,
                                "domain" to intent.domain, "operationId" to operation,
                            ),
                        )
                    }
                },
                onExecutionFailure = { turnId ->
                    telemetry.recordFor(turnId, TelemetryStages.EXECUTE, "warn", mapOf("result" to "failed"))
                },
                onRecognizedText = onLocalRecognized,
                adoptedInput = adoptedInput,
                onInputZoneChanged = adoptedInput::endInteraction,
                onReplyText = onReplyText,
                onDocumentReply = { documentTurnId, text, done ->
                    // First visible travel-guide / news streaming chunk is a first-feedback anchor.
                    if (documentTurnId.isNotBlank() && text.isNotBlank()) {
                        telemetry.recordFor(
                            documentTurnId, TelemetryStages.FIRST_FEEDBACK, "info",
                            mapOf("anchor" to "stream_chunk"),
                        )
                    }
                    onDocumentReply(documentTurnId, text, done)
                },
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

    private fun createTelemetry(cfg: DemoConfig, owner: GatewayConnectionOwner, telemetryScope: CoroutineScope, cloud: CloudSession?): TelemetryClient {
        val warn: (String, Throwable?) -> Unit = { message, cause -> android.util.Log.w("TelemetryClient", message, cause) }
        val token = cfg.cloud.telemetry?.accessToken?.takeIf { it.isNotBlank() }
            ?: BuildConfig.TELEMETRY_ACCESS_TOKEN.takeIf { it.isNotBlank() }
        return TelemetryClient(
            source = "button",
            warn = warn,
            okHttp = OkHttpClient.Builder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .callTimeout(20, TimeUnit.SECONDS)
                .followRedirects(false).followSslRedirects(false)
                .retryOnConnectionFailure(false)
                .apply { telemetryTokenInterceptor(token)?.let(::addInterceptor) }
                .build(),
            // An explicit telemetry.url always wins over derivation from the gateway URL.
            baseUrl = cfg.cloud.telemetry?.url?.takeIf { it.isNotBlank() } ?: telemetryBaseUrl(cfg.cloud.gatewayUrl),
            deviceId = cfg.cloud.deviceId,
            // Diagnostic close-out must survive VoiceEngine.close() cancelling its own scope;
            // telemetryScope is explicitly cancelled after telemetry.close() in release().
            scope = telemetryScope,
            enabled = cfg.cloud.enabled && cloud != null && cfg.cloud.telemetry?.enabled == true,
            diagnosticConsent = { cloud?.diagnostic == true },
            audioConsent = { cloud?.audio == true },
            uploadHeaders = cloud?.takeIf { it.invite != null }?.let { it::headers },
            elapsedMs = android.os.SystemClock::elapsedRealtime,
            deviceModel = android.os.Build.MODEL,
            clock = { System.currentTimeMillis() + owner.clockOffsetMs() },
            appFlavor = BuildConfig.FLAVOR,
            appVersion = BuildConfig.VERSION_NAME,
            configVersion = telemetryConfigVersion(cfg),
            networkType = { telemetryNetworkType(context) },
        )
    }
}

/**
 * OkHttp interceptor that attaches the Telemetry 2.0 ingest token. Header only: the token is
 * never logged, and a blank token simply returns null (no interceptor is installed).
 */
internal fun telemetryTokenInterceptor(token: String?): okhttp3.Interceptor? =
    token?.takeIf { it.isNotBlank() }?.let { value ->
        okhttp3.Interceptor { chain ->
            chain.proceed(
                chain.request().newBuilder()
                    .header("X-Telemetry-Token", value)
                    .build(),
            )
        }
    }

/**
 * HTTP(S) base for telemetry derived from the gateway WebSocket URL. `ws://` → `http://`,
 * `wss://` → `https://`, a trailing `/ws` is removed, and any path prefix is preserved.
 */
internal fun telemetryBaseUrl(gatewayUrl: String): String {
    val trimmed = gatewayUrl.trim()
    val mapped = when {
        trimmed.startsWith("wss://", ignoreCase = true) -> "https://" + trimmed.substring("wss://".length)
        trimmed.startsWith("ws://", ignoreCase = true) -> "http://" + trimmed.substring("ws://".length)
        else -> trimmed
    }
    var base = mapped.trimEnd('/')
    if (base.endsWith("/ws", ignoreCase = true)) base = base.dropLast(3).trimEnd('/')
    return base
}

/** Stable config fingerprint for the v2 `configVersion` dimension (gateway + config shape). */
private fun telemetryConfigVersion(cfg: DemoConfig): String {
    val seed = listOf(
        cfg.cloud.gatewayUrl, cfg.mode, cfg.frontend, cfg.local.asr, cfg.local.nlu,
        BuildConfig.FLAVOR, BuildConfig.ONLINE_CONFIG_ASSET,
    ).joinToString("|")
    val digest = java.security.MessageDigest.getInstance("SHA-256").digest(seed.toByteArray(Charsets.UTF_8))
    return "cfg-" + digest.take(6).joinToString("") { "%02x".format(it.toInt() and 0xff) }
}

/** Best-effort current network dimension; never throws into the telemetry path. */
private fun telemetryNetworkType(context: Context): String = runCatching {
    val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
        ?: return@runCatching "unknown"
    val network = manager.activeNetwork ?: return@runCatching "offline"
    val capabilities = manager.getNetworkCapabilities(network) ?: return@runCatching "unknown"
    when {
        capabilities.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
        capabilities.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
        capabilities.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET) -> "wifi"
        else -> "unknown"
    }
}.getOrDefault("unknown")
