import { fetchJson, authHeaders, apiErrorFromResponse } from "./fetchJson";
import type { TimeWindow, UrlFilters } from "./filters";

const BASE = "/api/v2/telemetry";

export interface LatencyStat {
  count: number;
  p50Ms: number | null;
  p95Ms: number | null;
  p99Ms: number | null;
  invalidCount?: number;
}

export interface LatencyOverview {
  ttfr: LatencyStat;
  ttfa: LatencyStat;
  localNluMs: LatencyStat;
  cloudAsrMs: LatencyStat;
  llmTotalMs: LatencyStat;
  llmTtftMs: LatencyStat;
  arbiterWaitMs: LatencyStat;
  ttsSynthMs: LatencyStat;
  ttsStartupMs: LatencyStat;
}

export interface DomainHealth {
  total: number;
  abnormal: number;
  successRate: number | null;
  ttfrP95Ms: number | null;
  ttfaP95Ms: number | null;
}

export interface OverviewComparison {
  previousTotalTurns: number;
  previousAbnormalTurns: number;
  previousAbnormalRate: number | null;
  abnormalRateDelta: number | null;
  currentTtfrP95Ms: number | null;
  previousTtfrP95Ms: number | null;
  currentTtfaP95Ms: number | null;
  previousTtfaP95Ms: number | null;
}

export interface AvailableFilters {
  devices: string[];
  versions: string[];
  flavors: string[];
}

export interface OverviewResponse {
  from: number;
  to: number;
  asOfMs: number;
  metricVersion: string;
  totalTurns: number;
  abnormalTurns: number;
  abnormalRate: number | null;
  missingTerminalTurns: number;
  failureBreakdown: Record<string, number>;
  latency: LatencyOverview;
  routes: Record<string, number>;
  cloudRoutes: Record<string, number>;
  cache: { hit: number; miss: number; mixed: number; absent: number; hitRate: number | null };
  bargeIn: Record<string, number>;
  entryTypes: Record<string, number>;
  flavors: Record<string, number>;
  domains: Record<string, DomainHealth>;
  dataQuality: {
    missingEndTurns: number;
    badPayloadTurns: number;
    lateEventTurns: number;
    clockSkewP50Ms: number | null;
    clockSkewP95Ms: number | null;
  };
  completeness: {
    receivedTurns: number;
    seqDelta: number;
    droppedJson: number;
    droppedAudio: number;
    rate: number | null;
  };
  availableFilters: AvailableFilters;
  comparison: OverviewComparison | null;
}

export interface TrendBucket {
  bucketStartMs: number;
  totalTurns: number;
  abnormalTurns: number;
  abnormalRate: number | null;
  ttfrCount: number;
  ttfrP50Ms: number | null;
  ttfrP95Ms: number | null;
  ttfaCount: number;
  ttfaP50Ms: number | null;
  ttfaP95Ms: number | null;
  failArbiter: number;
  failExecution: number;
  failPlayback: number;
  failTimeout: number;
  routeCloudWon: number;
  routeLocalPriority: number;
  routeFallback: number;
  missingEnd: number;
  lateEventTurns: number;
  badPayloadTurns: number;
}

export interface TrendsResponse {
  from: number;
  to: number;
  granularity: "5m" | "1h" | "1d";
  asOfMs: number;
  buckets: TrendBucket[];
}

export interface TurnSummary {
  turnId: string;
  sessionId?: string | null;
  deviceId?: string | null;
  deviceModel?: string | null;
  appFlavor?: string | null;
  appVersion?: string | null;
  configVersion?: string | null;
  entryType?: string | null;
  domain?: string | null;
  operationId?: string | null;
  startEpochMs: number;
  endEpochMs?: number | null;
  bucket5m?: number | null;
  arbiterState?: string | null;
  executionState?: string | null;
  playbackState?: string | null;
  primaryFailure?: string | null;
  finalRoute?: string | null;
  cloudRoute?: string | null;
  ttsCacheState?: string | null;
  bargeInType?: string | null;
  ttfrMs?: number | null;
  ttfaMs?: number | null;
  localNluMs?: number | null;
  cloudAsrMs?: number | null;
  llmTotalMs?: number | null;
  llmTtftMs?: number | null;
  arbiterWaitMs?: number | null;
  ttsSynthMs?: number | null;
  ttsStartupMs?: number | null;
  latencyState?: string | null;
  hasLateEvent?: boolean;
  hasBadPayload?: boolean;
  hasConflict?: boolean;
  clockSkewMs?: number | null;
  asrCloud?: string | null;
  asrLocal?: string | null;
  replyText?: string | null;
  audioPath?: string | null;
  revision?: number;
  createdMs?: number | null;
  updatedMs?: number | null;
}

