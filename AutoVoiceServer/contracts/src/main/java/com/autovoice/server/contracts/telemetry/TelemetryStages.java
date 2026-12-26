package com.autovoice.server.contracts.telemetry;

/** 链路追踪阶段枚举（TelemetryEvent.stage 取值）。 */
public interface TelemetryStages {
    String UTTERANCE_START = "utterance_start";
    String VAD = "vad";
    String LOCAL_ASR = "local_asr";
    String CLOUD_ASR = "cloud_asr";
    String LLM = "llm";
    String LLM_PHASE = "llm_phase";
    String OFFLINE_POOL = "offline_pool";
    String CLOUD_ARBITER = "cloud_arbiter";
    /** 云端仲裁收到候选（B3 需求 3：route=nlu-traditional 收到 asr 命令词 / llm 收到 llm 语义）。 */
    String CLOUD_ARBITER_RECEIVED = "cloud_arbiter_received";
    /** 云端仲裁胜出（B3：route + reason=priority 优先 / llm_timeout 超时未收到 llm + decision 决策 reason）。 */
    String CLOUD_ARBITER_WON = "cloud_arbiter_won";
    /** 云端仲裁失败（B3：route + reason=llm_already_won / command_already_won / not_latest_round）。 */
    String CLOUD_ARBITER_LOST = "cloud_arbiter_lost";
    /** 云端仲裁 LLM 处理中占位（B5：离线未命中空调且 LLM 未完成 → 下发 pending，非收敛事件）。 */
    String CLOUD_ARBITER_PENDING = "cloud_arbiter_pending";
    String DEVICE_ARBITER = "device_arbiter";
    String LOCAL_NLU = "local_nlu";
    String LOCAL_ADMISSION_PRESSURE = "local_admission_pressure";
    String EXECUTE = "execute";
    String FIRST_FEEDBACK = "first_feedback";
    String SKILL_CALL = "skill_call";
    String SAFETY_BLOCK = "safety_block";
    String NAVIGATION_HANDSHAKE = "navigation_handshake";
    String NAVIGATION_OPERATION = "navigation_operation";
    String NAVIGATION_RESULT = "navigation_result";
    String TRAVEL_GUIDE_CHUNK = "travel_guide_chunk";
    String NEWS_CHUNK = "news_chunk";
    String REALTIME_CONNECT = "realtime_connect";
    String REALTIME_RECONNECT = "realtime_reconnect";
    String REALTIME_STALE_GENERATION = "realtime_stale_generation";
    /** TTS 播报请求（B4 需求 1：端侧 speakViaTts 发出播报请求 / 服务器 tts-server 收到）。 */
    String TTS_PLAY_REQUEST = "tts_play_request";
    /** TTS 缓存检查（B4：合成前查缓存）。 */
    String TTS_CACHE_CHECK = "tts_cache_check";
    /** TTS 缓存命中（B4：直接回放缓存）。 */
    String TTS_CACHE_HIT = "tts_cache_hit";
    /** TTS 缓存未命中（B4：委托底层合成）。 */
    String TTS_CACHE_MISS = "tts_cache_miss";
    /** TTS 生成请求（B4：发起语音合成）。 */
    String TTS_SYNTH_REQUEST = "tts_synth_request";
    /** TTS 生成成功（B4：合成完成返回音频）。 */
    String TTS_SYNTH_OK = "tts_synth_ok";
    /** TTS 生成失败（B4：合成异常/超时）。 */
    String TTS_SYNTH_FAILED = "tts_synth_failed";
    /** TTS 播放开始（B4：MediaPlayer 实际起播）。 */
    String TTS_PLAY_START = "tts_play_start";
    /** TTS 播放中断（B4：stop/新播放打断）。 */
    String TTS_PLAY_INTERRUPTED = "tts_play_interrupted";
    /** TTS 播放结束（B4：completed ok / failed error）。 */
    String TTS_PLAY_END = "tts_play_end";
    String WS_CONNECT_START = "ws_connect_start";
    String WS_READY = "ws_ready";
    String WS_RECONNECT_START = "ws_reconnect_start";
    String WS_RECONNECT_OK = "ws_reconnect_ok";
    String WS_RECONNECT_FAILED = "ws_reconnect_failed";
    String TURN_FINISHED = "turn_finished";
}
