// GENERATED FILE - DO NOT EDIT.
// Source: shared/telemetry/telemetry-schema.yaml
// Regenerate: python -B tools/telemetry_schema/check_or_gen.py

export interface TelemetryStageDefinition {
  id: string;
  labelZh: string;
  lane: number;
  kind: "span_start" | "span_end" | "point";
  emitter: string;
  privacyLevel: "L0" | "L1" | "L2";
}

export const SCHEMA_VERSION = 2 as const;
export const ENTRY_TYPES = [
  "wake",
  "button",
  "followup",
  "text",
  "realtime",
  "unknown",
] as const;
export const APP_FLAVORS = [
  "open",
  "iflytek",
  "unknown",
] as const;
export const DOMAINS = [
  "vehicle",
  "navigation",
  "travel_guide",
  "news",
  "skill",
  "realtime",
  "safety",
  "unknown",
] as const;
export const PHASES = [
  "start",
  "end",
  "point",
] as const;
export const EMITTERS = [
  "client",
  "server",
  "tts_server",
  "both",
] as const;
export const PRIVACY_LEVELS = [
  "L0",
  "L1",
  "L2",
] as const;
export const LANE_LABELS = [
  "采集与 VAD",
  "本地引擎",
  "云端链路",
  "端云仲裁",
  "业务执行",
  "TTS 与播放",
] as const;
export const NAVIGATION_OPERATIONS = [
  "plan",
  "start",
  "stop",
  "search",
  "cancel_search",
  "map_visibility",
  "map_control",
  "audio_mute",
  "audio_volume",
  "trip_request",
  "trip_authorization",
  "sdk_submit",
  "uri_submit",
] as const;
export const NAVIGATION_OUTCOMES = [
  "succeeded",
  "accepted",
  "unknown",
  "unsupported",
  "missing_location",
  "failed",
  "timeout",
  "cancelled",
  "no_results",
  "rejected",
  "handed_off",
] as const;
export const SENSITIVE_KEY_FRAGMENTS = [
  "token",
  "secret",
  "password",
  "credential",
  "apikey",
  "privatekey",
  "authorization",
] as const;
export const STAGES: readonly TelemetryStageDefinition[] = [
  { id: "utterance_start", labelZh: "话语开始", lane: 0, kind: "point", emitter: "client", privacyLevel: "L1" },
  { id: "vad_start", labelZh: "VAD 开始", lane: 0, kind: "span_start", emitter: "client", privacyLevel: "L0" },
  { id: "vad", labelZh: "VAD 分段", lane: 0, kind: "point", emitter: "client", privacyLevel: "L0" },
  { id: "vad_end", labelZh: "VAD 结束", lane: 0, kind: "span_end", emitter: "client", privacyLevel: "L0" },
  { id: "local_admission_pressure", labelZh: "本地准入压力", lane: 0, kind: "point", emitter: "client", privacyLevel: "L0" },
  { id: "local_asr", labelZh: "本地识别", lane: 1, kind: "point", emitter: "client", privacyLevel: "L2" },
  { id: "local_nlu", labelZh: "本地语义", lane: 1, kind: "point", emitter: "client", privacyLevel: "L1" },
  { id: "cloud_asr", labelZh: "云端识别", lane: 2, kind: "point", emitter: "server", privacyLevel: "L2" },
  { id: "offline_pool", labelZh: "离线命令池", lane: 2, kind: "point", emitter: "server", privacyLevel: "L1" },
  { id: "llm", labelZh: "大模型", lane: 2, kind: "point", emitter: "server", privacyLevel: "L2" },
  { id: "llm_phase", labelZh: "大模型阶段", lane: 2, kind: "point", emitter: "server", privacyLevel: "L1" },
  { id: "cloud_arbiter_received", labelZh: "云端仲裁·收到候选", lane: 3, kind: "point", emitter: "server", privacyLevel: "L1" },
  { id: "cloud_arbiter_won", labelZh: "云端仲裁·胜出", lane: 3, kind: "point", emitter: "server", privacyLevel: "L1" },
  { id: "cloud_arbiter_lost", labelZh: "云端仲裁·失败", lane: 3, kind: "point", emitter: "server", privacyLevel: "L1" },
  { id: "cloud_arbiter_pending", labelZh: "云端仲裁·等待", lane: 3, kind: "point", emitter: "server", privacyLevel: "L1" },
  { id: "cloud_arbiter", labelZh: "云端仲裁", lane: 3, kind: "point", emitter: "server", privacyLevel: "L1" },
  { id: "device_arbiter_received", labelZh: "端云仲裁·收到候选", lane: 3, kind: "point", emitter: "client", privacyLevel: "L1" },
  { id: "device_arbiter_won", labelZh: "端云仲裁·胜出", lane: 3, kind: "point", emitter: "client", privacyLevel: "L1" },
  { id: "device_arbiter_lost", labelZh: "端云仲裁·失败", lane: 3, kind: "point", emitter: "client", privacyLevel: "L1" },
  { id: "device_arbiter_pending", labelZh: "端云仲裁·等待", lane: 3, kind: "point", emitter: "client", privacyLevel: "L1" },
  { id: "device_arbiter", labelZh: "端云仲裁", lane: 3, kind: "point", emitter: "client", privacyLevel: "L1" },
  { id: "execute", labelZh: "业务执行", lane: 4, kind: "point", emitter: "both", privacyLevel: "L1" },
  { id: "first_feedback", labelZh: "首个反馈", lane: 4, kind: "point", emitter: "client", privacyLevel: "L0" },
  { id: "skill_call", labelZh: "Skill 工具调用", lane: 4, kind: "point", emitter: "both", privacyLevel: "L1" },
  { id: "safety_block", labelZh: "内容安全拦截", lane: 4, kind: "point", emitter: "server", privacyLevel: "L1" },
  { id: "navigation_handshake", labelZh: "导航协议握手", lane: 4, kind: "point", emitter: "client", privacyLevel: "L1" },
  { id: "navigation_operation", labelZh: "导航操作", lane: 4, kind: "point", emitter: "client", privacyLevel: "L1" },
  { id: "navigation_result", labelZh: "导航结果", lane: 4, kind: "point", emitter: "client", privacyLevel: "L1" },
  { id: "travel_guide_chunk", labelZh: "攻略首块/片段", lane: 4, kind: "point", emitter: "both", privacyLevel: "L1" },
  { id: "news_chunk", labelZh: "新闻首块/片段", lane: 4, kind: "point", emitter: "both", privacyLevel: "L1" },
  { id: "realtime_connect", labelZh: "实时闲聊建连", lane: 2, kind: "point", emitter: "both", privacyLevel: "L1" },
  { id: "realtime_reconnect", labelZh: "实时闲聊重连", lane: 2, kind: "point", emitter: "client", privacyLevel: "L1" },
  { id: "realtime_stale_generation", labelZh: "实时闲聊代次丢弃", lane: 2, kind: "point", emitter: "client", privacyLevel: "L1" },
  { id: "tts_play_request", labelZh: "TTS 播报请求", lane: 5, kind: "point", emitter: "client", privacyLevel: "L2" },
  { id: "tts_request", labelZh: "TTS 请求", lane: 5, kind: "point", emitter: "server", privacyLevel: "L2" },
  { id: "tts_cache_check", labelZh: "TTS 缓存检查", lane: 5, kind: "point", emitter: "client", privacyLevel: "L1" },
  { id: "tts_cache_hit", labelZh: "TTS 缓存命中", lane: 5, kind: "point", emitter: "client", privacyLevel: "L1" },
  { id: "tts_cache_miss", labelZh: "TTS 缓存未命中", lane: 5, kind: "point", emitter: "client", privacyLevel: "L1" },
  { id: "tts_synth_request", labelZh: "TTS 合成请求", lane: 5, kind: "span_start", emitter: "server", privacyLevel: "L2" },
  { id: "tts_synth_ok", labelZh: "TTS 合成完成", lane: 5, kind: "span_end", emitter: "server", privacyLevel: "L1" },
  { id: "tts_synth_failed", labelZh: "TTS 合成失败", lane: 5, kind: "span_end", emitter: "server", privacyLevel: "L1" },
  { id: "tts_play_start", labelZh: "TTS 播放开始", lane: 5, kind: "span_start", emitter: "client", privacyLevel: "L1" },
  { id: "tts_play_interrupted", labelZh: "TTS 播放中断", lane: 5, kind: "span_end", emitter: "client", privacyLevel: "L1" },
  { id: "tts_play_end", labelZh: "TTS 播放结束", lane: 5, kind: "span_end", emitter: "client", privacyLevel: "L1" },
  { id: "tts_play", labelZh: "TTS 播放", lane: 5, kind: "point", emitter: "client", privacyLevel: "L1" },
  { id: "turn_finished", labelZh: "轮次结束", lane: 5, kind: "point", emitter: "client", privacyLevel: "L1" },
  { id: "ws_connect_start", labelZh: "网关建连开始", lane: 2, kind: "point", emitter: "client", privacyLevel: "L1" },
  { id: "ws_ready", labelZh: "网关就绪", lane: 2, kind: "point", emitter: "client", privacyLevel: "L1" },
  { id: "ws_reconnect_start", labelZh: "网关重连开始", lane: 2, kind: "point", emitter: "client", privacyLevel: "L1" },
  { id: "ws_reconnect_ok", labelZh: "网关重连完成", lane: 2, kind: "point", emitter: "client", privacyLevel: "L1" },
  { id: "ws_reconnect_failed", labelZh: "网关重连失败", lane: 2, kind: "point", emitter: "client", privacyLevel: "L1" },
];
export const STAGE_BY_ID: Readonly<Record<string, TelemetryStageDefinition>> =
  Object.fromEntries(STAGES.map((stage) => [stage.id, stage]));