export interface TurnEventV2 {
  id: number;
  eventUid?: string;
  turnId?: string | null;
  sessionId?: string | null;
  deviceId?: string | null;
  spanId?: string | null;
  parentSpanId?: string | null;
  emitter?: string;
  stage: string;
  phase?: string;
  eventEpochMs: number;
  deviceMonoMs?: number | null;
  durationMs?: number | null;
  level?: string;
  result?: string | null;
  reason?: string | null;
  domain?: string | null;
  operationId?: string | null;
  payload?: Record<string, unknown> | null;
  receivedMs?: number;
}

export interface DomainOperation {
  operationUid?: string;
  turnId?: string | null;
  deviceId?: string;
  appFlavor?: string;
  appVersion?: string;
  domain?: string;
  operationName?: string;
  outcome?: string;
  durationMs?: number | null;
  finishedEpochMs?: number;
  createdMs?: number;
}

export interface TurnDetailResponse {
  fact: TurnSummary;
  events: TurnEventV2[];
  domainOperations: DomainOperation[];
}

export interface TurnsResponse {
  items: TurnSummary[];
  total: number;
  nextCursor: string | null;
}

export interface NavigationSample {
  operationUid?: string;
  turnId?: string | null;
  outcome?: string;
  durationMs?: number | null;
  finishedEpochMs?: number;
}

export interface NavigationOperationStats {
  operation: string;
  total: number;
  successRate: number | null;
  outcomes: Record<string, number>;
  failureCount: number;
  timeoutCount: number;
  rateLimitedCount: number;
  p50Ms: number | null;
  p95Ms: number | null;
  sampleTurnIds: string[];
  sampleOperationUids?: string[];
  samples: NavigationSample[];
}

export interface NavigationResponse {
  from: number;
  to: number;
  operations: NavigationOperationStats[];
  handshakes: Record<string, number>;
}

export interface CompareMetrics {
  totalTurns: number;
  abnormalTurns: number;
  abnormalRate: number | null;
  ttfrN: number;
  ttfrP50Ms: number | null;
  ttfrP95Ms: number | null;
  ttfaN: number;
  ttfaP50Ms: number | null;
  ttfaP95Ms: number | null;
  localDirectRate: number | null;
  cacheHitRate: number | null;
}

export interface CompareSide {
  spec: string;
  n: number;
  metrics: CompareMetrics;
}

export interface CompareRow {
  key: string;
  label: string;
  left: number | null;
  right: number | null;
  delta: number | null;
  leftN?: number | null;
  rightN?: number | null;
}

export type Distribution = Record<string, Record<string, number>>;

export interface CompareComparability {
  comparable: boolean;
  warnings: string[];
  leftDistribution?: Distribution;
  rightDistribution?: Distribution;
}

export interface CompareResponse {
  from: number;
  to: number;
  left: CompareSide;
  right: CompareSide;
  rows: CompareRow[];
  comparability: CompareComparability;
}

export interface DiagnosticWindowResponse {
  deviceId?: string;
  durationMs?: number;
  activeDevices?: unknown[];
}

function optionalNumber(raw: string): string {
  const trimmed = raw.trim();
  if (!trimmed) return "";
  if (!/^\d+(\.\d+)?$/.test(trimmed)) return "";
  return trimmed;
}

function setIf(params: URLSearchParams, key: string, value: string | null | undefined): void {
  if (value != null && value !== "") params.set(key, value);
}

function appendCommon(
  params: URLSearchParams,
  filters: UrlFilters,
  window: TimeWindow,
  options: { domain?: boolean } = {},
): void {
  params.set("from", String(window.from));
  params.set("to", String(window.to));
  setIf(params, "flavor", filters.flavor);
  setIf(params, "version", filters.version);
  setIf(params, "entry", filters.entry);
  setIf(params, "device", filters.device);
  if (options.domain !== false) setIf(params, "domain", filters.domain);
}

export function buildOverviewParams(
  filters: UrlFilters,
  window: TimeWindow,
  comparePrev: boolean,
): URLSearchParams {
  const params = new URLSearchParams();
  appendCommon(params, filters, window);
  params.set("comparePrev", comparePrev ? "true" : "false");
  return params;
}

export function buildOptionsParams(window: TimeWindow): URLSearchParams {
  const params = new URLSearchParams();
  params.set("from", String(window.from));
  params.set("to", String(window.to));
  params.set("comparePrev", "false");
  return params;
}

export function buildTrendsParams(
  filters: UrlFilters,
  window: TimeWindow,
  granularity: "5m" | "1h" | "1d",
): URLSearchParams {
  const params = new URLSearchParams();
  appendCommon(params, filters, window);
  params.set("granularity", granularity);
  return params;
}

