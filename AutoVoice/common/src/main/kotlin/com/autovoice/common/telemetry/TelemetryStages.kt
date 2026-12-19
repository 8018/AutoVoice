package com.autovoice.common.telemetry

/**
 * 端侧链路插桩阶段常量（与服务端 telemetry 落库的 stage 字符串一致，见
 * AutoVoiceServer :contracts 的 TelemetryStages——T7 已逐串核对对齐）。
 * 端侧记录 utterance_start / vad / local_asr / execute / tts_play_request /
 * tts_play_start / tts_play_interrupted / tts_play_end / device_arbiter /
 * cloud_arbiter / tts_cache_check/hit/miss（架构变更：缓存从服务器移回端侧，
 * 缓存检查/命中/未命中由独立 :tts 模块记录）；cloud_asr / offline_pool / llm /
 * tts_synth_request/ok/failed 由服务端插桩（T4/T5/B4），端侧不重复定义。
 */
object TelemetryStages {
    /** 话语开始（onListeningStart 生成 utteranceId 后立即记录）。 */
    const val UTTERANCE_START = "utterance_start"

    /** VAD 切出的语音段（onTurnSegment，含字节数/时长与轮内聚合统计）。 */
    const val VAD = "vad"

    /**
     * VAD 语音段开始（录音实时，SpeechStart 触发）：本轮第一个段产生 utteranceId
     * （vad start 的 uuid 就是 utteranceId，单一 id 贯穿全轮），并同步到端云仲裁器
     * 做非最新轮拦截（B2）。
     */
    const val VAD_START = "vad_start"

    /** VAD 语音段结束（录音实时，SpeechEnd 触发，与 [VAD_START] 配对）。 */
    const val VAD_END = "vad_end"

    /** 本地独立 ASR/PGS 识别文本。 */
    const val LOCAL_ASR = "local_asr"
    /** 本地 NLU/2C 语义候选。 */
    const val LOCAL_NLU = "local_nlu"

    /** 意图执行（车控 apply：applied/skipped；全败兜底：failed）。 */
    const val EXECUTE = "execute"

    /** TTS 播报请求（B4 需求 1：speakViaTts 发出播报请求，含文本）。 */
    const val TTS_PLAY_REQUEST = "tts_play_request"

    /** TTS 播放开始（B4：MediaPlayer 实际起播，network 播放）。 */
    const val TTS_PLAY_START = "tts_play_start"

    /** TTS 播放中断（B4：stop/新播放打断）。 */
    const val TTS_PLAY_INTERRUPTED = "tts_play_interrupted"

    /** TTS 播放结束（B4：completed ok / failed error；system 兜底播报结果也用此 stage）。 */
    const val TTS_PLAY_END = "tts_play_end"

    /** TTS 缓存检查（由 :tts 内部缓存发起，含文本）。 */
    const val TTS_CACHE_CHECK = "tts_cache_check"

    /** TTS 缓存命中（:tts 直接回放缓存音频，不请求服务器，含文本与字节数）。 */
    const val TTS_CACHE_HIT = "tts_cache_hit"

    /** TTS 缓存未命中（:tts 走注入的 synthesizer，含文本）。 */
    const val TTS_CACHE_MISS = "tts_cache_miss"

    /** 端侧仲裁器决策（OnDeviceRaceArbiter / CandidateCoordinator 的 on-device 条目）。 */
    const val DEVICE_ARBITER = "device_arbiter"

    /** 端侧仲裁收到候选（B2 需求 4：route=cloud 收到云端语义 / route=local 收到本地 ASR 命令词）。 */
    const val DEVICE_ARBITER_RECEIVED = "device_arbiter_received"

    /** 端侧仲裁胜出（B2：route + 原因 priority 优先 / cloud_timeout 超时未收到云端）。 */
    const val DEVICE_ARBITER_WON = "device_arbiter_won"

    /** 端侧仲裁失败（B2：route + 原因 cloud_already_won / command_already_won / not_latest_round）。 */
    const val DEVICE_ARBITER_LOST = "device_arbiter_lost"

    /** 端侧仲裁云端 pending 占位（B5：LLM 处理中，协议 §4.8——非收敛事件，窗口延长继续等）。 */
    const val DEVICE_ARBITER_PENDING = "device_arbiter_pending"

    /** 云端仲裁器决策（网关下行 decision 事件，arbiter=cloud）。 */
    const val CLOUD_ARBITER = "cloud_arbiter"

    const val WS_CONNECT_START = "ws_connect_start"
    const val WS_READY = "ws_ready"
    const val WS_RECONNECT_START = "ws_reconnect_start"
    const val WS_RECONNECT_OK = "ws_reconnect_ok"
    const val WS_RECONNECT_FAILED = "ws_reconnect_failed"

    // ---- Telemetry 2.0 stages (generated shared schema; existing constants stay unchanged) ----

    /** Local input admission pressure (kept as a constant for the existing literal call site). */
    const val LOCAL_ADMISSION_PRESSURE = "local_admission_pressure"

    /** First visible/audible feedback anchor (TTFR). Only the first one per turn is recorded. */
    const val FIRST_FEEDBACK = "first_feedback"

    /** Skill / MCP tool call (server or client instrumentation). */
    const val SKILL_CALL = "skill_call"

    /** Content-safety block (server or client instrumentation). */
    const val SAFETY_BLOCK = "safety_block"

    const val NAVIGATION_HANDSHAKE = "navigation_handshake"
    const val NAVIGATION_OPERATION = "navigation_operation"
    const val NAVIGATION_RESULT = "navigation_result"

    /** Travel guide streaming chunk (first visible chunk anchors TTFR). */
    const val TRAVEL_GUIDE_CHUNK = "travel_guide_chunk"

    /** News streaming chunk (first visible chunk anchors TTFR). */
    const val NEWS_CHUNK = "news_chunk"

    const val REALTIME_CONNECT = "realtime_connect"
    const val REALTIME_RECONNECT = "realtime_reconnect"
    const val REALTIME_STALE_GENERATION = "realtime_stale_generation"

    const val TTS_REQUEST = "tts_request"
    const val TTS_SYNTH_REQUEST = "tts_synth_request"
    const val TTS_SYNTH_OK = "tts_synth_ok"
    const val TTS_SYNTH_FAILED = "tts_synth_failed"
    const val TTS_PLAY = "tts_play"
    const val TURN_FINISHED = "turn_finished"
    const val CLOUD_ASR = "cloud_asr"
    const val OFFLINE_POOL = "offline_pool"
    const val LLM = "llm"
    const val LLM_PHASE = "llm_phase"
    const val CLOUD_ARBITER_RECEIVED = "cloud_arbiter_received"
    const val CLOUD_ARBITER_WON = "cloud_arbiter_won"
    const val CLOUD_ARBITER_LOST = "cloud_arbiter_lost"
    const val CLOUD_ARBITER_PENDING = "cloud_arbiter_pending"
}