export const ENTRY_TYPE_LABELS: Readonly<Record<string, string>> = {
  "wake": "语音唤醒",
  "button": "按钮",
  "followup": "追问",
  "text": "文本输入",
  "realtime": "实时",
  "unknown": "未知",
};
export const APP_FLAVOR_LABELS: Readonly<Record<string, string>> = {
  "open": "小麦 Open",
  "iflytek": "小麦 讯飞",
  "unknown": "未知",
};
export const DOMAIN_LABELS: Readonly<Record<string, string>> = {
  "vehicle": "车控",
  "navigation": "导航",
  "travel_guide": "旅行攻略",
  "news": "新闻",
  "skill": "Skill/MCP",
  "realtime": "实时闲聊",
  "safety": "内容安全",
  "unknown": "未分类",
};
export const NAVIGATION_OPERATION_LABELS: Readonly<Record<string, string>> = {
  "plan": "路线规划",
  "start": "开始导航",
  "stop": "结束导航",
  "search": "沿途搜索",
  "cancel_search": "取消沿途搜索",
  "map_visibility": "地图显隐",
  "map_control": "地图控制",
  "audio_mute": "导航静音",
  "audio_volume": "导航音量",
  "trip_request": "多目的地规划",
  "trip_authorization": "行程授权",
  "sdk_submit": "SDK 发起导航",
  "uri_submit": "URI 发起导航",
};
export const NAVIGATION_OUTCOME_LABELS: Readonly<Record<string, string>> = {
  "succeeded": "成功",
  "accepted": "已受理",
  "unknown": "结果未知",
  "unsupported": "能力不可用",
  "missing_location": "缺少定位",
  "failed": "失败",
  "timeout": "超时",
  "cancelled": "已取消",
  "no_results": "无结果",
  "rejected": "已拒绝",
  "handed_off": "已交接",
};
export function stageLabel(stage: string): string {
  return STAGE_BY_ID[stage]?.labelZh ?? stage;
}

export function stageLane(stage: string): number {
  return STAGE_BY_ID[stage]?.lane ?? 0;
}