export function buildTurnsParams(
  filters: UrlFilters,
  window: TimeWindow,
  cursorOverride?: string | null,
  limit = 50,
): URLSearchParams {
  const params = new URLSearchParams();
  appendCommon(params, filters, window);
  setIf(params, "q", filters.q.trim());
  setIf(params, "failure", filters.failure);
  setIf(params, "route", filters.route);
  setIf(params, "operation", filters.operation.trim());
  setIf(params, "minTtfr", optionalNumber(filters.minTtfr));
  setIf(params, "maxTtfr", optionalNumber(filters.maxTtfr));
  setIf(params, "minTtfa", optionalNumber(filters.minTtfa));
  setIf(params, "maxTtfa", optionalNumber(filters.maxTtfa));
  const quick = filters.quick;
  if (quick === "abnormal") params.set("abnormal", "true");
  else if (quick === "fallback") params.set("route", "local_fallback_timeout");
  else if (quick === "slow" && !filters.minTtfr) params.set("minTtfr", "800");
  const cursor = cursorOverride === undefined ? filters.cursor : cursorOverride;
  setIf(params, "cursor", cursor);
  params.set("limit", String(Math.min(200, Math.max(1, Math.trunc(limit)))));
  return params;
}

export function buildNavigationParams(filters: UrlFilters, window: TimeWindow): URLSearchParams {
  const params = new URLSearchParams();
  params.set("from", String(window.from));
  params.set("to", String(window.to));
  setIf(params, "device", filters.device);
  setIf(params, "flavor", filters.flavor);
  setIf(params, "version", filters.version);
  return params;
}

export function buildCompareParams(
  window: TimeWindow,
  leftSpec: string,
  rightSpec: string,
): URLSearchParams {
  const params = new URLSearchParams();
  params.set("from", String(window.from));
  params.set("to", String(window.to));
  params.set("leftSpec", leftSpec);
  params.set("rightSpec", rightSpec);
  return params;
}

export function fetchOverview(
  params: URLSearchParams,
  token: string,
  signal?: AbortSignal,
): Promise<OverviewResponse> {
  return fetchJson<OverviewResponse>(`${BASE}/overview?${params.toString()}`, { token, signal });
}

export function fetchTrends(
  params: URLSearchParams,
  token: string,
  signal?: AbortSignal,
): Promise<TrendsResponse> {
  return fetchJson<TrendsResponse>(`${BASE}/trends?${params.toString()}`, { token, signal });
}

export function fetchTurns(
  params: URLSearchParams,
  token: string,
  signal?: AbortSignal,
): Promise<TurnsResponse> {
  return fetchJson<TurnsResponse>(`${BASE}/turns?${params.toString()}`, { token, signal });
}

export function fetchTurnDetail(
  turnId: string,
  token: string,
  signal?: AbortSignal,
): Promise<TurnDetailResponse> {
  return fetchJson<TurnDetailResponse>(
    `${BASE}/turns/${encodeURIComponent(turnId)}?includeRaw=true`,
    { token, signal },
  );
}

export function fetchNavigation(
  params: URLSearchParams,
  token: string,
  signal?: AbortSignal,
): Promise<NavigationResponse> {
  return fetchJson<NavigationResponse>(`${BASE}/domains/navigation?${params.toString()}`, {
    token,
    signal,
  });
}

export function fetchCompare(
  params: URLSearchParams,
  token: string,
  signal?: AbortSignal,
): Promise<CompareResponse> {
  return fetchJson<CompareResponse>(`${BASE}/compare?${params.toString()}`, { token, signal });
}

export function openDiagnosticWindow(
  deviceId: string,
  token: string,
  signal?: AbortSignal,
  durationMs = 300_000,
): Promise<DiagnosticWindowResponse> {
  const params = new URLSearchParams({ deviceId, durationMs: String(durationMs) });
  return fetchJson<DiagnosticWindowResponse>(
    `/api/telemetry/audio/diagnostic?${params.toString()}`,
    { token, signal, method: "POST" },
  );
}

export function closeDiagnosticWindow(
  deviceId: string,
  token: string,
  signal?: AbortSignal,
): Promise<DiagnosticWindowResponse> {
  const params = new URLSearchParams({ deviceId });
  return fetchJson<DiagnosticWindowResponse>(
    `/api/telemetry/audio/diagnostic?${params.toString()}`,
    { token, signal, method: "DELETE" },
  );
}

export function audioPathUrl(audioPath: string): string {
  return `/api/telemetry/audio/${encodeURIComponent(audioPath)}`;
}

/** Admin-only audio download using the header token (never a query token). */
export async function fetchAudioBlob(
  audioPath: string,
  token: string,
  signal?: AbortSignal,
): Promise<Blob> {
  let response: Response;
  try {
    response = await fetch(audioPathUrl(audioPath), {
      method: "GET",
      signal,
      cache: "no-store",
      credentials: "same-origin",
      headers: authHeaders(token),
    });
  } catch (error) {
    if (signal?.aborted) throw error;
    throw error;
  }
  if (!response.ok) throw await apiErrorFromResponse(response);
  return response.blob();
}
