// GENERATED FILE - DO NOT EDIT.
// Source: shared/telemetry/telemetry-schema.yaml
// Regenerate: python -B tools/telemetry_schema/check_or_gen.py
package com.autovoice.common.telemetry

data class TelemetryStageDefinition(
    val id: String,
    val labelZh: String,
    val lane: Int,
    val kind: String,
    val emitter: String,
    val privacyLevel: String,
)

object TelemetrySchemaV2 {
    const val SCHEMA_VERSION: Int = 2
    val ENTRY_TYPES: List<String> = listOf("wake", "button", "followup", "text", "realtime", "unknown")
    val APP_FLAVORS: List<String> = listOf("open", "iflytek", "unknown")
    val DOMAINS: List<String> = listOf("vehicle", "navigation", "travel_guide", "news", "skill", "realtime", "safety", "unknown")
    val PHASES: List<String> = listOf("start", "end", "point")
    val EMITTERS: List<String> = listOf("client", "server", "tts_server", "both")
    val PRIVACY_LEVELS: List<String> = listOf("L0", "L1", "L2")
    val LANE_LABELS: List<String> = listOf("采集与 VAD", "本地引擎", "云端链路", "端云仲裁", "业务执行", "TTS 与播放")
    val NAVIGATION_OPERATIONS: List<String> = listOf("plan", "start", "stop", "search", "cancel_search", "map_visibility", "map_control", "audio_mute", "audio_volume", "trip_request", "trip_authorization", "sdk_submit", "uri_submit")
    val NAVIGATION_OUTCOMES: List<String> = listOf("succeeded", "accepted", "unknown", "unsupported", "missing_location", "failed", "timeout", "cancelled", "no_results", "rejected", "handed_off")
    val SENSITIVE_KEY_FRAGMENTS: List<String> = listOf("token", "secret", "password", "credential", "apikey", "privatekey", "authorization")
    val STAGES: List<TelemetryStageDefinition> = listOf(
        TelemetryStageDefinition("utterance_start", "话语开始", 0, "point", "client", "L1"),
        TelemetryStageDefinition("vad_start", "VAD 开始", 0, "span_start", "client", "L0"),
        TelemetryStageDefinition("vad", "VAD 分段", 0, "point", "client", "L0"),
        TelemetryStageDefinition("vad_end", "VAD 结束", 0, "span_end", "client", "L0"),
        TelemetryStageDefinition("local_admission_pressure", "本地准入压力", 0, "point", "client", "L0"),
        TelemetryStageDefinition("local_asr", "本地识别", 1, "point", "client", "L2"),
        TelemetryStageDefinition("local_nlu", "本地语义", 1, "point", "client", "L1"),
        TelemetryStageDefinition("cloud_asr", "云端识别", 2, "point", "server", "L2"),
        TelemetryStageDefinition("offline_pool", "离线命令池", 2, "point", "server", "L1"),
        TelemetryStageDefinition("llm", "大模型", 2, "point", "server", "L2"),
        TelemetryStageDefinition("llm_phase", "大模型阶段", 2, "point", "server", "L1"),
        TelemetryStageDefinition("cloud_arbiter_received", "云端仲裁·收到候选", 3, "point", "server", "L1"),
        TelemetryStageDefinition("cloud_arbiter_won", "云端仲裁·胜出", 3, "point", "server", "L1"),
        TelemetryStageDefinition("cloud_arbiter_lost", "云端仲裁·失败", 3, "point", "server", "L1"),
        TelemetryStageDefinition("cloud_arbiter_pending", "云端仲裁·等待", 3, "point", "server", "L1"),
        TelemetryStageDefinition("cloud_arbiter", "云端仲裁", 3, "point", "server", "L1"),
        TelemetryStageDefinition("device_arbiter_received", "端云仲裁·收到候选", 3, "point", "client", "L1"),
        TelemetryStageDefinition("device_arbiter_won", "端云仲裁·胜出", 3, "point", "client", "L1"),
        TelemetryStageDefinition("device_arbiter_lost", "端云仲裁·失败", 3, "point", "client", "L1"),
        TelemetryStageDefinition("device_arbiter_pending", "端云仲裁·等待", 3, "point", "client", "L1"),
        TelemetryStageDefinition("device_arbiter", "端云仲裁", 3, "point", "client", "L1"),
        TelemetryStageDefinition("execute", "业务执行", 4, "point", "both", "L1"),
        TelemetryStageDefinition("first_feedback", "首个反馈", 4, "point", "client", "L0"),
        TelemetryStageDefinition("skill_call", "Skill 工具调用", 4, "point", "both", "L1"),
        TelemetryStageDefinition("safety_block", "内容安全拦截", 4, "point", "server", "L1"),
        TelemetryStageDefinition("navigation_handshake", "导航协议握手", 4, "point", "client", "L1"),
        TelemetryStageDefinition("navigation_operation", "导航操作", 4, "point", "client", "L1"),
        TelemetryStageDefinition("navigation_result", "导航结果", 4, "point", "client", "L1"),
        TelemetryStageDefinition("travel_guide_chunk", "攻略首块/片段", 4, "point", "both", "L1"),
        TelemetryStageDefinition("news_chunk", "新闻首块/片段", 4, "point", "both", "L1"),
        TelemetryStageDefinition("realtime_connect", "实时闲聊建连", 2, "point", "both", "L1"),
        TelemetryStageDefinition("realtime_reconnect", "实时闲聊重连", 2, "point", "client", "L1"),
        TelemetryStageDefinition("realtime_stale_generation", "实时闲聊代次丢弃", 2, "point", "client", "L1"),
        TelemetryStageDefinition("tts_play_request", "TTS 播报请求", 5, "point", "client", "L2"),
        TelemetryStageDefinition("tts_request", "TTS 请求", 5, "point", "server", "L2"),
        TelemetryStageDefinition("tts_cache_check", "TTS 缓存检查", 5, "point", "client", "L1"),
        TelemetryStageDefinition("tts_cache_hit", "TTS 缓存命中", 5, "point", "client", "L1"),
        TelemetryStageDefinition("tts_cache_miss", "TTS 缓存未命中", 5, "point", "client", "L1"),
        TelemetryStageDefinition("tts_synth_request", "TTS 合成请求", 5, "span_start", "server", "L2"),
        TelemetryStageDefinition("tts_synth_ok", "TTS 合成完成", 5, "span_end", "server", "L1"),
        TelemetryStageDefinition("tts_synth_failed", "TTS 合成失败", 5, "span_end", "server", "L1"),
        TelemetryStageDefinition("tts_play_start", "TTS 播放开始", 5, "span_start", "client", "L1"),
        TelemetryStageDefinition("tts_play_interrupted", "TTS 播放中断", 5, "span_end", "client", "L1"),
        TelemetryStageDefinition("tts_play_end", "TTS 播放结束", 5, "span_end", "client", "L1"),
        TelemetryStageDefinition("tts_play", "TTS 播放", 5, "point", "client", "L1"),
        TelemetryStageDefinition("turn_finished", "轮次结束", 5, "point", "client", "L1"),
        TelemetryStageDefinition("ws_connect_start", "网关建连开始", 2, "point", "client", "L1"),
        TelemetryStageDefinition("ws_ready", "网关就绪", 2, "point", "client", "L1"),
        TelemetryStageDefinition("ws_reconnect_start", "网关重连开始", 2, "point", "client", "L1"),
        TelemetryStageDefinition("ws_reconnect_ok", "网关重连完成", 2, "point", "client", "L1"),
        TelemetryStageDefinition("ws_reconnect_failed", "网关重连失败", 2, "point", "client", "L1"),
    )
    val STAGE_BY_ID: Map<String, TelemetryStageDefinition> = STAGES.associateBy { it.id }
    val STAGE_IDS: Set<String> = STAGE_BY_ID.keys
    val ENTRY_TYPE_LABELS: Map<String, String> = mapOf(
        "wake" to "语音唤醒",
        "button" to "按钮",
        "followup" to "追问",
        "text" to "文本输入",
        "realtime" to "实时",
        "unknown" to "未知",
    )
    val APP_FLAVOR_LABELS: Map<String, String> = mapOf(
        "open" to "小麦 Open",
        "iflytek" to "小麦 讯飞",
        "unknown" to "未知",
    )
    val DOMAIN_LABELS: Map<String, String> = mapOf(
        "vehicle" to "车控",
        "navigation" to "导航",
        "travel_guide" to "旅行攻略",
        "news" to "新闻",
        "skill" to "Skill/MCP",
        "realtime" to "实时闲聊",
        "safety" to "内容安全",
        "unknown" to "未分类",
    )
    val NAVIGATION_OPERATION_LABELS: Map<String, String> = mapOf(
        "plan" to "路线规划",
        "start" to "开始导航",
        "stop" to "结束导航",
        "search" to "沿途搜索",
        "cancel_search" to "取消沿途搜索",
        "map_visibility" to "地图显隐",
        "map_control" to "地图控制",
        "audio_mute" to "导航静音",
        "audio_volume" to "导航音量",
        "trip_request" to "多目的地规划",
        "trip_authorization" to "行程授权",
        "sdk_submit" to "SDK 发起导航",
        "uri_submit" to "URI 发起导航",
    )
    val NAVIGATION_OUTCOME_LABELS: Map<String, String> = mapOf(
        "succeeded" to "成功",
        "accepted" to "已受理",
        "unknown" to "结果未知",
        "unsupported" to "能力不可用",
        "missing_location" to "缺少定位",
        "failed" to "失败",
        "timeout" to "超时",
        "cancelled" to "已取消",
        "no_results" to "无结果",
        "rejected" to "已拒绝",
        "handed_off" to "已交接",
    )
    fun normalizeEntryType(value: String?): String =
        value?.takeIf { it in ENTRY_TYPES } ?: "unknown"
    fun normalizeFlavor(value: String?): String =
        value?.takeIf { it in APP_FLAVORS } ?: "unknown"
    fun normalizeDomain(value: String?): String =
        value?.takeIf { it in DOMAINS } ?: "unknown"
}
