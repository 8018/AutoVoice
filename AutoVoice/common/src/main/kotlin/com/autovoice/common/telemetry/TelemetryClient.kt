package com.autovoice.common.telemetry

import com.autovoice.common.api.TelemetryStages

import com.autovoice.common.invite.UploadHeaders
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient

/**
 * 链路数据上报客户端（数据平台一期 + Telemetry 2.0）：
 * 事件包按"轮"聚合——[begin] 开启一轮（携带 utteranceId 与真实 entryType），[record] 追加事件，
 * [end] 批量 POST /api/telemetry/round 并同时发送 v2 envelope 到 /api/v2/telemetry/ingest；
 * [uploadAudio] 单独 POST VAD 后 PCM（multipart）。失败静默（Log.w，绝不抛）；enabled=false 时
 * 全部 no-op（装配方在 telemetry 未配置时传 false，避免处处判空）。
 *
 * v2 envelope 的每个事件带确定性 eventUid（`turnId:client:seq`）、span/phase、双时钟
 * （eventEpochMs / deviceMonoMs）、result/reason/domain/operationId 与完整 payload。v1 模型与
 * 端点保持原样（仅追加 entryType 等字段）。
 *
 * [recordFor]（T7 评审 C1）：显式 utteranceId 通道——异步回调（MediaPlayer /
 * UtteranceProgressListener）晚于 [end] 收包的事件无法进当前轮，且可能被并进下一轮；
 * 它按调用方快照的 utteranceId 归属：轮未关闭且匹配 → 进 round events 随 [end] 一并
 * POST；轮已关闭 / 跨轮 → 直接异步 POST 单事件到 /api/telemetry/events，并补发 v2
 * envelope（迟到事件同样进入 v2）。
 *
 * 统一遥测身份（AC-OBS-1）：每个事件携带 `sessionId + recordId + seq`。`recordId` 即本轮
 * 身份（与历史 `utteranceId` 同值）；`seq` 是每轮本地单调序号，从 0 开始按事件进入客户端的
 * 顺序分配（不是按墙钟时间戳），`end` 的 `turn_finished` 与关闭后迟到的 `recordFor` 事件
 * 继续沿用同一序号。身份字段同时写入事件顶层与 `payload` 内，服务端可按 `seq` 稳定排序，
 * 不再依赖端云时钟偏移后的 `tsMs`。
 *
 * 线程安全：begin/record/recordFor/end 由多个协程调用，内部 @Synchronized 串行；
 * 收包后仅向有界上传器入队，不在调用线程做 HTTP。JSON 上传保持入队顺序。
 */
