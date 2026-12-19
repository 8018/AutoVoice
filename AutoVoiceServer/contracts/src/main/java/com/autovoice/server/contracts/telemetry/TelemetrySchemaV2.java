// GENERATED FILE - DO NOT EDIT.
// Source: shared/telemetry/telemetry-schema.yaml
// Regenerate: python -B tools/telemetry_schema/check_or_gen.py
package com.autovoice.server.contracts.telemetry;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

public final class TelemetrySchemaV2 {
    private TelemetrySchemaV2() {}

    public record StageDef(String id, String labelZh, int lane, String kind, String emitter, String privacyLevel) {}

    public static final int SCHEMA_VERSION = 2;
    public static final List<String> ENTRY_TYPES = List.of("wake", "button", "followup", "text", "realtime", "unknown");
    public static final List<String> APP_FLAVORS = List.of("open", "iflytek", "unknown");
    public static final List<String> DOMAINS = List.of("vehicle", "navigation", "travel_guide", "news", "skill", "realtime", "safety", "unknown");
    public static final List<String> PHASES = List.of("start", "end", "point");
    public static final List<String> EMITTERS = List.of("client", "server", "tts_server", "both");
    public static final List<String> PRIVACY_LEVELS = List.of("L0", "L1", "L2");
    public static final List<String> LANE_LABELS = List.of("采集与 VAD", "本地引擎", "云端链路", "端云仲裁", "业务执行", "TTS 与播放");
    public static final List<String> NAVIGATION_OPERATIONS = List.of("plan", "start", "stop", "search", "cancel_search", "map_visibility", "map_control", "audio_mute", "audio_volume", "trip_request", "trip_authorization", "sdk_submit", "uri_submit");
    public static final List<String> NAVIGATION_OUTCOMES = List.of("succeeded", "accepted", "unknown", "unsupported", "missing_location", "failed", "timeout", "cancelled", "no_results", "rejected", "handed_off");
    public static final List<String> SENSITIVE_KEY_FRAGMENTS = List.of("token", "secret", "password", "credential", "apikey", "privatekey", "authorization");
    public static final List<StageDef> STAGES = List.of(
        new StageDef("utterance_start", "话语开始", 0, "point", "client", "L1"),
        new StageDef("vad_start", "VAD 开始", 0, "span_start", "client", "L0"),
        new StageDef("vad", "VAD 分段", 0, "point", "client", "L0"),
        new StageDef("vad_end", "VAD 结束", 0, "span_end", "client", "L0"),
        new StageDef("local_admission_pressure", "本地准入压力", 0, "point", "client", "L0"),
        new StageDef("local_asr", "本地识别", 1, "point", "client", "L2"),
        new StageDef("local_nlu", "本地语义", 1, "point", "client", "L1"),
        new StageDef("cloud_asr", "云端识别", 2, "point", "server", "L2"),
        new StageDef("offline_pool", "离线命令池", 2, "point", "server", "L1"),
        new StageDef("llm", "大模型", 2, "point", "server", "L2"),
        new StageDef("llm_phase", "大模型阶段", 2, "point", "server", "L1"),
        new StageDef("cloud_arbiter_received", "云端仲裁·收到候选", 3, "point", "server", "L1"),
        new StageDef("cloud_arbiter_won", "云端仲裁·胜出", 3, "point", "server", "L1"),
        new StageDef("cloud_arbiter_lost", "云端仲裁·失败", 3, "point", "server", "L1"),
        new StageDef("cloud_arbiter_pending", "云端仲裁·等待", 3, "point", "server", "L1"),
        new StageDef("cloud_arbiter", "云端仲裁", 3, "point", "server", "L1"),
        new StageDef("device_arbiter_received", "端云仲裁·收到候选", 3, "point", "client", "L1"),
        new StageDef("device_arbiter_won", "端云仲裁·胜出", 3, "point", "client", "L1"),
        new StageDef("device_arbiter_lost", "端云仲裁·失败", 3, "point", "client", "L1"),
        new StageDef("device_arbiter_pending", "端云仲裁·等待", 3, "point", "client", "L1"),
        new StageDef("device_arbiter", "端云仲裁", 3, "point", "client", "L1"),
        new StageDef("execute", "业务执行", 4, "point", "both", "L1"),
        new StageDef("first_feedback", "首个反馈", 4, "point", "client", "L0"),
        new StageDef("skill_call", "Skill 工具调用", 4, "point", "both", "L1"),
        new StageDef("safety_block", "内容安全拦截", 4, "point", "server", "L1"),
        new StageDef("navigation_handshake", "导航协议握手", 4, "point", "client", "L1"),
        new StageDef("navigation_operation", "导航操作", 4, "point", "client", "L1"),
        new StageDef("navigation_result", "导航结果", 4, "point", "client", "L1"),
        new StageDef("travel_guide_chunk", "攻略首块/片段", 4, "point", "both", "L1"),
        new StageDef("news_chunk", "新闻首块/片段", 4, "point", "both", "L1"),
        new StageDef("realtime_connect", "实时闲聊建连", 2, "point", "both", "L1"),
        new StageDef("realtime_reconnect", "实时闲聊重连", 2, "point", "client", "L1"),
        new StageDef("realtime_stale_generation", "实时闲聊代次丢弃", 2, "point", "client", "L1"),
        new StageDef("tts_play_request", "TTS 播报请求", 5, "point", "client", "L2"),
        new StageDef("tts_request", "TTS 请求", 5, "point", "server", "L2"),
        new StageDef("tts_cache_check", "TTS 缓存检查", 5, "point", "client", "L1"),
        new StageDef("tts_cache_hit", "TTS 缓存命中", 5, "point", "client", "L1"),
        new StageDef("tts_cache_miss", "TTS 缓存未命中", 5, "point", "client", "L1"),
        new StageDef("tts_synth_request", "TTS 合成请求", 5, "span_start", "server", "L2"),
        new StageDef("tts_synth_ok", "TTS 合成完成", 5, "span_end", "server", "L1"),
        new StageDef("tts_synth_failed", "TTS 合成失败", 5, "span_end", "server", "L1"),
        new StageDef("tts_play_start", "TTS 播放开始", 5, "span_start", "client", "L1"),
        new StageDef("tts_play_interrupted", "TTS 播放中断", 5, "span_end", "client", "L1"),
        new StageDef("tts_play_end", "TTS 播放结束", 5, "span_end", "client", "L1"),
        new StageDef("tts_play", "TTS 播放", 5, "point", "client", "L1"),
        new StageDef("turn_finished", "轮次结束", 5, "point", "client", "L1"),
        new StageDef("ws_connect_start", "网关建连开始", 2, "point", "client", "L1"),
        new StageDef("ws_ready", "网关就绪", 2, "point", "client", "L1"),
        new StageDef("ws_reconnect_start", "网关重连开始", 2, "point", "client", "L1"),
        new StageDef("ws_reconnect_ok", "网关重连完成", 2, "point", "client", "L1"),
        new StageDef("ws_reconnect_failed", "网关重连失败", 2, "point", "client", "L1")
    );
    public static final Map<String, StageDef> STAGE_BY_ID = Collections.unmodifiableMap(
        STAGES.stream().collect(Collectors.toMap(StageDef::id, Function.identity(),
            (a, b) -> a, LinkedHashMap::new)));
    public static final Set<String> STAGE_IDS = STAGE_BY_ID.keySet();
    public static final Map<String, String> ENTRY_TYPE_LABELS = orderedMap(Map.ofEntries(
        Map.entry("wake", "语音唤醒"),
        Map.entry("button", "按钮"),
        Map.entry("followup", "追问"),
        Map.entry("text", "文本输入"),
        Map.entry("realtime", "实时"),
        Map.entry("unknown", "未知")
    ));

