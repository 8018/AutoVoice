import { useMemo } from "react";
import {
  APP_FLAVORS,
  DOMAINS,
  ENTRY_TYPES,
  NAVIGATION_OPERATIONS,
  NAVIGATION_OUTCOMES,
} from "../generated/schemaV2";
import {
  buildCompareParams,
  buildNavigationParams,
  buildOverviewParams,
  fetchCompare,
  fetchNavigation,
  fetchOverview,
  type AvailableFilters,
  type CompareResponse,
  type CompareRow,
  type NavigationOperationStats,
  type NavigationResponse,
  type NavigationSample,
  type OverviewResponse,
} from "../lib/api";
import {
  SLICE_FIELDS,
  SLICE_FIELD_LABELS,
  buildSliceSpec,
  parseSliceSpec,
  type SliceField,
  type TimeWindow,
  type UrlFilters,
} from "../lib/filters";
import type { ApiError } from "../lib/fetchJson";
import {
  formatCount,
  formatDateTime,
  formatMs,
  formatPercent,
  formatShare,
  formatSignedMs,
  formatSignedPercentPoints,
} from "../lib/format";
import {
  labelDomain,
  labelEntry,
  labelFlavor,
  labelNavigationOperation,
  labelNavigationOutcome,
} from "../lib/labels";
import { useApiQuery } from "../hooks/useApiQuery";
import { ApiErrorView, EmptyState, LoadingState } from "./StateViews";

interface Props {
  filters: UrlFilters;
  window: TimeWindow;
  token: string;
  update: (patch: Partial<UrlFilters>, options?: { replace?: boolean }) => void;
  refreshNonce?: number;
  onAuth?: () => void;
  availableFilters?: AvailableFilters;
}

interface NormalizedOperation {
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
  samples: NavigationSample[];
}

const HANDSHAKE_KEYS = ["navigation_proposal_v1", "legacy", "declined"] as const;
const HANDSHAKE_LABELS: Readonly<Record<string, string>> = {
  navigation_proposal_v1: "新协议 navigation_proposal_v1",
  legacy: "旧协议 legacy",
  declined: "被拒绝 declined",
};

const COMPARE_FALLBACK_LABELS: Readonly<Record<string, string>> = {
  abnormalRate: "明确异常率",
  ttfrP50Ms: "TTFR P50",
  ttfrP95Ms: "TTFR P95",
  ttfaP50Ms: "TTFA P50",
  ttfaP95Ms: "TTFA P95",
  localDirectRate: "本地直出率",
  cacheHitRate: "缓存命中率",
};

const RATE_KEYS = new Set(["abnormalRate", "localDirectRate", "cacheHitRate"]);

function normalizeNavigation(data: NavigationResponse | undefined): NormalizedOperation[] {
  const byOperation = new Map<string, NavigationOperationStats>();
  for (const operation of data?.operations ?? []) byOperation.set(operation.operation, operation);
  return NAVIGATION_OPERATIONS.map((operationName) => {
    const source = byOperation.get(operationName);
    const outcomes: Record<string, number> = {};
    for (const outcome of NAVIGATION_OUTCOMES) {
      outcomes[outcome] = Number(source?.outcomes?.[outcome] ?? 0) || 0;
    }
    return {
      operation: operationName,
      total: Number(source?.total ?? 0) || 0,
      successRate: source?.successRate ?? null,
      outcomes,
      failureCount: Number(source?.failureCount ?? 0) || 0,
      timeoutCount: Number(source?.timeoutCount ?? 0) || 0,
      rateLimitedCount: Number(source?.rateLimitedCount ?? 0) || 0,
      p50Ms: source?.p50Ms ?? null,
      p95Ms: source?.p95Ms ?? null,
      sampleTurnIds: source?.sampleTurnIds ?? [],
      samples: source?.samples ?? [],
    };
  });
}