class TelemetryClient(
    okHttp: OkHttpClient,
    baseUrl: String,
    private val deviceId: String?,
    scope: CoroutineScope,
    private val source: String,
    warn: (String, Throwable?) -> Unit = { _, _ -> },
    private val enabled: Boolean = true,
    /**
     * 打戳时钟（时钟同步）：默认设备墙钟；装配方可注入 `{ 设备时间 + 网关握手估算的时钟偏移 }`
     * 把事件时间戳统一换算为服务器时钟（ready.serverTime 协议）。
     */
    private val clock: () -> Long = System::currentTimeMillis,
    private val elapsedMs: (() -> Long)? = null,
    private val deviceModel: String? = null,
    /** Telemetry 2.0: `open` / `iflytek`; unknown values normalise to `unknown`. */
    private val appFlavor: String? = null,
    private val appVersion: String? = null,
    private val configVersion: String? = null,
    /** Telemetry 2.0 network dimension provider (wifi / cellular / offline / ...); never throws out. */
    private val networkType: (() -> String?)? = null,
    /** Emit the v2 envelope alongside the legacy v1 endpoints (default true). */
    private val v2Enabled: Boolean = true,
    /** Restart-safe pending-envelope ring; null keeps the same accounting in memory only. */
    private val diskBuffer: RingDiskBuffer? = null,
    /** Periodic health-only heartbeat when the buffer is empty; 0 disables. */
    private val heartbeatIntervalMs: Long = DEFAULT_HEARTBEAT_INTERVAL_MS,
    private val diagnosticConsent: () -> Boolean = { false },
    private val audioConsent: () -> Boolean = { false },
    uploadHeaders: (suspend (String, String) -> UploadHeaders)? = null,
) {
    private fun permitted() = enabled && diagnosticConsent()
    @Volatile private var generation = 0L
    private val newUploader = {
        val epoch = generation
        TelemetryUploadDispatcher(
            scope, TelemetryTransport.create(okHttp, baseUrl, uploadHeaders) { audio ->
                epoch == generation && permitted() && (!audio || audioConsent())
            }, warn = warn, buffer = diskBuffer.takeIf { uploadHeaders == null },
        )
    }
    private var currentUploader: TelemetryUploadDispatcher? = null
    private val uploader: TelemetryUploadDispatcher?
        get() = if (!permitted() || closed) null else currentUploader ?: newUploader().also { currentUploader = it }

    init {
        // Invitation uploads never restore a queue from another login or origin.
        if (!permitted() || uploadHeaders != null) diskBuffer?.clear()
        else if (diskBuffer != null) currentUploader = newUploader()
    }

    @Synchronized
    fun revokeConsent() {
        generation++
        currentUploader?.revoke()
        currentUploader = null
        rounds.clear()
        lastSeq.clear()
        recordSessions.clear()
        recordEntryTypes.clear()
        firstFeedbackTurns.clear()
        spanStarts.clear()
        activeUtteranceId = ""
        sessionId = ""
    }

    /** barge-in 允许旧轮候选与新轮重叠，因此 telemetry 也按 utteranceId 并发持有。 */
    private val rounds = LinkedHashMap<String, CurrentRound>()
    private var activeUtteranceId: String = ""
    private var sessionId: String = ""
    private var closed = false
    /**
     * 每轮最后分配的 seq。轮关闭后仍保留（有界），使异步迟到事件继续同一序号而不是从 0
     * 重新开始；[begin] 同一个 recordId 时重置。LRU 上限防止长期运行无界增长。
     */
    private val lastSeq = LinkedHashMap<String, Long>()
    /** 每轮开启时的会话快照，供关闭后的迟到事件保持与轮一致的 sessionId。 */
    private val recordSessions = LinkedHashMap<String, String>()
    /** 每轮开启时的真实入口类型，供迟到事件与 turn_finished 保持同一 entryType。 */
    private val recordEntryTypes = LinkedHashMap<String, String>()
    /** 每轮只保留一个 first_feedback 锚点（去重）。 */
    private val firstFeedbackTurns = LinkedHashSet<String>()
    /** 打开中的 span（key = turnId|spanId）→ start epoch ms，用于无 payload.durationMs 的 span 差值。 */
    private val spanStarts = LinkedHashMap<String, Long>()

    private val heartbeatJob: Job? = if (enabled && v2Enabled && heartbeatIntervalMs > 0L) {
        scope.launch(Dispatchers.IO) {
            while (isActive) {
                delay(heartbeatIntervalMs)
                if (closed) break
                heartbeat()
            }
        }
    } else {
        null
    }

    @Synchronized
    fun onSessionId(id: String) {
        if (!permitted() || closed) return
        sessionId = id
    }

    /**
     * 开启一轮新话语的事件包；同 utteranceId 的 [end] 才会收包。
     * [entryType] 为真实入口类型（wake / button / followup / text / realtime / unknown），
     * 省略时回落构造时的 legacy `source`。
     */
    @Synchronized
    fun begin(utteranceId: String, entryType: String = source) {
        if (!permitted() || closed) return
        if (utteranceId.isBlank()) return
        if (rounds.size >= MAX_OPEN_ROUNDS && utteranceId !in rounds) {
            end(rounds.keys.first(), "capacity_evicted")
        }
        lastSeq.remove(utteranceId)
        remember(recordSessions, utteranceId, sessionId)
        val normalizedEntryType = TelemetrySchemaV2.normalizeEntryType(entryType)
        remember(recordEntryTypes, utteranceId, normalizedEntryType)
        rounds[utteranceId] = CurrentRound(
            utteranceId, sessionId, clock(), normalizedEntryType, mutableListOf(),
        )
        activeUtteranceId = utteranceId
    }

    /** 追加一条事件到当前轮（未 [begin] 时丢弃，防御）。 */
    @Synchronized
    fun record(stage: String, level: String, payload: Map<String, Any?>) {
        if (!permitted() || closed) return
        val round = rounds[activeUtteranceId] ?: return
        if (!claimFirstFeedback(stage, round.utteranceId)) return
        round.events.add(
            buildEvent(stage, level, payload, round.utteranceId, round.sessionId, nextSeq(round.utteranceId), round.entryType),
        )
    }

    /**
     * 追加一条事件到指定 utteranceId（T7 评审 C1）：当前轮未关闭且 utteranceId 匹配 →
     * 进 round events（随 [end] 一并 POST）；轮已关闭或 utteranceId 不匹配（跨轮迟到事件，
     * 如播放完成/失败的异步回调晚于 end()）→ 直接异步 POST 单事件到 /api/telemetry/events，
     * 服务端按 utterance_id 汇合到已有 round（Task 3 /events 端点，不新建轮），同时发送
     * 对应 v2 envelope。
     *
     * 两种情况都继续使用该轮的 sessionId 与递增 seq，保证迟到事件仍能归位排序。
     */
    @Synchronized
    fun recordFor(utteranceId: String, stage: String, level: String, payload: Map<String, Any?>) {
        if (!permitted() || closed) return
        val round = rounds[utteranceId]
        if (round != null) {
            if (!claimFirstFeedback(stage, utteranceId)) return
            round.events.add(
                buildEvent(stage, level, payload, round.utteranceId, round.sessionId, nextSeq(round.utteranceId), round.entryType),
            )
            return
        }
        // 轮已关闭/跨轮：单事件直传（events 数组与 round 事件同构）
        val capturedSession = recordSessions[utteranceId] ?: sessionId
        remember(recordSessions, utteranceId, capturedSession)
        if (!claimFirstFeedback(stage, utteranceId)) return
        val entryType = recordEntryTypes[utteranceId]
            ?: TelemetrySchemaV2.normalizeEntryType(if (utteranceId.startsWith("chat:")) "realtime" else null)
        val recorded = buildEvent(stage, level, payload, utteranceId, capturedSession, nextSeq(utteranceId), entryType)
        uploader?.postEvents(TelemetryEventBatch(utteranceId, listOf(recorded.v1), capturedSession, utteranceId))
        if (v2Enabled) uploader?.postEnvelope(envelope(listOf(recorded.v2)), turn = false)
    }

    /**
     * 兼容旧装配的导航操作记录器：不携带 turnId，v2 事件作为系统级 raw event
     * （turnId=null）上报；v2 关闭时保持旧 v1 `source=navigation` round。
     */
    @Synchronized
    fun navigationOperationRecorder(): ((String, String, String, Long) -> Unit)? =
        navigationRecorderInternal(null)

    /**
     * 导航操作记录器，创建时（即操作开始/规划时）快照触发该操作的 turnId，并在结束时
     * 随 v2 `navigation_operation` 事件上报（domain=navigation, operationId=operation）。
     */
    @Synchronized
    fun navigationOperationRecorder(turnIdProvider: () -> String?): ((String, String, String, Long) -> Unit)? =
        navigationRecorderInternal(turnIdProvider)

    /** 直接记录一次导航操作；[turnId] 为空时作为系统级事件（不污染轮次事实）。 */
    @Synchronized
    fun recordNavigationOperation(
        turnId: String?,
        operationUid: String,
        operation: String,
        outcome: String,
        durationMs: Long,
        sessionId: String? = null,
    ) {
        if (!permitted() || closed) return
        val captured = sessionId ?: this.sessionId
        recordNavigationLocked(
            turnId?.takeIf { it.isNotBlank() }, operationUid, operation, outcome, durationMs,
            captured, clock() - durationMs,
        )
    }

    private fun navigationRecorderInternal(turnIdProvider: (() -> String?)?): ((String, String, String, Long) -> Unit)? {
        if (!permitted() || closed) return null
        val epoch = generation
        val session = sessionId
        val start = clock()
        val triggerTurnId = runCatching { turnIdProvider?.invoke() }.getOrNull()?.takeIf { it.isNotBlank() }
        return { id, operation, outcome, elapsed ->
            synchronized(this) {
                if (!closed && epoch == generation && permitted()) {
                    recordNavigationLocked(triggerTurnId, id, operation, outcome, elapsed, session, start)
                }
            }
        }
    }

    private fun recordNavigationLocked(
        triggerTurnId: String?,
        id: String,
        operation: String,
        outcome: String,
        elapsed: Long,
        session: String,
        startMs: Long,
    ) {
        val level = if (outcome == "succeeded" || outcome == "accepted" || outcome == "handed_off") "info" else "warn"
        if (!v2Enabled) {
            // Legacy v1 navigation round (unchanged wire shape / fake round id only for v1).
            val terminal = buildEvent(
                TelemetryStages.NAVIGATION_OPERATION, level,
                mapOf("operation" to operation, "result" to outcome, "durationMs" to elapsed),
                id, session, 0L, TelemetrySchemaV2.normalizeEntryType(null),
            ).v1
            uploader?.postRound(
                TelemetryRoundPayload(
                    utteranceId = id, sessionId = session, deviceId = deviceId.orEmpty(),
                    source = "navigation", startMs = startMs, endMs = terminal.tsMs, events = listOf(terminal),
                    recordId = id,
                ),
            )
            return
        }
        val now = clock()
        val payload = mapOf(
            "operation" to operation, "result" to outcome, "durationMs" to elapsed, "operationUid" to id,
        )
        val navigationEvent = TelemetryEventV2(
            eventUid = "$id:client:0",
            turnId = triggerTurnId,
            sessionId = session,
            emitter = "client",
            stage = TelemetryStages.NAVIGATION_OPERATION,
            phase = "point",
            eventEpochMs = now,
            deviceMonoMs = elapsedMs?.invoke(),
            durationMs = elapsed,
            level = level,
            result = outcome,
            reason = null,
            domain = "navigation",
            operationId = operation,
            payload = payload,
        )
        val events = mutableListOf(navigationEvent)
        if (triggerTurnId != null && operation in NAVIGATION_START_OPERATIONS &&
            outcome in NAVIGATION_SUCCESS_OUTCOMES && claimFirstFeedback(TelemetryStages.FIRST_FEEDBACK, triggerTurnId)
        ) {
            events.add(
                firstFeedbackEvent(triggerTurnId, session, "navigation_start", now, operation),
            )
        }
        uploader?.postEnvelope(envelope(events), turn = false)
    }

    /** 收包并 POST /api/telemetry/round（异步；utteranceId 与 begin 不一致时不收）。 */
    @Synchronized
    fun end(utteranceId: String, reason: String? = null) {
        if (!permitted() || closed) return
        val round = rounds.remove(utteranceId) ?: return
        if (reason != null) {
            round.events.add(
                buildEvent(
                    TelemetryStages.TURN_FINISHED, "info", mapOf("reason" to reason),
                    round.utteranceId, round.sessionId, nextSeq(round.utteranceId), round.entryType,
                ),
            )
        }
        if (activeUtteranceId == utteranceId) {
            activeUtteranceId = rounds.keys.lastOrNull().orEmpty()
        }
        val endMs = clock()
        uploader?.postRound(
            TelemetryRoundPayload(
                utteranceId = round.utteranceId,
                sessionId = round.sessionId,
                deviceId = deviceId ?: "",
                // Real per-round entry type also drives the legacy v1 source field.
                source = round.entryType,
                startMs = round.startMs,
                endMs = endMs,
                events = round.events.map { it.v1 },
                recordId = round.utteranceId,
            ),
        )
        if (v2Enabled && round.events.isNotEmpty()) {
            uploader?.postEnvelope(envelope(round.events.map { it.v2 }), turn = true)
        }
    }

    @Synchronized
    fun finishOpenRounds(reason: String) {
        if (!permitted() || closed) return
        rounds.keys.toList().forEach { end(it, reason) }
    }

    /** Health-only v2 envelope (no events) so the server still sees complete counters when idle. */
    @Synchronized
    fun heartbeat() {
        if (!permitted() || closed || !v2Enabled) return
        uploader?.postEnvelope(envelope(emptyList()), turn = false)
    }

    /** No new uploads after close; queued telemetry is allowed to finish independently of VoiceEngine. */
    @Synchronized
    fun close() {
        if (closed) return
        finishOpenRounds("client_closed")
        closed = true
        rounds.clear()
        activeUtteranceId = ""
        heartbeatJob?.cancel()
        if (permitted()) currentUploader?.close() else revokeConsent()
    }

    /** 单独上传 VAD 后 PCM（multipart：utteranceId + deviceId + <id>.pcm，异步）。 */
    @Synchronized
    fun uploadAudio(utteranceId: String, pcm: ByteArray) {
        if (!permitted() || closed) return
        if (!audioConsent()) return
        uploader?.postAudio(utteranceId, deviceId, pcm)
    }

    /** Next per-record sequence; 0 on the first event of a round and never reused after close. */
    private fun nextSeq(recordId: String): Long {
        val next = (lastSeq.remove(recordId) ?: -1L) + 1L
        lastSeq[recordId] = next
        if (lastSeq.size > MAX_TRACKED_RECORDS) lastSeq.remove(lastSeq.keys.first())
        return next
    }

    private fun <T> remember(map: LinkedHashMap<String, T>, key: String, value: T) {
        map.remove(key)
        map[key] = value
        if (map.size > MAX_TRACKED_RECORDS) map.remove(map.keys.first())
    }

    /** Only the first `first_feedback` per turn is kept; returns false when it is a duplicate. */
    private fun claimFirstFeedback(stage: String, turnId: String): Boolean {
        if (stage != TelemetryStages.FIRST_FEEDBACK || turnId.isBlank()) return true
        if (turnId in firstFeedbackTurns) return false
        firstFeedbackTurns.add(turnId)
        if (firstFeedbackTurns.size > MAX_TRACKED_RECORDS) firstFeedbackTurns.remove(firstFeedbackTurns.first())
        return true
    }

    /** Capture immutable values before the upload leaves the caller's thread. */
    private fun buildEvent(
        stage: String,
        level: String,
        payload: Map<String, Any?>,
        recordId: String,
        eventSessionId: String,
        seq: Long,
        entryType: String,
    ): RecordedEvent {
        val epoch = clock()
        val mono = elapsedMs?.invoke()
        val enriched = payload.toMutableMap().apply {
            // Identity is mirrored inside payload for the existing telemetry UI/aggregates and
            // for consumers that only read the free-form payload map. Top-level fields are
            // authoritative when both exist.
            put("sessionId", eventSessionId)
            put("recordId", recordId)
            put("seq", seq)
            if (mono != null) put("deviceElapsedMs", mono)
            if (stage == TelemetryStages.UTTERANCE_START) {
                deviceModel?.let { put("deviceModel", it) }
                TelemetrySchemaV2.normalizeFlavor(appFlavor).takeIf { it != "unknown" }?.let { put("appFlavor", it) }
                appVersion?.takeIf { it.isNotBlank() }?.let { put("appVersion", it) }
                configVersion?.takeIf { it.isNotBlank() }?.let { put("configVersion", it) }
            }
            if (stage == TelemetryStages.UTTERANCE_START || stage == TelemetryStages.TURN_FINISHED) {
                put("entryType", entryType)
                put("entry_type", entryType)
            }
            if (stage == TelemetryStages.TTS_PLAY_INTERRUPTED) {
                val preset = (payload["bargeInType"] as? String)
                    ?.takeIf { it == "user_barge_in" || it == "system_preempted" }
                put("bargeInType", preset ?: bargeInTypeFromReason(payload["reason"]) ?: "system_preempted")
            }
        }
        val v1 = TelemetryEventPayload(stage, epoch, level, enriched, eventSessionId, recordId, seq)
        val v2 = toV2Event(v1, recordId, mono)
        return RecordedEvent(v1, v2)
    }

    private fun bargeInTypeFromReason(reason: Any?): String? {
        val value = (reason as? String)?.lowercase() ?: return null
        return if (value == "new_turn" || value.contains("user_barge") || value.contains("barge_in")) {
            "user_barge_in"
        } else {
            "system_preempted"
        }
    }

    private fun toV2Event(event: TelemetryEventPayload, recordId: String, mono: Long?): TelemetryEventV2 {
        val payload = event.payload
        val stage = event.stage
        val definition = TelemetrySchemaV2.STAGE_BY_ID[stage]
        val phase = when {
            // Legacy `vad` is the post-utterance (EOU) anchor point, represented as an end.
            stage == TelemetryStages.VAD -> "end"
            definition?.kind == "span_start" -> "start"
            definition?.kind == "span_end" -> "end"
            else -> "point"
        }
        val isSpan = definition?.kind == "span_start" || definition?.kind == "span_end"
        val spanId = if (isSpan) "$recordId:${spanGroup(stage)}" else null
        var duration = payloadLong(payload, "durationMs") ?: payloadLong(payload, "duration_ms")
        if (spanId != null) {
            val key = "$recordId|$spanId"
            when (phase) {
                "start" -> remember(spanStarts, key, event.tsMs)
                "end" -> {
                    val started = spanStarts.remove(key)
                    if (duration == null && started != null) {
                        duration = (event.tsMs - started).coerceAtLeast(0L)
                    }
                }
            }
        }
        return TelemetryEventV2(
            eventUid = "$recordId:client:${event.seq ?: 0L}",
            turnId = recordId.takeIf { it.isNotBlank() },
            sessionId = event.sessionId.orEmpty(),
            spanId = spanId,
            parentSpanId = null,
            emitter = "client",
            stage = stage,
            phase = phase,
            eventEpochMs = event.tsMs,
            deviceMonoMs = mono,
            durationMs = duration,
            level = event.level,
            result = stringValue(payload["result"])
                ?: stringValue(payload["event"])
                ?: stringValue(payload["outcome"]),
            reason = stringValue(payload["reason"]),
            domain = inferDomain(payload, stage),
            operationId = operationId(payload, stage),
            payload = payload,
        )
    }

    private fun spanGroup(stage: String): String = when (stage) {
        "vad_start", "vad_end" -> "vad"
        "tts_synth_request", "tts_synth_ok", "tts_synth_failed" -> "tts_synth"
        "tts_play_start", "tts_play_interrupted", "tts_play_end" -> "tts_play"
        else -> stage.removeSuffix("_start").removeSuffix("_end")
    }

    private fun inferDomain(payload: Map<String, Any?>, stage: String): String? {
        canonicalDomain(stringValue(payload["domain"]))?.let { return it }
        stringValue(payload["intent"])?.let { intent ->
            val trimmed = intent.trim().removePrefix("/")
            val prefix = if (trimmed.contains('/')) trimmed.substringBefore('/') else trimmed
            canonicalDomain(prefix)?.let { return it }
        }
        return when (stage) {
            TelemetryStages.NAVIGATION_OPERATION, TelemetryStages.NAVIGATION_RESULT,
            TelemetryStages.NAVIGATION_HANDSHAKE -> "navigation"
            TelemetryStages.TRAVEL_GUIDE_CHUNK -> "travel_guide"
            TelemetryStages.NEWS_CHUNK -> "news"
            TelemetryStages.SAFETY_BLOCK -> "safety"
            TelemetryStages.SKILL_CALL -> "skill"
            TelemetryStages.REALTIME_CONNECT, TelemetryStages.REALTIME_RECONNECT,
            TelemetryStages.REALTIME_STALE_GENERATION -> "realtime"
            else -> null
        }
    }

    private fun canonicalDomain(raw: String?): String? {
        val value = raw?.trim()?.lowercase()?.takeIf { it.isNotEmpty() && it != "unknown" } ?: return null
        return when {
            value.startsWith("navigation") -> "navigation"
            value.startsWith("travel") || value.startsWith("guide") -> "travel_guide"
            value.startsWith("news") -> "news"
            value.startsWith("skill") || value.startsWith("mcp") -> "skill"
            value.startsWith("realtime") -> "realtime"
            value.startsWith("safety") -> "safety"
            value.startsWith("climate") || value.startsWith("window") ||
                value.startsWith("vehicle") || value.startsWith("car") -> "vehicle"
            else -> TelemetrySchemaV2.normalizeDomain(value).takeUnless { it == "unknown" }
        }
    }

    private fun operationId(payload: Map<String, Any?>, stage: String): String? =
        stringValue(payload["operationId"])
            ?: stringValue(payload["operation_id"])
            ?: if (stage == TelemetryStages.NAVIGATION_OPERATION) stringValue(payload["operation"]) else null

    private fun stringValue(value: Any?): String? = when (value) {
        null -> null
        is String -> value.takeIf { it.isNotBlank() }
        is Enum<*> -> value.name
        else -> value.toString().takeIf { it.isNotBlank() }
    }

    private fun payloadLong(payload: Map<String, Any?>, key: String): Long? = when (val value = payload[key]) {
        is Number -> value.toLong()
        is String -> value.toLongOrNull()
        else -> null
    }

    private fun firstFeedbackEvent(
        turnId: String,
        eventSessionId: String,
        anchor: String,
        epoch: Long,
        operation: String? = null,
    ): TelemetryEventV2 = TelemetryEventV2(
        eventUid = "$turnId:client:first_feedback:$anchor",
        turnId = turnId,
        sessionId = eventSessionId,
        emitter = "client",
        stage = TelemetryStages.FIRST_FEEDBACK,
        phase = "point",
        eventEpochMs = epoch,
        deviceMonoMs = elapsedMs?.invoke(),
        durationMs = null,
        level = "info",
        domain = if (anchor == "navigation_start") "navigation" else null,
        operationId = operation,
        payload = mapOf(
            "anchor" to anchor,
            "sessionId" to eventSessionId,
            "recordId" to turnId,
        ),
    )

    private fun envelope(events: List<TelemetryEventV2>): TelemetryEnvelopeV2 = TelemetryEnvelopeV2(
        schemaVersion = TelemetrySchemaV2.SCHEMA_VERSION,
        deviceId = deviceId.orEmpty(),
        deviceModel = deviceModel.orEmpty(),
        appFlavor = TelemetrySchemaV2.normalizeFlavor(appFlavor),
        appVersion = appVersion.orEmpty(),
        configVersion = configVersion.orEmpty(),
        networkType = runCatching { networkType?.invoke() }.getOrNull()?.takeIf { it.isNotBlank() } ?: "unknown",
        clientHealth = TelemetryClientHealth(),
        events = events,
    )

    private data class RecordedEvent(val v1: TelemetryEventPayload, val v2: TelemetryEventV2)

    private class CurrentRound(
        val utteranceId: String,
        val sessionId: String,
        val startMs: Long,
        val entryType: String,
        val events: MutableList<RecordedEvent>,
    )

    companion object {
        private const val MAX_OPEN_ROUNDS = 64
        private const val MAX_TRACKED_RECORDS = 256
        const val DEFAULT_HEARTBEAT_INTERVAL_MS = 60_000L
        private val NAVIGATION_START_OPERATIONS = setOf("plan", "start", "sdk_submit", "uri_submit")
        private val NAVIGATION_SUCCESS_OUTCOMES = setOf("succeeded", "accepted", "handed_off")
    }
}
