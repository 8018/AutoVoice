export const MAX_WINDOW_MS = 7 * 24 * 60 * 60 * 1000;

export const RANGE_MS = {
  "1h": 60 * 60 * 1000,
  "24h": 24 * 60 * 60 * 1000,
  "7d": 7 * 24 * 60 * 60 * 1000,
} as const;

export type PresetRange = keyof typeof RANGE_MS;
export type RangeKey = PresetRange | "custom";
export type TabKey = "overview" | "turns" | "live" | "domains";
export type QuickFilter = "all" | "abnormal" | "fallback" | "slow";
export type Granularity = "5m" | "1h" | "1d";

export interface UrlFilters {
  tab: TabKey;
  range: RangeKey;
  from: number | null;
  to: number | null;
  flavor: string;
  version: string;
  entry: string;
  device: string;
  domain: string;
  turn: string;
  q: string;
  quick: QuickFilter;
  failure: string;
  route: string;
  operation: string;
  minTtfr: string;
  maxTtfr: string;
  minTtfa: string;
  maxTtfa: string;
  comparePrev: boolean;
  granularity: "" | Granularity;
  cursor: string;
  leftSpec: string;
  rightSpec: string;
  zeroCols: boolean;
}

export interface TimeWindow {
  from: number;
  to: number;
}

export const TABS: ReadonlyArray<{ key: TabKey; label: string }> = [
  { key: "overview", label: "总览" },
  { key: "turns", label: "轮次检索" },
  { key: "live", label: "实时联调" },
  { key: "domains", label: "业务域 & 版本" },
];

export const RANGE_OPTIONS: ReadonlyArray<{ key: PresetRange; label: string }> = [
  { key: "1h", label: "最近 1 小时" },
  { key: "24h", label: "最近 24 小时" },
  { key: "7d", label: "最近 7 天" },
];

export const QUICK_FILTERS: ReadonlyArray<{ key: QuickFilter; label: string }> = [
  { key: "all", label: "全部轮次" },
  { key: "abnormal", label: "仅明确异常" },
  { key: "fallback", label: "云端超时 → 本地兜底" },
  { key: "slow", label: "高延迟 (TTFR ≥ 800ms)" },
];

export const DEFAULT_LEFT_SPEC = "flavor:open";
export const DEFAULT_RIGHT_SPEC = "flavor:iflytek";
export const DEFAULT_TAB: TabKey = "overview";
export const DEFAULT_RANGE: RangeKey = "24h";

export const DEFAULT_FILTERS: Readonly<UrlFilters> = Object.freeze({
  tab: DEFAULT_TAB,
  range: DEFAULT_RANGE,
  from: null,
  to: null,
  flavor: "",
  version: "",
  entry: "",
  device: "",
  domain: "",
  turn: "",
  q: "",
  quick: "all",
  failure: "",
  route: "",
  operation: "",
  minTtfr: "",
  maxTtfr: "",
  minTtfa: "",
  maxTtfa: "",
  comparePrev: true,
  granularity: "",
  cursor: "",
  leftSpec: DEFAULT_LEFT_SPEC,
  rightSpec: DEFAULT_RIGHT_SPEC,
  zeroCols: false,
});

const TAB_KEYS: readonly string[] = ["overview", "turns", "live", "domains"];
const QUICK_KEYS: readonly string[] = ["all", "abnormal", "fallback", "slow"];
const GRANULARITY_KEYS: readonly string[] = ["5m", "1h", "1d"];

function parseEpoch(raw: string | null): number | null {
  if (!raw || !/^\d+$/.test(raw)) return null;
  const value = Number(raw);
  return Number.isSafeInteger(value) ? value : null;
}

export function validWindow(from: number | null, to: number | null): boolean {
  return (
    from != null &&
    to != null &&
    Number.isFinite(from) &&
    Number.isFinite(to) &&
    from >= 0 &&
    to > from &&
    to - from <= MAX_WINDOW_MS
  );
}

function cleanNumericText(raw: string | null): string {
  if (!raw) return "";
  const trimmed = raw.trim();
  if (!/^\d+(\.\d+)?$/.test(trimmed)) return "";
  const value = Number(trimmed);
  return Number.isFinite(value) && value >= 0 ? trimmed : "";
}