function sampleFor(operation: NormalizedOperation, kind: "failure" | "timeout" | "rateLimited" | "any"): string | null {
  const withTurn = operation.samples.filter(
    (sample): sample is NavigationSample & { turnId: string } =>
      typeof sample.turnId === "string" && sample.turnId.length > 0,
  );
  if (kind === "timeout") {
    return (
      withTurn.find((sample) => sample.outcome === "timeout")?.turnId ??
      withTurn[0]?.turnId ??
      operation.sampleTurnIds[0] ??
      null
    );
  }
  if (kind === "failure") {
    return (
      withTurn.find((sample) => sample.outcome === "failed")?.turnId ??
      withTurn.find(
        (sample) => sample.outcome && !["succeeded", "accepted", "handed_off"].includes(sample.outcome),
      )?.turnId ??
      withTurn[0]?.turnId ??
      operation.sampleTurnIds[0] ??
      null
    );
  }
  return withTurn[0]?.turnId ?? operation.sampleTurnIds[0] ?? null;
}

function sampleEntries(operation: NormalizedOperation): Array<{ turnId: string; outcome: string }> {
  const seen = new Set<string>();
  const entries: Array<{ turnId: string; outcome: string }> = [];
  for (const sample of operation.samples) {
    if (!sample.turnId || seen.has(sample.turnId)) continue;
    seen.add(sample.turnId);
    entries.push({ turnId: sample.turnId, outcome: sample.outcome ?? "" });
  }
  for (const turnId of operation.sampleTurnIds) {
    if (!turnId || seen.has(turnId)) continue;
    seen.add(turnId);
    entries.push({ turnId, outcome: "" });
  }
  return entries;
}

function formatCompareValue(key: string, value: number | null): string {
  if (value == null) return "—";
  if (RATE_KEYS.has(key)) return formatPercent(value);
  if (key.endsWith("Ms")) return formatMs(value);
  return formatCount(value);
}

function formatCompareDelta(key: string, delta: number | null): string {
  if (delta == null) return "—";
  if (RATE_KEYS.has(key)) return formatSignedPercentPoints(delta);
  if (key.endsWith("Ms")) return formatSignedMs(delta);
  return `${delta > 0 ? "+" : ""}${formatCount(delta)}`;
}

function rowSampleCounts(row: CompareRow, side: "left" | "right", data: CompareResponse): number | null {
  const explicit = side === "left" ? row.leftN : row.rightN;
  if (explicit != null) return explicit;
  const metrics = side === "left" ? data.left.metrics : data.right.metrics;
  if (row.key.startsWith("ttfr")) return metrics?.ttfrN ?? null;
  if (row.key.startsWith("ttfa")) return metrics?.ttfaN ?? null;
  return data[side]?.n ?? null;
}

function SliceEditor({
  side,
  label,
  spec,
  onChange,
  optionValues,
}: {
  side: "left" | "right";
  label: string;
  spec: string;
  onChange: (spec: string) => void;
  optionValues: Record<SliceField, string[]>;
}) {
  const parsed = parseSliceSpec(spec);
  const field: SliceField = parsed?.field ?? "flavor";
  const value = parsed?.value ?? "";
  const values = Array.from(new Set([...(optionValues[field] ?? []), ...(value ? [value] : [])]));
  return (
    <div className="slice-editor">
      <div className="slice-side-label">{label}</div>
      <div className="slice-inputs">
        <label className="field">
          <span>切片维度</span>
          <select
            className="select"
            aria-label={`${label}切片维度`}
            data-side={side}
            value={field}
            onChange={(event) =>
              onChange(buildSliceSpec(event.target.value as SliceField, optionValues[event.target.value as SliceField]?.[0] ?? ""))
            }
          >
            {SLICE_FIELDS.map((candidate) => (
              <option key={candidate} value={candidate}>
                {SLICE_FIELD_LABELS[candidate]} ({candidate})
              </option>
            ))}
          </select>
        </label>
        <label className="field">
          <span>切片取值</span>
          <select
            className="select"
            aria-label={`${label}切片取值`}
            data-side={side}
            value={value}
            onChange={(event) => onChange(buildSliceSpec(field, event.target.value))}
          >
            <option value="">请选择…</option>
            {values.map((candidate) => (
              <option key={candidate} value={candidate}>
                {field === "flavor"
                  ? labelFlavor(candidate)
                  : field === "entry"
                    ? labelEntry(candidate)
                    : field === "domain"
                      ? labelDomain(candidate)
                      : candidate}
              </option>
            ))}
          </select>
        </label>
      </div>
      <div className="slice-spec mono">
        {parsed ? spec : spec ? `无效切片：${spec}（需为 flavor:open 这类 field:value）` : "尚未选择"}
      </div>
    </div>
  );
}

