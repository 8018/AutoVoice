package com.autovoice.app

import android.content.Context
import com.autovoice.business.api.*
import com.autovoice.common.SpeechPosition
import com.autovoice.business.*
import com.autovoice.business.climate.ClimateContextSummary
import com.autovoice.common.GatewayConnectionOwner
import com.autovoice.common.telemetry.TelemetryClient
import com.autovoice.common.telemetry.engineTelemetry
import com.autovoice.common.api.TelemetryStages
import com.autovoice.tts.*
import com.autovoice.tts.android.PlaybackDriverPorts
import com.autovoice.tts.android.createPlaybackDriver
import com.autovoice.dm.VoiceBusinessService
import com.autovoice.business.ContextCoordinator
import com.autovoice.business.ContextualInput
import com.autovoice.dm.bindTo
import com.autovoice.dm.effect.EffectDispatcher
import com.autovoice.voicecore.DemoConfig
import com.autovoice.voiceengine.android.EnginePlatformPorts
import com.autovoice.voiceengine.android.VoiceEngineFactory
import com.autovoice.voiceengine.api.*
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import okhttp3.OkHttpClient

internal class AppVoiceAssembly(private val context: Context) : VoiceSessionFactory {
    override suspend fun create(request: SessionRequest, callbacks: SessionCallbacks): AppVoiceSession {
        // Old queues predate consent and have no authenticated owner. Never replay them.
        withContext(Dispatchers.IO) {
            File(context.filesDir, "telemetry-v2/telemetry-queue.ndjson").delete()
        }
        return SessionBuilder(request, callbacks).build()
    }

    private class Gateway(
        val owner: GatewayConnectionOwner,
        val telemetry: TelemetryClient,
        val bindings: ApplicationGatewayBindings,
    )