    public static final Map<String, String> APP_FLAVOR_LABELS = orderedMap(Map.ofEntries(
        Map.entry("open", "小麦 Open"),
        Map.entry("iflytek", "小麦 讯飞"),
        Map.entry("unknown", "未知")
    ));

    public static final Map<String, String> DOMAIN_LABELS = orderedMap(Map.ofEntries(
        Map.entry("vehicle", "车控"),
        Map.entry("navigation", "导航"),
        Map.entry("travel_guide", "旅行攻略"),
        Map.entry("news", "新闻"),
        Map.entry("skill", "Skill/MCP"),
        Map.entry("realtime", "实时闲聊"),
        Map.entry("safety", "内容安全"),
        Map.entry("unknown", "未分类")
    ));

    public static final Map<String, String> NAVIGATION_OPERATION_LABELS = orderedMap(Map.ofEntries(
        Map.entry("plan", "路线规划"),
        Map.entry("start", "开始导航"),
        Map.entry("stop", "结束导航"),
        Map.entry("search", "沿途搜索"),
        Map.entry("cancel_search", "取消沿途搜索"),
        Map.entry("map_visibility", "地图显隐"),
        Map.entry("map_control", "地图控制"),
        Map.entry("audio_mute", "导航静音"),
        Map.entry("audio_volume", "导航音量"),
        Map.entry("trip_request", "多目的地规划"),
        Map.entry("trip_authorization", "行程授权"),
        Map.entry("sdk_submit", "SDK 发起导航"),
        Map.entry("uri_submit", "URI 发起导航")
    ));

    public static final Map<String, String> NAVIGATION_OUTCOME_LABELS = orderedMap(Map.ofEntries(
        Map.entry("succeeded", "成功"),
        Map.entry("accepted", "已受理"),
        Map.entry("unknown", "结果未知"),
        Map.entry("unsupported", "能力不可用"),
        Map.entry("missing_location", "缺少定位"),
        Map.entry("failed", "失败"),
        Map.entry("timeout", "超时"),
        Map.entry("cancelled", "已取消"),
        Map.entry("no_results", "无结果"),
        Map.entry("rejected", "已拒绝"),
        Map.entry("handed_off", "已交接")
    ));

    private static Map<String, String> orderedMap(Map<String, String> values) {
        return Collections.unmodifiableMap(new LinkedHashMap<>(values));
    }

    public static String normalizeEntryType(String value) {
        return value != null && ENTRY_TYPES.contains(value) ? value : "unknown";
    }

    public static String normalizeFlavor(String value) {
        return value != null && APP_FLAVORS.contains(value) ? value : "unknown";
    }

    public static String normalizeDomain(String value) {
        return value != null && DOMAINS.contains(value) ? value : "unknown";
    }
}