/** Pure parser: never throws, drops unknown keys, and falls back to a safe window. */
export function parseUrlFilters(search: string): UrlFilters {
  const params = new URLSearchParams(search.startsWith("?") ? search.slice(1) : search);
  const rawTab = params.get("tab");
  const tab: TabKey = rawTab && TAB_KEYS.includes(rawTab) ? (rawTab as TabKey) : DEFAULT_TAB;

  const fromCandidate = parseEpoch(params.get("from"));
  const toCandidate = parseEpoch(params.get("to"));
  const customValid = validWindow(fromCandidate, toCandidate);
  const rawRange = params.get("range");
  let range: RangeKey;
  if (rawRange === "custom") range = customValid ? "custom" : DEFAULT_RANGE;
  else if (rawRange === "1h" || rawRange === "24h" || rawRange === "7d") range = rawRange;
  else range = customValid ? "custom" : DEFAULT_RANGE;
  const from = range === "custom" ? fromCandidate : null;
  const to = range === "custom" ? toCandidate : null;

  const rawQuick = params.get("quick");
  const quick: QuickFilter = rawQuick && QUICK_KEYS.includes(rawQuick) ? (rawQuick as QuickFilter) : "all";
  const rawGranularity = params.get("granularity");
  const granularity = rawGranularity && GRANULARITY_KEYS.includes(rawGranularity)
    ? (rawGranularity as Granularity)
    : "";

  const compareRaw = params.get("comparePrev");
  const comparePrev = compareRaw !== "0" && compareRaw !== "false";
  const zeroRaw = params.get("zero");

  return {
    tab,
    range,
    from,
    to,
    flavor: params.get("flavor") ?? "",
    version: params.get("version") ?? "",
    entry: params.get("entry") ?? "",
    device: params.get("device") ?? "",
    domain: params.get("domain") ?? "",
    turn: params.get("turn") ?? "",
    q: params.get("q") ?? "",
    quick,
    failure: params.get("failure") ?? "",
    route: params.get("route") ?? "",
    operation: params.get("operation") ?? "",
    minTtfr: cleanNumericText(params.get("minTtfr")),
    maxTtfr: cleanNumericText(params.get("maxTtfr")),
    minTtfa: cleanNumericText(params.get("minTtfa")),
    maxTtfa: cleanNumericText(params.get("maxTtfa")),
    comparePrev,
    granularity,
    cursor: params.get("cursor") ?? "",
    leftSpec: params.has("leftSpec") ? (params.get("leftSpec") ?? "") : DEFAULT_LEFT_SPEC,
    rightSpec: params.has("rightSpec") ? (params.get("rightSpec") ?? "") : DEFAULT_RIGHT_SPEC,
    zeroCols: zeroRaw === "1" || zeroRaw === "true",
  };
}

const SIMPLE_KEYS: ReadonlyArray<keyof UrlFilters> = [
  "flavor",
  "version",
  "entry",
  "device",
  "domain",
  "turn",
  "q",
  "failure",
  "route",
  "operation",
  "minTtfr",
  "maxTtfr",
  "minTtfa",
  "maxTtfa",
  "cursor",
];

function isDefaultLike(filters: UrlFilters): UrlFilters {
  const out: UrlFilters = { ...filters };
  for (const key of SIMPLE_KEYS) {
    if (!out[key]) out[key] = DEFAULT_FILTERS[key] as never;
  }
  if (out.range !== "custom") {
    out.from = null;
    out.to = null;
  } else if (!validWindow(out.from, out.to)) {
    out.range = DEFAULT_RANGE;
    out.from = null;
    out.to = null;
  }
  if (out.tab !== "turns") out.cursor = "";
  return out;
}