    private inner class SessionBuilder(
        private val request: SessionRequest,
        private val callbacks: SessionCallbacks,
    ) {
        private val cfg = request.cfg
        private val reporting = request.reporting
        private val vehicle = request.vehicle
        private val vehicleContext = request.vehicleContext
        private val navigationInput = request.navigationInput
        private val contexts = ContextCoordinator(listOf(
            BusinessContextProvider(navigationInput::capturedSummary),
            ClimateContextSummary.provider { vehicle.climateState },
        ))
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val cleanup = ArrayDeque<suspend () -> Unit>()
        private val wiring = VoiceSessionWiring()

        private suspend fun release() {
            wiring.close()
            withContext(NonCancellable) {
                while (cleanup.isNotEmpty()) {
                    runCatching { cleanup.removeLast().invoke() }.onFailure { android.util.Log.w("AppVoiceAssembly", "Release failed", it) }
                }
            }
        }

        suspend fun build(): AppVoiceSession {
            cleanup.addLast { scope.cancel() }
            try {
                val gateway = createGateway()
                val voice = createEngine(gateway)
                val output = createPlayback(gateway, voice)
                val dm = bindDialogue(gateway, voice, output)
                val initialized = voice.engine.initialize(cfg)
                check(initialized.lifecycle == EngineLifecycle.INITIALIZED) {
                    initialized.availability.issue ?: "Engine initialization failed"
                }
                callbacks.bindGuideDismiss(wiring::dismissGuide)
                return AppVoiceSession(voice.engine, voice.app, dm, output, gateway.telemetry, gateway.owner, ::release)
            } catch (error: Throwable) {
                release()
                throw error
            }
        }

        private fun createGateway(): Gateway {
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
            cleanup.addLast { telemetryScope.cancel() }
            val telemetry = createTelemetry(cfg, owner, telemetryScope, cloud)
            cloud?.telemetry = telemetry
            cleanup.addLast {
                if (cloud?.telemetry === telemetry) cloud.telemetry = null
                try {
                    telemetry.finishOpenRounds("engine_closed")
                } finally {
                    telemetry.close()
                }
            }
            val bindings = ApplicationGatewayBindings(owner, { guide ->
                wiring.dispatch {
                    callbacks.onGuideChanged(guide)
                    if (!guide.generating && guide.turnId.isNotBlank()) {
                        streamCompleted(guide.turnId, guide.error != null)
                    }
                }
            }, onLost = {
                wiring.dispatch {
                    contexts.reset()
                    navigationInput.connectionLost()
                    resetDialogue(null)
                }
            })
            cleanup.addLast { bindings.close() }
            return Gateway(owner, telemetry, bindings)
        }

        private fun createEngine(gateway: Gateway): EngineBindings {
            val voice = VoiceEngineFactory.create(context, EnginePlatformPorts(
                gateway.owner.recognitionLeases { sessionId ->
                    request.cloudSession?.gatewayReady()
                    gateway.telemetry.onSessionId(sessionId)
                },
                gateway.telemetry.engineTelemetry(), reporting, callbacks.sink, BuildConfig.DEBUG,
                onRenderSink = wiring::bindRenderSink,
                onReset = { wiring.dispatch { callbacks.onReset() } },
                onFollowUpUnavailable = { window -> wiring.dispatch { callbacks.onFollowUpUnavailable(window) } },
            ))
            cleanup.addLast { voice.engine.release() }
            return voice
        }

        private fun createPlayback(gateway: Gateway, voice: EngineBindings): TtsPlaybackOutput {
            val bindings = gateway.bindings
            val telemetry = gateway.telemetry
            val driver = createPlaybackDriver(
                PlaybackDriverPorts(context, scope, wiring,
                    { stage, level, payload -> wiring.dispatch { playbackEvent(stage, level, payload) } },
                    reporting.reporter("playback"), reporting.reporter("render_reference")))
            cleanup.addLast { driver.close() }
            val output = createTtsOutput(
                synthesizer = bindings.ttsSynthesizer, cacheDir = File(context.filesDir, "tts_cache"),
                driver = driver, scope = scope,
                isCurrentTurn = wiring::isCurrentTurn,
                isCurrentRealtime = { wiring.isActive && voice.app.isCurrentRealtimeOutput(it.generation) },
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
                onPlaybackStage = { identity, stage -> wiring.dispatch { playbackStage(identity.turnId, stage) } },
                onEmptyOutput = { turn -> wiring.dispatch { playbackEnded(turn) } },
            )
            bindings.travelGuide.onNarration = { turn, text -> wiring.dispatch { narrate(turn, text) } }
            return output
        }

        private fun bindDialogue(
            gateway: Gateway, voice: EngineBindings, output: TtsPlaybackOutput,
        ): VoiceBusinessService {
            val owner = gateway.owner
            val bindings = gateway.bindings
            val telemetry = gateway.telemetry
            val business = DefaultBusinessHandler(vehicle,
                onVehicleApplied = callbacks.onVehicleApplied,
                onConversationMode = { enabled ->
                    if (enabled) wiring.reset { callbacks.onConversationMode(true) }
                    else wiring.dispatch { callbacks.onConversationMode(false) }
                },
                onExitDialogue = {
                    wiring.dispatch {
                        exitDialogue()
                        callbacks.onDialogueExit()
                    }
                },
                onTravelGuideStarted = bindings::startTravelGuide)
            val tracedNavigationInput = object : AdoptedInputHandler {
                override fun capture(turnId: String, text: String?) = navigationInput.capture(turnId, text)
                override fun transcript(turnId: String, text: String) = navigationInput.transcript(turnId, text)
                override fun reply(turnId: String, text: String) = navigationInput.reply(turnId, text)
                override fun adopt(turn: AdoptedTurn): String? {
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
                    is DmEffect.PublishContext -> {
                        val domain = effect.contextPayload["domain"] as? String ?: "task"
                        owner.publishTaskContext(effect.key.originRecordId, effect.key.ver, domain, effect.contextPayload)
                    }
                    is DmEffect.CloseContext -> {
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
                    callbacks.onCommandAdmitted(turn)
                    bindings.travelGuide.confirmTurn(turn)
                },
                onCurrentTextFailure = { callbacks.onTextInputError("云端处理失败，请重试") },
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
                onRecognizedText = callbacks.onLocalRecognized,
                adoptedInput = adoptedInput,
                onInputZoneChanged = adoptedInput::endInteraction,
                onReplyText = callbacks.onReplyText,
                onDocumentReply = { documentTurnId, text, done ->
                    // First visible travel-guide / news streaming chunk is a first-feedback anchor.
                    if (documentTurnId.isNotBlank() && text.isNotBlank()) {
                        telemetry.recordFor(
                            documentTurnId, TelemetryStages.FIRST_FEEDBACK, "info",
                            mapOf("anchor" to "stream_chunk"),
                        )
                    }
                    callbacks.onDocumentReply(documentTurnId, text, done)
                },
                onCloudPending = callbacks.onCloudPending,
                onDialogueState = callbacks.onDialogueState,
                finishOpenRounds = telemetry::finishOpenRounds,
                endRound = telemetry::end,
                effectDispatcher = effectDispatcher,
            )
            cleanup.addLast { dm.close() }
            val ports = dm.taskPorts("navigation")
            cleanup.addLast { navigationInput.unbindTasks(ports) }
            navigationInput.bindTasks(ports)
            wiring.activate(VoiceSessionWiring.Handlers(
                playbackEvent = output::acceptPlaybackEvent,
                isCurrentTurn = dm.conversation::isCurrentRecord,
                playbackStage = dm::onPlaybackLifecycle,
                playbackEnded = { dm.conversation.onPlaybackEnded(it) },
                streamCompleted = dm::completeExternalStream,
                resetDialogue = dm::resetDialogue,
                exitDialogue = dm::exitCurrentDialogue,
                narrate = output::narrate,
                dismissGuide = bindings.travelGuide::dismiss,
            ))
            val registration = dm.bindTo(voice.dialogue)
            cleanup.addLast { registration.unregister() }
            return dm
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
