import {
  APP_FLAVOR_LABELS,
  APP_FLAVORS,
  DOMAIN_LABELS,
  DOMAINS,
  ENTRY_TYPE_LABELS,
  ENTRY_TYPES,
  NAVIGATION_OPERATION_LABELS,
  NAVIGATION_OUTCOME_LABELS,
  stageLabel,
  stageLane,
} from "../generated/schemaV2";

export { stageLabel, stageLane };

export function labelEntry(value: string | null | undefined): string {
  if (!value) return "未知";
  return ENTRY_TYPE_LABELS[value] ?? value;
}

export function labelFlavor(value: string | null | undefined): string {
  if (!value) return "未知";
  return APP_FLAVOR_LABELS[value] ?? value;
}

export function labelDomain(value: string | null | undefined): string {
  if (!value) return "未分类";
  return DOMAIN_LABELS[value] ?? value;
}

export function labelOperation(value: string | null | undefined): string {
  if (!value) return "—";
  return value;
}

export function labelNavigationOperation(value: string): string {
  return NAVIGATION_OPERATION_LABELS[value] ?? value;
}

export function labelNavigationOutcome(value: string): string {
  return NAVIGATION_OUTCOME_LABELS[value] ?? value;
}

export const FAILURE_KEYS = ["arbiter", "execution", "playback", "timeout"] as const;
export type FailureKey = (typeof FAILURE_KEYS)[number];
export const FAILURE_LABELS: Readonly<Record<string, string>> = {
  none: "无明确异常",
  arbiter: "仲裁双败",
  execution: "执行失败",
  playback: "播报失败",
  timeout: "链路超时",
};
export const FAILURE_COLORS: Readonly<Record<string, string>> = {
  arbiter: "var(--chart-5)",
  execution: "var(--chart-4)",
  playback: "var(--danger)",
  timeout: "var(--chart-3)",
};

export const ROUTE_KEYS = [
  "cloud_won",
  "local_priority",
  "local_fallback_timeout",
  "local_fallback_offline",
  "both_failed",
  "absent",
] as const;
export const ROUTE_LABELS: Readonly<Record<string, string>> = {
  cloud_won: "云端胜出",
  local_priority: "本地优先",
  local_fallback_timeout: "云端超时 → 本地兜底",
  local_fallback_offline: "离线本地兜底",
  both_failed: "双端失败",
  absent: "无路由记录",
};
export const ROUTE_COLORS: Readonly<Record<string, string>> = {
  cloud_won: "var(--chart-3)",
  local_priority: "var(--chart-1)",
  local_fallback_timeout: "var(--chart-4)",
  local_fallback_offline: "var(--chart-6)",
  both_failed: "var(--danger)",
  absent: "var(--line-strong)",
};

export const CLOUD_ROUTE_KEYS = ["llm", "nlu-traditional", "skill", "safety", "multiple", "other", "absent"] as const;
export const CLOUD_ROUTE_LABELS: Readonly<Record<string, string>> = {
  llm: "大模型",
  "nlu-traditional": "离线命令池",
  skill: "Skill/MCP",
  safety: "安全拦截",
  multiple: "多路由",
  other: "其它",
  absent: "无记录",
};

export const CACHE_KEYS = ["hit", "miss", "mixed", "absent"] as const;
export const CACHE_LABELS: Readonly<Record<string, string>> = {
  hit: "缓存命中",
  miss: "未命中",
  mixed: "混合",
  absent: "无记录",
};

export const BARGE_IN_KEYS = ["none", "user_barge_in", "system_preempted"] as const;
export const BARGE_IN_LABELS: Readonly<Record<string, string>> = {
  none: "无打断",
  user_barge_in: "用户主动打断",
  system_preempted: "系统异常抢占",
};

export const COMMON_ENTRY_KEYS: readonly string[] = ENTRY_TYPES;
export const COMMON_FLAVOR_KEYS: readonly string[] = APP_FLAVORS;
export const COMMON_DOMAIN_KEYS: readonly string[] = DOMAINS;

export const LATENCY_STAGE_KEYS = [
  { key: "localNluMs", label: "本地识别与规则", color: "var(--chart-2)" },
  { key: "cloudAsrMs", label: "云端上行与 ASR", color: "var(--chart-3)" },
  { key: "llmTotalMs", label: "LLM / 工具规划", color: "var(--chart-4)" },
  { key: "arbiterWaitMs", label: "仲裁收敛等待", color: "var(--chart-5)" },
  { key: "ttsSynthMs", label: "TTS 合成", color: "var(--chart-6)" },
  { key: "ttsStartupMs", label: "TTS 播放启动", color: "var(--chart-1)" },
] as const;

export type LatencyKey = (typeof LATENCY_STAGE_KEYS)[number]["key"];

export type Tone = "ok" | "warn" | "bad" | "muted";

export function statusTone(stage: "arbiter" | "execution" | "playback", state: string | null | undefined): Tone {
  const value = state ?? "absent";
  if (stage === "arbiter") {
    if (value === "routed") return "ok";
    if (value === "fallback") return "warn";
    if (value === "failed") return "bad";
    return "muted";
  }
  if (stage === "execution") {
    if (value === "applied") return "ok";
    if (value === "failed") return "bad";
    if (value === "rejected" || value === "duplicate") return "warn";
    return "muted";
  }
  if (value === "completed") return "ok";
  if (value === "failed") return "bad";
  if (value === "interrupted") return "warn";
  if (value === "pending") return "warn";
  return "muted";
}

export function stageTone(state: string | null | undefined): Tone {
  if (!state || state === "absent") return "muted";
  if (state === "failed" || state === "both_failed") return "bad";
  if (
    state === "unknown" ||
    state === "rejected" ||
    state === "duplicate" ||
    state === "fallback" ||
    state === "pending" ||
    state === "interrupted" ||
    state === "local_fallback_timeout" ||
    state === "local_fallback_offline"
  ) {
    return "warn";
  }
  return "ok";
}

export function compactNumber(value: number): string {
  if (value >= 1_000_000) return `${(value / 1_000_000).toFixed(1)}M`;
  if (value >= 10_000) return `${(value / 1_000).toFixed(0)}k`;
  return String(value);
}

export const STATUS_DOT_LABELS: Readonly<Record<string, string>> = {
  arbiter: "仲裁",
  execution: "执行",
  playback: "播放",
};