/** Serializes only non-default values, in a stable human-friendly order. */
export function filtersToSearch(filters: UrlFilters): string {
  const f = isDefaultLike(filters);
  const params = new URLSearchParams();
  if (f.tab !== DEFAULT_TAB) params.set("tab", f.tab);
  if (f.range !== DEFAULT_RANGE) params.set("range", f.range);
  if (f.range === "custom" && f.from != null && f.to != null) {
    params.set("from", String(f.from));
    params.set("to", String(f.to));
  }
  for (const key of SIMPLE_KEYS) {
    const value = f[key];
    if (typeof value === "string" && value) params.set(key, value);
  }
  if (f.quick !== "all") params.set("quick", f.quick);
  if (!f.comparePrev) params.set("comparePrev", "0");
  if (f.granularity) params.set("granularity", f.granularity);
  if (f.leftSpec !== DEFAULT_LEFT_SPEC) params.set("leftSpec", f.leftSpec);
  if (f.rightSpec !== DEFAULT_RIGHT_SPEC) params.set("rightSpec", f.rightSpec);
  if (f.zeroCols) params.set("zero", "1");
  return params.toString();
}

/**
 * Applies a patch, normalizing time-window and tab-coupled state:
 * preset ranges drop from/to; invalid custom windows fall back to 24h; cursor only lives on turns.
 */
export function applyFilterPatch(current: UrlFilters, patch: Partial<UrlFilters>): UrlFilters {
  const next: UrlFilters = { ...current, ...patch };
  if (patch.range && patch.range !== "custom" && !("from" in patch) && !("to" in patch)) {
    next.from = null;
    next.to = null;
  }
  if (next.range !== "custom") {
    next.from = null;
    next.to = null;
  } else if (!validWindow(next.from, next.to)) {
    if (patch.range === "custom" || "from" in patch || "to" in patch) {
      next.range = DEFAULT_RANGE;
      next.from = null;
      next.to = null;
    } else {
      // An already-broken custom state should not persist.
      next.range = DEFAULT_RANGE;
      next.from = null;
      next.to = null;
    }
  }
  if (next.tab !== "turns") next.cursor = "";
  return next;
}

export function resolveWindow(
  filters: Pick<UrlFilters, "range" | "from" | "to">,
  anchorMs: number,
): TimeWindow {
  if (filters.range === "custom" && validWindow(filters.from, filters.to)) {
    return { from: filters.from as number, to: filters.to as number };
  }
  const duration = filters.range === "custom" ? RANGE_MS["24h"] : RANGE_MS[filters.range];
  const to = Math.max(1, Math.floor(anchorMs));
  return { from: to - duration, to };
}

export function hasScopeFilters(filters: UrlFilters): boolean {
  return (
    filters.range !== DEFAULT_RANGE ||
    filters.range === "custom" ||
    Boolean(
      filters.flavor ||
        filters.version ||
        filters.entry ||
        filters.device ||
        filters.domain ||
        filters.q ||
        filters.quick !== "all" ||
        filters.failure ||
        filters.route ||
        filters.operation ||
        filters.minTtfr ||
        filters.maxTtfr ||
        filters.minTtfa ||
        filters.maxTtfa,
    )
  );
}

export function autoGranularity(from: number, to: number): Granularity {
  const span = Math.max(1, to - from);
  if (span <= 3 * 60 * 60 * 1000) return "5m";
  if (span <= 3 * 24 * 60 * 60 * 1000) return "1h";
  return "1d";
}

export function granularityMs(granularity: Granularity): number {
  if (granularity === "5m") return 5 * 60 * 1000;
  if (granularity === "1h") return 60 * 60 * 1000;
  return 24 * 60 * 60 * 1000;
}

export const SLICE_FIELDS = ["flavor", "version", "entry", "device", "domain"] as const;
export type SliceField = (typeof SLICE_FIELDS)[number];
export const SLICE_FIELD_LABELS: Readonly<Record<SliceField, string>> = {
  flavor: "渠道",
  version: "版本",
  entry: "入口",
  device: "设备",
  domain: "业务域",
};

export interface SliceSpec {
  field: SliceField;
  value: string;
}

export function parseSliceSpec(spec: string): SliceSpec | null {
  const trimmed = spec.trim();
  const index = trimmed.search(/[:=]/);
  if (index <= 0) return null;
  const field = trimmed.slice(0, index);
  const value = trimmed.slice(index + 1).trim();
  if (!value || !SLICE_FIELDS.includes(field as SliceField)) return null;
  return { field: field as SliceField, value };
}

export function buildSliceSpec(field: SliceField, value: string): string {
  const trimmed = value.trim();
  return trimmed ? `${field}:${trimmed}` : "";
}