function ComparePanel({
  data,
  error,
  loading,
  onRetry,
  onAuth,
}: {
  data: CompareResponse | undefined;
  error: ApiError | undefined;
  loading: boolean;
  onRetry: () => void;
  onAuth?: () => void;
}) {
  if (error) return <ApiErrorView error={error} onRetry={onRetry} onAuth={onAuth} compact />;
  if (!data) return <LoadingState label={loading ? "正在计算两个切片的对比…" : "请选择有效的两侧切片"} />;
  const comparable = data.comparability?.comparable !== false;
  const warnings = data.comparability?.warnings ?? [];
  const left = data.left;
  const right = data.right;
  const rows = data.rows ?? [];
  const leftDistribution = data.comparability?.leftDistribution;
  const rightDistribution = data.comparability?.rightDistribution;
  const strataKeys = ["entry", "device"].filter(
    (key) => leftDistribution?.[key] || rightDistribution?.[key],
  );
  const strataValues: Record<string, string[]> = {};
  for (const stratum of strataKeys) {
    strataValues[stratum] = Array.from(
      new Set([
        ...Object.keys(leftDistribution?.[stratum] ?? {}),
        ...Object.keys(rightDistribution?.[stratum] ?? {}),
      ]),
    ).sort();
  }

  return (
    <div className="compare-result">
      <div className="compare-summary-line">
        <span className={`pill ${comparable ? "pill-success" : "pill-warning"}`}>
          {comparable ? "样本分层可比" : "样本分层不可比，仅供描述性参考"}
        </span>
        <span className="pill pill-muted">左侧 n = {formatCount(left.n)}</span>
        <span className="pill pill-muted">右侧 n = {formatCount(right.n)}</span>
        {left.n < 20 || right.n < 20 ? <span className="pill pill-warning">小样本 n&lt;20</span> : null}
      </div>
      {warnings.length > 0 ? (
        <ul className="warning-list" role="status" aria-label="可比性警告">
          {warnings.map((warning, index) => (
            <li key={`${warning}-${index}`}>{warning}</li>
          ))}
        </ul>
      ) : null}
      <div className="table-wrap">
        <table className="data-table compare-table" aria-label="切片对比表">
          <thead>
            <tr>
              <th>指标</th>
              <th className="num">
                左侧 <span className="mono">{left.spec}</span>
              </th>
              <th className="num">
                右侧 <span className="mono">{right.spec}</span>
              </th>
              <th className="num">Δ（左 − 右）</th>
              <th className="num">样本 n1 / n2</th>
            </tr>
          </thead>
          <tbody>
            {rows.map((row) => (
              <tr key={row.key}>
                <td>
                  {row.label || COMPARE_FALLBACK_LABELS[row.key] || row.key}
                  <div className="cell-sub mono">{row.key}</div>
                </td>
                <td className="num mono">{formatCompareValue(row.key, row.left)}</td>
                <td className="num mono">{formatCompareValue(row.key, row.right)}</td>
                <td className="num mono">{formatCompareDelta(row.key, row.delta)}</td>
                <td className="num mono muted">
                  {formatCount(rowSampleCounts(row, "left", data))} /{" "}
                  {formatCount(rowSampleCounts(row, "right", data))}
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
      {rows.length === 0 ? (
        <EmptyState title="对比接口没有返回指标行" hint="请稍后重试或检查服务端 /compare 实现。" />
      ) : null}
      {strataKeys.length > 0 ? (
        <details className="strata-details">
          <summary>查看分层构成（入口 / 设备）与可比性依据</summary>
          <div className="strata-grid">
            {strataKeys.map((stratum) => (
              <table className="data-table strata-table" key={stratum}>
                <caption>{stratum === "entry" ? "入口构成" : "设备构成"}</caption>
                <thead>
                  <tr>
                    <th>{stratum === "entry" ? "入口" : "设备"}</th>
                    <th className="num">左侧</th>
                    <th className="num">右侧</th>
                  </tr>
                </thead>
                <tbody>
                  {strataValues[stratum].map((value) => {
                    const leftValue = leftDistribution?.[stratum]?.[value] ?? 0;
                    const rightValue = rightDistribution?.[stratum]?.[value] ?? 0;
                    return (
                      <tr key={value}>
                        <td>
                          {stratum === "entry" ? labelEntry(value) : value}
                        </td>
                        <td className="num">
                          {formatCount(leftValue)}{" "}
                          <span className="muted">({formatShare(leftValue, left.n)})</span>
                        </td>
                        <td className="num">
                          {formatCount(rightValue)}{" "}
                          <span className="muted">({formatShare(rightValue, right.n)})</span>
                        </td>
                      </tr>
                    );
                  })}
                </tbody>
              </table>
            ))}
          </div>
        </details>
      ) : null}
    </div>
  );
}

/**
 * Domains & Releases: full 13×11 navigation quality table with drillable samples, handshakes,
 * other domain health cards, and a statistically explicit two-slice comparison panel.
 */
export default function DomainsAndCompare({
  filters,
  window,
  token,
  update,
  refreshNonce = 0,
  onAuth,
  availableFilters,
}: Props) {
  const navParams = buildNavigationParams(filters, window);
  const navKey = `nav?${navParams.toString()}|refresh:${refreshNonce}|token:${token}`;
  const navQuery = useApiQuery<NavigationResponse>(
    navKey,
    (signal) => fetchNavigation(navParams, token, signal),
  );

  const overviewFilters: UrlFilters = useMemo(() => ({ ...filters, domain: "" }), [filters]);
  const overviewParams = buildOverviewParams(overviewFilters, window, false);
  const overviewKey = `domains-overview?${overviewParams.toString()}|refresh:${refreshNonce}|token:${token}`;
  const overviewQuery = useApiQuery<OverviewResponse>(
    overviewKey,
    (signal) => fetchOverview(overviewParams, token, signal),
  );

  const leftSpec = filters.leftSpec;
  const rightSpec = filters.rightSpec;
  const leftValid = parseSliceSpec(leftSpec) != null;
  const rightValid = parseSliceSpec(rightSpec) != null;
  const compareEnabled = leftValid && rightValid;
  const compareParams = buildCompareParams(window, leftSpec, rightSpec);
  const compareKey = `compare?${compareParams.toString()}|refresh:${refreshNonce}|token:${token}`;
  const compareQuery = useApiQuery<CompareResponse>(
    compareKey,
    (signal) => fetchCompare(compareParams, token, signal),
    { enabled: compareEnabled },
  );

  const navOperations = useMemo(() => normalizeNavigation(navQuery.data), [navQuery.data]);
  const zeroColumns = useMemo(
    () =>
      NAVIGATION_OUTCOMES.filter((outcome) =>
        navOperations.every((operation) => (operation.outcomes[outcome] ?? 0) === 0),
      ),
    [navOperations],
  );
  const visibleOutcomes = filters.zeroCols
    ? NAVIGATION_OUTCOMES
    : NAVIGATION_OUTCOMES.filter((outcome) => !zeroColumns.includes(outcome));
  const navTotal = navOperations.reduce((sum, operation) => sum + operation.total, 0);
  const handshakes = navQuery.data?.handshakes ?? {};
  const handshakeExtras = Object.keys(handshakes).filter(
    (key) => !(HANDSHAKE_KEYS as readonly string[]).includes(key),
  );

  const sliceOptions: Record<SliceField, string[]> = {
    flavor: [...APP_FLAVORS],
    version: availableFilters?.versions ?? [],
    entry: [...ENTRY_TYPES],
    device: availableFilters?.devices ?? [],
    domain: [...DOMAINS],
  };
  const versions = availableFilters?.versions ?? [];

  function goTurn(turnId: string): void {
    update({ tab: "turns", turn: turnId, cursor: "", failure: "", route: "", quick: "all" });
  }

  function changeSpec(side: "left" | "right", spec: string): void {
    update(side === "left" ? { leftSpec: spec } : { rightSpec: spec });
  }

  const domainEntries = DOMAINS.filter((domain) => overviewQuery.data?.domains?.[domain] != null);

  return (
    <div className="domains">
      <section className="card navigation-panel" aria-label="导航专项质量">
        <div className="section-head">
          <div>
            <h2 className="card-title">导航专项 · 13 操作 × 11 结果</h2>
            <p className="card-subtitle">
              窗口 {formatDateTime(window.from)} → {formatDateTime(window.to)}（半开）· 导航专项仅应用设备 /
              渠道 / 版本筛选（入口与业务域不适用）
            </p>
          </div>
          <span className="muted">
            操作总计 {formatCount(navTotal)} 条 · 固定展示 schema 全量 13 个操作、11 个结果
          </span>
        </div>
        {(filters.device || filters.flavor || filters.version) && (
          <div className="applied-chips">
            <span className="muted">本次导航专项筛选：</span>
            {filters.flavor ? <span className="stat-chip">渠道 {labelFlavor(filters.flavor)}</span> : null}
            {filters.version ? <span className="stat-chip">版本 {filters.version}</span> : null}
            {filters.device ? <span className="stat-chip">设备 {filters.device}</span> : null}
          </div>
        )}

        {navQuery.error ? (
          <ApiErrorView error={navQuery.error} onRetry={navQuery.reload} onAuth={onAuth} />
        ) : !navQuery.data || navQuery.key !== navKey ? (
          <LoadingState label="正在加载导航专项统计…" />
        ) : (
          <>
            <div className="nav-toolbar">
              <span className="muted">
                {zeroColumns.length > 0
                  ? `已折叠 ${zeroColumns.length} 个零值结果列；仍保留全部 13 个操作行。`
                  : "11 个结果列均有数据。"}
              </span>
              <button
                type="button"
                className="btn btn-sm"
                onClick={() => update({ zeroCols: !filters.zeroCols })}
                aria-expanded={filters.zeroCols}
              >
                {filters.zeroCols ? "折叠零值列" : `显示零值列 (${zeroColumns.length})`}
              </button>
            </div>
            <div className="table-wrap nav-table-wrap">
              <table className="data-table nav-table" aria-label="导航操作结果矩阵">
                <thead>
                  <tr>
                    <th>操作</th>
                    <th className="num">总数</th>
                    <th className="num">成功率</th>
                    <th className="num">失败</th>
                    <th className="num">超时</th>
                    <th className="num">限流</th>
                    <th className="num">P50</th>
                    <th className="num">P95</th>
                    {visibleOutcomes.map((outcome) => (
                      <th key={outcome} className="num outcome-col" title={outcome}>
                        {labelNavigationOutcome(outcome)}
                        <div className="cell-sub mono">{outcome}</div>
                      </th>
                    ))}
                    <th>代表轮次 / 失败样本（点击下钻瀑布流）</th>
                  </tr>
                </thead>
                <tbody>
                  {navOperations.map((operation) => {
                    const samples = sampleEntries(operation);
                    const failureTurn = sampleFor(operation, "failure");
                    const timeoutTurn = sampleFor(operation, "timeout");
                    const rateLimitTurn = sampleFor(operation, "rateLimited");
                    return (
                      <tr key={operation.operation} data-operation={operation.operation}>
                        <td className="nowrap">
                          <div className="cell-main">{labelNavigationOperation(operation.operation)}</div>
                          <div className="cell-sub mono">{operation.operation}</div>
                        </td>
                        <td className="num mono">{formatCount(operation.total)}</td>
                        <td className="num mono">{formatPercent(operation.successRate)}</td>
                        <td className="num">
                          {operation.failureCount > 0 && failureTurn ? (
                            <button
                              type="button"
                              className="num-link"
                              title={`查看失败样本轮次 ${failureTurn}`}
                              onClick={() => goTurn(failureTurn)}
                            >
                              {formatCount(operation.failureCount)}
                            </button>
                          ) : (
                            <span className="mono">{formatCount(operation.failureCount)}</span>
                          )}
                        </td>
                        <td className="num">
                          {operation.timeoutCount > 0 && timeoutTurn ? (
                            <button
                              type="button"
                              className="num-link"
                              title={`查看超时样本轮次 ${timeoutTurn}`}
                              onClick={() => goTurn(timeoutTurn)}
                            >
                              {formatCount(operation.timeoutCount)}
                            </button>
                          ) : (
                            <span className="mono">{formatCount(operation.timeoutCount)}</span>
                          )}
                        </td>
                        <td className="num">
                          {operation.rateLimitedCount > 0 && rateLimitTurn ? (
                            <button
                              type="button"
                              className="num-link"
                              title={`查看限流样本轮次 ${rateLimitTurn}`}
                              onClick={() => goTurn(rateLimitTurn)}
                            >
                              {formatCount(operation.rateLimitedCount)}
                            </button>
                          ) : (
                            <span className="mono">{formatCount(operation.rateLimitedCount)}</span>
                          )}
                        </td>
                        <td className="num mono">{formatMs(operation.p50Ms)}</td>
                        <td className="num mono">{formatMs(operation.p95Ms)}</td>
                        {visibleOutcomes.map((outcome) => (
                          <td key={outcome} className="num mono outcome-col">
                            {formatCount(operation.outcomes[outcome] ?? 0)}
                          </td>
                        ))}
                        <td className="nav-samples-cell">
                          {samples.length === 0 ? (
                            <span className="muted">—</span>
                          ) : (
                            <div className="sample-chips">
                              {samples.slice(0, 3).map((sample) => (
                                <button
                                  key={sample.turnId}
                                  type="button"
                                  className="sample-chip"
                                  onClick={() => goTurn(sample.turnId)}
                                  title={`打开轮次 ${sample.turnId}${
                                    sample.outcome ? `（${labelNavigationOutcome(sample.outcome)}）` : ""
                                  }`}
                                >
                                  <span className="mono">{sample.turnId}</span>
                                  {sample.outcome ? (
                                    <span className="muted"> · {labelNavigationOutcome(sample.outcome)}</span>
                                  ) : null}
                                </button>
                              ))}
                              {samples.length > 3 ? (
                                <details className="samples-more">
                                  <summary>另有 {samples.length - 3} 个样本</summary>
                                  <div className="sample-chips">
                                    {samples.slice(3).map((sample) => (
                                      <button
                                        key={sample.turnId}
                                        type="button"
                                        className="sample-chip"
                                        onClick={() => goTurn(sample.turnId)}
                                        title={`打开轮次 ${sample.turnId}${
                                          sample.outcome ? `（${labelNavigationOutcome(sample.outcome)}）` : ""
                                        }`}
                                      >
                                        <span className="mono">{sample.turnId}</span>
                                        {sample.outcome ? (
                                          <span className="muted"> · {labelNavigationOutcome(sample.outcome)}</span>
                                        ) : null}
                                      </button>
                                    ))}
                                  </div>
                                </details>
                              ) : null}
                            </div>
                          )}
                        </td>
                      </tr>
                    );
                  })}
                </tbody>
              </table>
            </div>
            <div className="handshakes" aria-label="导航协议握手分布">
              <span className="section-title-inline">协议握手分布</span>
              {HANDSHAKE_KEYS.map((key) => (
                <span className="handshake-chip" key={key}>
                  {HANDSHAKE_LABELS[key]} <b>{formatCount(handshakes[key] ?? 0)}</b>
                </span>
              ))}
              {handshakeExtras.map((key) => (
                <span className="handshake-chip" key={key}>
                  {key} <b>{formatCount(handshakes[key] ?? 0)}</b>
                </span>
              ))}
            </div>
          </>
        )}
      </section>

      <section className="card compare-panel" aria-label="版本与渠道对比">
        <div className="section-head">
          <div>
            <h2 className="card-title">版本 / 渠道对比（统计严谨视图）</h2>
            <p className="card-subtitle">
              选择两侧切片（flavor:open / version:1.4.1 / entry:wake / device:phone / domain:navigation）；
              固定窗口 {formatDateTime(window.from)} → {formatDateTime(window.to)}，Δ = 左 − 右。
            </p>
          </div>
          <div className="compare-presets">
            <button
              type="button"
              className="btn btn-sm"
              onClick={() => update({ leftSpec: "flavor:open", rightSpec: "flavor:iflytek" })}
            >
              渠道：Open vs 讯飞
            </button>
            <button
              type="button"
              className="btn btn-sm"
              disabled={versions.length < 2}
              title={versions.length < 2 ? "当前窗口可选版本不足两个" : undefined}
              onClick={() => update({ leftSpec: buildSliceSpec("version", versions[0]), rightSpec: buildSliceSpec("version", versions[1]) })}
            >
              按版本对比
            </button>
            <button
              type="button"
              className="btn btn-sm"
              onClick={() => update({ leftSpec: rightSpec, rightSpec: leftSpec })}
            >
              交换左右
            </button>
          </div>
        </div>
        <div className="slice-editors">
          <SliceEditor
            side="left"
            label="左侧"
            spec={leftSpec}
            onChange={(spec) => changeSpec("left", spec)}
            optionValues={sliceOptions}
          />
          <div className="slice-vs" aria-hidden="true">
            VS
          </div>
          <SliceEditor
            side="right"
            label="右侧"
            spec={rightSpec}
            onChange={(spec) => changeSpec("right", spec)}
            optionValues={sliceOptions}
          />
        </div>
        {!compareEnabled ? (
          <div className="notice notice-warn" role="status">
            请为左右两侧选择有效的切片取值后再对比（格式示例：flavor:open）。
          </div>
        ) : compareQuery.error ? (
          <ApiErrorView error={compareQuery.error} onRetry={compareQuery.reload} onAuth={onAuth} />
        ) : compareQuery.data && compareQuery.key === compareKey ? (
          <ComparePanel
            data={compareQuery.data}
            error={undefined}
            loading={false}
            onRetry={compareQuery.reload}
            onAuth={onAuth}
          />
        ) : (
          <LoadingState label="正在计算两个切片的对比…" />
        )}
      </section>

      <section className="card domain-health-panel" aria-label="其他业务域健康">
        <div className="section-head">
          <div>
            <h2 className="card-title">其他业务域健康</h2>
            <p className="card-subtitle">
              来自 /overview 的 domains 聚合；数值为无异常率，分子 = total − abnormal，分母 = total。
              点击「查看轮次」进入该域列表。
            </p>
          </div>
        </div>
        {overviewQuery.error ? (
          <ApiErrorView error={overviewQuery.error} onRetry={overviewQuery.reload} onAuth={onAuth} compact />
        ) : !overviewQuery.data || overviewQuery.key !== overviewKey ? (
          <LoadingState label="正在加载业务域健康…" />
        ) : domainEntries.length === 0 ? (
          <EmptyState title="当前窗口暂无业务域数据" hint="调整时间范围或清除全局筛选后重试。" />
        ) : (
          <div className="domain-grid">
            {domainEntries.map((key) => {
              const domain = overviewQuery.data?.domains?.[key];
              if (!domain) return null;
              const rate =
                domain.successRate ?? (domain.total > 0 ? (domain.total - domain.abnormal) / domain.total : null);
              const tone =
                rate == null ? "muted" : rate >= 0.97 ? "ok" : rate >= 0.94 ? "warn" : "bad";
              return (
                <div className="domain-tile domain-tile-static" key={key}>
                  <div className="domain-head">
                    <span className="domain-name">{labelDomain(key)}</span>
                    <span
                      className={`pill pill-${
                        tone === "ok" ? "success" : tone === "warn" ? "warning" : tone === "bad" ? "error" : "muted"
                      }`}
                    >
                      {formatPercent(rate)}
                    </span>
                  </div>
                  <div className="domain-meta">
                    无异常率（{formatCount(Math.max(0, domain.total - domain.abnormal))} /{" "}
                    {formatCount(domain.total)}）· 异常 {formatCount(domain.abnormal)} 轮
                    {domain.total < 20 ? <span className="pill pill-warning small-sample">小样本 n&lt;20</span> : null}
                  </div>
                  <div className="domain-latencies">
                    TTFR P95 <b>{formatMs(domain.ttfrP95Ms)}</b> · TTFA P95 <b>{formatMs(domain.ttfaP95Ms)}</b>
                  </div>
                  <div className="domain-foot">
                    <button
                      type="button"
                      className="btn btn-sm"
                      onClick={() => update({ tab: "turns", domain: key, turn: "", cursor: "", quick: "all" })}
                    >
                      查看轮次 →
                    </button>
                  </div>
                </div>
              );
            })}
          </div>
        )}
      </section>
    </div>
  );
}
