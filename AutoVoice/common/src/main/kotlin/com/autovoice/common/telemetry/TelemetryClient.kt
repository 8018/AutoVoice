package com.autovoice.common.telemetry

import kotlinx.coroutines.CoroutineScope
import okhttp3.OkHttpClient

/**
 * 链路数据上报客户端（数据平台一期）：事件包按"轮"聚合——[begin] 开启一轮（携带
 * utteranceId），[record] 追加事件，[end] 批量 POST /api/telemetry/round；[uploadAudio]
 * 单独 POST VAD 后 PCM（multipart）。失败静默（Log.w，绝不抛）；enabled=false 时
 * 全部 no-op（装配方在 telemetry 未配置时传 false，避免处处判空）。
 *
 * [recordFor]（T7 评审 C1）：显式 utteranceId 通道——异步回调（MediaPlayer /
 * UtteranceProgressListener）晚于 [end] 收包的事件无法进当前轮，且可能被并进下一轮；
 * 它按调用方快照的 utteranceId 归属：轮未关闭且匹配 → 进 round events 随 [end] 一并
 * POST；轮已关闭 / 跨轮 → 直接异步 POST 单事件到 /api/telemetry/events（Task 3 服务端
 * 端点，body {utteranceId, events[]}，按 utterance_id 汇合到已有 round，不新建轮）。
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
) {
    private val uploader = if (enabled) {
        TelemetryUploadDispatcher(scope, TelemetryTransport.create(okHttp, baseUrl), warn = warn)
    } else {
        null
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

    @Synchronized
    fun onSessionId(id: String) {
        if (!enabled || closed) return
        sessionId = id
    }

    /** 开启一轮新话语的事件包；同 utteranceId 的 [end] 才会收包。 */
    @Synchronized
    fun begin(utteranceId: String) {
        if (!enabled || closed) return
        if (utteranceId.isBlank()) return
        if (rounds.size >= MAX_OPEN_ROUNDS && utteranceId !in rounds) {
            end(rounds.keys.first(), "capacity_evicted")
        }
        lastSeq.remove(utteranceId)
        remember(recordSessions, utteranceId, sessionId)
        rounds[utteranceId] = CurrentRound(utteranceId, sessionId, clock(), mutableListOf())
        activeUtteranceId = utteranceId
    }

    /** 追加一条事件到当前轮（未 [begin] 时丢弃，防御）。 */
    @Synchronized
    fun record(stage: String, level: String, payload: Map<String, Any?>) {
        if (!enabled || closed) return
        val round = rounds[activeUtteranceId] ?: return
        round.events.add(event(stage, level, payload, round.utteranceId, round.sessionId, nextSeq(round.utteranceId)))
    }

    /**
     * 追加一条事件到指定 utteranceId（T7 评审 C1）：当前轮未关闭且 utteranceId 匹配 →
     * 进 round events（随 [end] 一并 POST）；轮已关闭或 utteranceId 不匹配（跨轮迟到事件，
     * 如播放完成/失败的异步回调晚于 end()）→ 直接异步 POST 单事件到 /api/telemetry/events，
     * 服务端按 utterance_id 汇合到已有 round（Task 3 /events 端点，不新建轮）。
     *
     * 两种情况都继续使用该轮的 sessionId 与递增 seq，保证迟到事件仍能归位排序。
     */
    @Synchronized
    fun recordFor(utteranceId: String, stage: String, level: String, payload: Map<String, Any?>) {
        if (!enabled || closed) return
        val round = rounds[utteranceId]
        if (round != null) {
            round.events.add(event(stage, level, payload, round.utteranceId, round.sessionId, nextSeq(round.utteranceId)))
            return
        }
        // 轮已关闭/跨轮：单事件直传（events 数组与 round 事件同构）
        val capturedSession = recordSessions[utteranceId] ?: sessionId
        remember(recordSessions, utteranceId, capturedSession)
        val event = event(stage, level, payload, utteranceId, capturedSession, nextSeq(utteranceId))
        uploader?.postEvents(TelemetryEventBatch(utteranceId, listOf(event), capturedSession, utteranceId))
    }

    /** Capture the original session even if the socket reconnects before the map callback. */
    @Synchronized
    fun navigationOperationRecorder(): ((String, String, String, Long) -> Unit)? {
        if (!enabled || closed) return null
        val session = sessionId
        val start = clock()
        return { id, operation, outcome, elapsed ->
            synchronized(this) {
                if (!closed) {
                    val level = if (outcome == "succeeded" || outcome == "accepted") "info" else "warn"
                    val terminal = event("navigation_operation", level, mapOf(
                        "operation" to operation, "result" to outcome, "durationMs" to elapsed,
                    ), id, session, 0L)
                    uploader?.postRound(TelemetryRoundPayload(
                        utteranceId = id, sessionId = session, deviceId = deviceId.orEmpty(),
                        source = "navigation", startMs = start, endMs = terminal.tsMs, events = listOf(terminal),
                        recordId = id,
                    ))
                }
            }
        }
    }

    /** 收包并 POST /api/telemetry/round（异步；utteranceId 与 begin 不一致时不收）。 */
    @Synchronized
    fun end(utteranceId: String, reason: String? = null) {
        if (!enabled || closed) return
        val round = rounds.remove(utteranceId) ?: return
        if (reason != null) {
            round.events.add(event("turn_finished", "info", mapOf("reason" to reason),
                round.utteranceId, round.sessionId, nextSeq(round.utteranceId)))
        }
        if (activeUtteranceId == utteranceId) {
            activeUtteranceId = rounds.keys.lastOrNull().orEmpty()
        }
        uploader?.postRound(TelemetryRoundPayload(
            utteranceId = round.utteranceId,
            sessionId = round.sessionId,
            deviceId = deviceId ?: "",
            source = source,
            startMs = round.startMs,
            endMs = clock(),
            events = round.events.toList(),
            recordId = round.utteranceId,
        ))
    }

    @Synchronized
    fun finishOpenRounds(reason: String) {
        if (!enabled || closed) return
        rounds.keys.toList().forEach { end(it, reason) }
    }

    /** No new uploads after close; queued telemetry is allowed to finish independently of VoiceEngine. */
    @Synchronized
    fun close() {
        if (closed) return
        finishOpenRounds("client_closed")
        closed = true
        rounds.clear()
        activeUtteranceId = ""
        uploader?.close()
    }

    /** 单独上传 VAD 后 PCM（multipart：utteranceId + deviceId + <id>.pcm，异步）。 */
    @Synchronized
    fun uploadAudio(utteranceId: String, pcm: ByteArray) {
        if (!enabled || closed) return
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

    /** Capture immutable values before the upload leaves the caller's thread. */
    private fun event(
        stage: String,
        level: String,
        payload: Map<String, Any?>,
        recordId: String,
        eventSessionId: String,
        seq: Long,
    ): TelemetryEventPayload = TelemetryEventPayload(
        stage, clock(), level, payload.toMutableMap().apply {
            // Identity is mirrored inside payload for the existing telemetry UI/aggregates and
            // for consumers that only read the free-form payload map. Top-level fields are
            // authoritative when both exist.
            put("sessionId", eventSessionId)
            put("recordId", recordId)
            put("seq", seq)
            elapsedMs?.let { put("deviceElapsedMs", it()) }
            if (stage == "utterance_start") deviceModel?.let { put("deviceModel", it) }
        },
        eventSessionId, recordId, seq,
    )

    private class CurrentRound(
        val utteranceId: String,
        val sessionId: String,
        val startMs: Long,
        val events: MutableList<TelemetryEventPayload>,
    )

    companion object {
        private const val MAX_OPEN_ROUNDS = 64
        private const val MAX_TRACKED_RECORDS = 256
    }
}
