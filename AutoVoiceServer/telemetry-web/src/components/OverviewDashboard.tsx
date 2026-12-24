import { useEffect, useRef, useState } from "react";
import { DOMAINS } from "../generated/schemaV2";
import {
  buildOverviewParams,
  buildTrendsParams,
  fetchOverview,
  fetchTrends,
  type OverviewResponse,
  type TrendsResponse,
} from "../lib/api";
import { errorCopy } from "../lib/fetchJson";
import {
  autoGranularity,
  granularityMs,
  type Granularity,
  type TimeWindow,
  type UrlFilters,
} from "../lib/filters";
import {
  formatClock,
  formatCount,
  formatDateTime,
  formatMs,
  formatPercent,
  formatShare,
  formatSignedCount,
  formatSignedMs,
  formatSignedPercentPoints,
} from "../lib/format";
import {
  BARGE_IN_KEYS,
  BARGE_IN_LABELS,
  CACHE_KEYS,
  CACHE_LABELS,
  CLOUD_ROUTE_KEYS,
  CLOUD_ROUTE_LABELS,
  FAILURE_COLORS,
  FAILURE_KEYS,
  FAILURE_LABELS,
  LATENCY_STAGE_KEYS,
  ROUTE_COLORS,
  ROUTE_KEYS,
  ROUTE_LABELS,
  labelDomain,
  labelEntry,
  labelFlavor,
} from "../lib/labels";
import { useApiQuery } from "../hooks/useApiQuery";
import TrendCharts from "./TrendCharts";
import { ApiErrorView, EmptyState, LoadingState } from "./StateViews";

interface Props {
  filters: UrlFilters;
  window: TimeWindow;
  token: string;
  update: (patch: Partial<UrlFilters>, options?: { replace?: boolean }) => void;
  refreshNonce?: number;
  onAuth?: () => void;
  /** Auto-refresh poll interval; 0 disables polling (tests use this). Defaults to 60s. */
  pollMs?: number;
  /** Called on each poll for rolling presets so the parent can slide the window anchor. */
  onPollWindow?: () => void;
  /** Reports available filter options from the loaded overview so App avoids a duplicate /overview request. */
  onAvailableFilters?: (available: OverviewResponse["availableFilters"]) => void;
}

const TURN_FILTER_RESET: Partial<UrlFilters> = {
  turn: "",
  cursor: "",
  q: "",
  quick: "all",
  failure: "",
  route: "",
  operation: "",
  minTtfr: "",
  maxTtfr: "",
  minTtfa: "",
  maxTtfa: "",
};

function overviewSignature(data: OverviewResponse): string {
  return [
    data.asOfMs,
    data.totalTurns,
    data.abnormalTurns,
    data.abnormalRate ?? "",
    data.missingTerminalTurns,
    data.latency?.ttfr?.p95Ms ?? "",
    data.latency?.ttfa?.p95Ms ?? "",
  ].join("|");
}

function SmallSample({ n }: { n: number }) {
  if (n >= 20) return null;
  return <span className="pill pill-warning small-sample">小样本 n&lt;20</span>;
}

function ComparisonNote({
  text,
  tone,
}: {
  text: string;
  tone?: "good" | "bad" | "neutral";
}) {
  return <span className={`comparison-note tone-${tone ?? "neutral"}`}>{text}</span>;
}

/**
 * Overview cockpit. Polling never yanks the screen: fresh data is staged in a banner and
 * only replaces the visible KPIs when the user chooses "载入新数据".
 */
export default function OverviewDashboard({
  filters,
  window,
  token,
  update,
  refreshNonce = 0,
  onAuth,
  pollMs = 60_000,
  onPollWindow,
  onAvailableFilters,
}: Props) {
  const polling = pollMs > 0 ? pollMs : 0;
  const overviewParams = buildOverviewParams(filters, window, filters.comparePrev);
  const overviewKey = `overview?${overviewParams.toString()}|refresh:${refreshNonce}|token:${token}`;
  const resolvedGranularity: Granularity =
    filters.granularity || autoGranularity(window.from, window.to);
  const trendsParams = buildTrendsParams(filters, window, resolvedGranularity);
  const trendsKey = `trends?${trendsParams.toString()}|refresh:${refreshNonce}|token:${token}`;
  // Scope identity excludes the rolling anchor (so a sliding window can stage new data),
  // but includes deliberate filter changes, the window range and explicit refreshes.
  const scopeParams = buildOverviewParams(filters, { from: 0, to: 0 }, filters.comparePrev);
  const scopeKey = [
    filters.range,
    filters.range === "custom" ? `${filters.from ?? ""}:${filters.to ?? ""}` : "",
    scopeParams.toString(),
    `refresh:${refreshNonce}`,
    `token:${token}`,
  ].join("|");

  const overviewQuery = useApiQuery<OverviewResponse>(
    overviewKey,
    (signal) => fetchOverview(overviewParams, token, signal),
  );
  const trendsQuery = useApiQuery<TrendsResponse>(
    trendsKey,
    (signal) => fetchTrends(trendsParams, token, signal),
  );

  const [shown, setShown] = useState<{
    key: string;
    scopeKey: string;
    data: OverviewResponse;
    signature: string;
  } | null>(null);
  const [pending, setPending] = useState<OverviewResponse | null>(null);
  const handledData = useRef<OverviewResponse | null>(null);
  const dismissedSignature = useRef("");

  // A deliberate filter/window/refresh change makes any staged hint for the previous scope stale.
  useEffect(() => {
    setPending(null);
    dismissedSignature.current = "";
  }, [scopeKey]);

  useEffect(() => {
    const data = overviewQuery.data;
    if (!data || overviewQuery.key !== overviewKey) return;
    if (data.availableFilters) onAvailableFilters?.(data.availableFilters);
    if (handledData.current === data) return;
    handledData.current = data;
    const signature = overviewSignature(data);
    if (!shown || shown.scopeKey !== scopeKey) {
      setShown({ key: overviewKey, scopeKey, data, signature });
      setPending(null);
      dismissedSignature.current = "";
      return;
    }
    if (signature !== shown.signature && signature !== dismissedSignature.current) {
      setPending(data);
    }
  }, [overviewQuery.data, overviewQuery.key, overviewKey, scopeKey, shown]);

  // One polling loop drives both an advancing rolling window and the non-disruptive hint.
  const pollWindowRef = useRef(onPollWindow);
  pollWindowRef.current = onPollWindow;
  useEffect(() => {
    if (!polling) return;
    const timer = globalThis.setInterval(() => {
      const advance = pollWindowRef.current;
      if (advance && filters.range !== "custom") advance();
      else {
        overviewQuery.reload();
        trendsQuery.reload();
      }
    }, polling);
    return () => globalThis.clearInterval(timer);
  }, [polling, filters.range, overviewKey, trendsKey, overviewQuery.reload, trendsQuery.reload]);

  const active = shown && shown.scopeKey === scopeKey ? shown.data : null;
  const data = active;
  const visiblePending = pending && shown?.scopeKey === scopeKey ? pending : null;

  function applyPending(): void {
    if (!visiblePending || !shown) return;
    setShown({
      key: overviewKey,
      scopeKey,
      data: visiblePending,
      signature: overviewSignature(visiblePending),
    });
    setPending(null);
    dismissedSignature.current = "";
  }

  function dismissPending(): void {
    if (visiblePending) dismissedSignature.current = overviewSignature(visiblePending);
    setPending(null);
  }

  function drill(extra: Partial<UrlFilters>): void {
    update({ ...TURN_FILTER_RESET, ...extra, tab: "turns" });
  }

  if (!data) {
    if (overviewQuery.error) {
      return (
        <div className="overview">
          <ApiErrorView
            error={overviewQuery.error}
            onRetry={overviewQuery.reload}
            onAuth={onAuth}
          />
        </div>
      );
    }
    return (
      <div className="overview">
        <LoadingState label="正在加载总览…" />
      </div>
    );
  }

  const total = data.totalTurns ?? 0;
  const abnormal = data.abnormalTurns ?? 0;
  const comparison = data.comparison;
  const entryTypes = data.entryTypes ?? {};
  const voiceCount =
    (entryTypes.wake ?? 0) + (entryTypes.button ?? 0) + (entryTypes.followup ?? 0) + (entryTypes.realtime ?? 0);
  const textCount = entryTypes.text ?? 0;
  const otherEntryCount = Math.max(0, total - voiceCount - textCount);
  const ttfr = data.latency?.ttfr;
  const ttfa = data.latency?.ttfa;
  const cache = data.cache;
  const cacheHitRate =
    cache?.hitRate ?? (cache && cache.hit + cache.miss > 0 ? cache.hit / (cache.hit + cache.miss) : null);
  const completeness = data.completeness;
  const quality = data.dataQuality;
  const compareOn = filters.comparePrev;
  const timeZone = Intl.DateTimeFormat().resolvedOptions().timeZone || "本地时区";

  const ttfrDelta =
    comparison && comparison.currentTtfrP95Ms != null && comparison.previousTtfrP95Ms != null
      ? comparison.currentTtfrP95Ms - comparison.previousTtfrP95Ms
      : null;
  const ttfaDelta =
    comparison && comparison.currentTtfaP95Ms != null && comparison.previousTtfaP95Ms != null
      ? comparison.currentTtfaP95Ms - comparison.previousTtfaP95Ms
      : null;
  const totalDelta = comparison ? total - (comparison.previousTotalTurns ?? 0) : null;
  const abnormalDelta = comparison?.abnormalRateDelta ?? null;

  const maxLatencyP95 = Math.max(
    1,
    ...LATENCY_STAGE_KEYS.map((item) => data.latency?.[item.key]?.p95Ms ?? 0),
  );
  const domainKeys = DOMAINS.filter((domain) => data.domains?.[domain] != null);
  const qualityDenominator = (completeness?.seqDelta ?? 0) + (completeness?.droppedJson ?? 0);

  return (
    <div className="overview">
      <div className="overview-meta">
        <div className="overview-meta-main">
          <span>
            窗口 <b>{formatDateTime(data.from ?? window.from)}</b> → <b>{formatDateTime(data.to ?? window.to)}</b>
            <span className="muted">（半开区间，右边界不含）</span>
          </span>
          <span>数据截至 <b>{formatClock(data.asOfMs)}</b></span>
          <span className="pill pill-muted">口径 {data.metricVersion || "v2"}</span>
          <span className="muted">{timeZone}</span>
          {overviewQuery.loading ? (
            <span className="muted inline-loading" role="status">
              后台刷新中…
            </span>
          ) : null}
        </div>
        <label className="check-label">
          <input
            type="checkbox"
            checked={compareOn}
            onChange={(event) => update({ comparePrev: event.target.checked })}
          />
          对比上周期
        </label>
      </div>

      {visiblePending ? (
        <div className="new-data-banner" role="status" data-testid="new-data-hint">
          <span>
            发现新数据：数据截至 <b>{formatClock(visiblePending.asOfMs)}</b>（当前显示{" "}
            {formatClock(data.asOfMs)}）。已保留当前视图，不会自动打断你。
          </span>
          <span className="new-data-actions">
            <button type="button" className="btn btn-sm btn-primary" onClick={applyPending}>
              载入新数据
            </button>
            <button type="button" className="btn btn-sm" onClick={dismissPending}>
              忽略
            </button>
          </span>
        </div>
      ) : null}

      {overviewQuery.error ? (
        <div className="notice notice-warn" role="alert">
          自动刷新失败：{errorCopy(overviewQuery.error).title}。仍显示上次成功加载的数据。
          <button type="button" className="btn btn-sm" onClick={overviewQuery.reload}>
            重试
          </button>
        </div>
      ) : null}

      {total === 0 ? (
        <EmptyState
          title="当前时间窗口暂无交互轮次"
          hint="尝试放宽时间范围、切换渠道或清除筛选条件；也可以去「实时联调」等待新轮次。"
        />
      ) : null}

      <section className="kpi-grid" aria-label="核心指标">
        <button
          type="button"
          className="kpi-card"
          onClick={() => drill({})}
          aria-label={`有效交互轮次 ${formatCount(total)}，点击查看轮次`}
        >
          <span className="kpi-label">有效交互轮次</span>
          <span className="kpi-value">{formatCount(total)}</span>
          <span className="kpi-sub">
            n = {formatCount(total)} 轮 · 语音 {formatCount(voiceCount)} · 文本 {formatCount(textCount)}
            {otherEntryCount > 0 ? ` · 其它 ${formatCount(otherEntryCount)}` : ""}
          </span>
          <span className="kpi-foot">
            {comparison ? (
              <ComparisonNote
                text={`较上周期 ${formatSignedCount(totalDelta)}（上期 ${formatCount(
                  comparison.previousTotalTurns ?? 0,
                )} 轮）`}
              />
            ) : compareOn ? (
              <span className="muted">上周期无数据</span>
            ) : null}
            <SmallSample n={total} />
          </span>
        </button>

        <button
          type="button"
          className="kpi-card kpi-card-danger"
          onClick={() => drill({ quick: "abnormal" })}
          aria-label={`明确异常率 ${formatPercent(data.abnormalRate)}，${abnormal} / ${total} 轮，点击下钻`}
        >
          <span className="kpi-label">明确异常率（按轮去重）</span>
          <span className="kpi-value">{formatPercent(data.abnormalRate)}</span>
          <span className="kpi-sub">
            {formatCount(abnormal)} / {formatCount(total)} 轮 · 点击下钻排查
          </span>
          <span className="kpi-foot">
            {compareOn ? (
              comparison && abnormalDelta != null ? (
                <ComparisonNote
                  text={`较上周期 ${formatSignedPercentPoints(abnormalDelta)}`}
                  tone={abnormalDelta <= 0 ? "good" : "bad"}
                />
              ) : (
                <span className="muted">上周期无数据</span>
              )
            ) : null}
            <SmallSample n={total} />
          </span>
        </button>

        <button
          type="button"
          className="kpi-card"
          onClick={() => drill({ quick: "slow" })}
          aria-label={`首反馈延迟 TTFR P95 ${formatMs(ttfr?.p95Ms)}，n=${ttfr?.count ?? 0}，点击查看高延迟轮次`}
        >
          <span className="kpi-label">首反馈延迟 TTFR P95</span>
          <span className="kpi-value">{formatMs(ttfr?.p95Ms)}</span>
          <span className="kpi-sub">
            P50 {formatMs(ttfr?.p50Ms)} · n = {formatCount(ttfr?.count ?? 0)} 条有效样本
            {ttfr?.invalidCount ? ` · 非法 ${formatCount(ttfr.invalidCount)}` : ""}
          </span>
          <span className="kpi-foot">
            {compareOn && ttfrDelta != null ? (
              <ComparisonNote
                text={`较上周期 ${formatSignedMs(ttfrDelta)}`}
                tone={ttfrDelta <= 0 ? "good" : "bad"}
              />
            ) : (
              <span className="muted">端侧单调时钟 · 点击查看高延迟</span>
            )}
            <SmallSample n={ttfr?.count ?? 0} />
          </span>
        </button>

        <button
          type="button"
          className="kpi-card"
          onClick={() => drill({})}
          aria-label={`首音延迟 TTFA P95 ${formatMs(ttfa?.p95Ms)}，n=${ttfa?.count ?? 0}`}
        >
          <span className="kpi-label">首音延迟 TTFA P95</span>
          <span className="kpi-value">{formatMs(ttfa?.p95Ms)}</span>
          <span className="kpi-sub">
            P50 {formatMs(ttfa?.p50Ms)} · n = {formatCount(ttfa?.count ?? 0)} 条有效样本
            {ttfa?.invalidCount ? ` · 非法 ${formatCount(ttfa.invalidCount)}` : ""}
          </span>
          <span className="kpi-foot">
            {compareOn && ttfaDelta != null ? (
              <ComparisonNote
                text={`较上周期 ${formatSignedMs(ttfaDelta)}`}
                tone={ttfaDelta <= 0 ? "good" : "bad"}
              />
            ) : (
              <span className="muted">TTS 缓存命中 {formatPercent(cacheHitRate)}</span>
            )}
            <SmallSample n={ttfa?.count ?? 0} />
          </span>
        </button>
      </section>

      <div className="trend-toolbar">
        <span className="section-title-inline">趋势粒度</span>
        <select
          className="select"
          aria-label="趋势粒度"
          value={filters.granularity || "auto"}
          onChange={(event) =>
            update({
              granularity: event.target.value === "auto" ? "" : (event.target.value as Granularity),
            })
          }
        >
          <option value="auto">自动（当前 {resolvedGranularity}）</option>
          <option value="5m">5 分钟</option>
          <option value="1h">1 小时</option>
          <option value="1d">1 天</option>
        </select>
        <span className="muted trend-toolbar-note">
          每桶 {granularityMs(resolvedGranularity) / 60000} 分钟 · 时间桶按 UTC epoch 对齐 · 点击任意桶下钻
        </span>
      </div>

      {trendsQuery.data && trendsQuery.key === trendsKey ? (
        <TrendCharts
          trends={trendsQuery.data}
          granularity={resolvedGranularity}
          onSelectBucket={(start, end) =>
            drill({ range: "custom", from: start, to: end })
          }
        />
      ) : trendsQuery.error ? (
        <div className="card">
          <h2 className="card-title">趋势图</h2>
          <ApiErrorView
            error={trendsQuery.error}
            onRetry={trendsQuery.reload}
            onAuth={onAuth}
            compact
          />
        </div>
      ) : (
        <div className="card">
          <LoadingState label="正在加载趋势…" />
        </div>
      )}

      <div className="ov-mid">
        <section className="card latency-card" aria-label="全链路 6 段耗时拆解">
          <div className="section-head">
            <div>
              <h2 className="card-title">全链路 6 段耗时拆解 (P50 / P95)</h2>
              <p className="card-subtitle">
                深色为 P50，浅色延伸为 P95；快速识别哪一环吃掉最多等待。单位：ms（端侧单调时钟 / 服务端自报）
              </p>
            </div>
          </div>
          <div className="latency-list">
            {LATENCY_STAGE_KEYS.map((item) => {
              const stat = data.latency?.[item.key];
              const p50 = stat?.p50Ms ?? null;
              const p95 = stat?.p95Ms ?? null;
              const width50 = p50 != null ? Math.min(100, (p50 / maxLatencyP95) * 100) : 0;
              const width95 = p95 != null ? Math.min(100, (p95 / maxLatencyP95) * 100) : 0;
              const count = stat?.count ?? 0;
              const ttft = item.key === "llmTotalMs" ? data.latency?.llmTtftMs : undefined;
              return (
                <div className="latency-row" key={item.key}>
                  <div className="latency-row-head">
                    <span className="latency-name">
                      <i className="latency-swatch" style={{ background: item.color }} />
                      {item.label}
                    </span>
                    <span className="latency-values">
                      P50 <b>{formatMs(p50)}</b> / P95 <b>{formatMs(p95)}</b>
                      <span className="muted"> · n={formatCount(count)}</span>
                    </span>
                  </div>
                  <div
                    className="latency-track"
                    title={`${item.label}：P50 ${formatMs(p50)} / P95 ${formatMs(p95)} / P99 ${formatMs(
                      stat?.p99Ms,
                    )}，n=${count}`}
                  >
                    <div
                      className="latency-bar latency-bar-p95"
                      style={{ width: `${width95}%`, background: item.color }}
                    />
                    <div
                      className="latency-bar latency-bar-p50"
                      style={{ width: `${width50}%`, background: item.color }}
                    />
                    {count === 0 ? <span className="latency-track-empty">暂无有效样本</span> : null}
                  </div>
                  <div className="latency-row-foot">
                    <span className="muted">
                      P99 {formatMs(stat?.p99Ms)}
                      {ttft
                        ? ` · LLM 首 Token TTFT P50 ${formatMs(ttft.p50Ms)} / P95 ${formatMs(
                            ttft.p95Ms,
                          )}（n=${formatCount(ttft.count)}）`
                        : ""}
                    </span>
                    <SmallSample n={count} />
                  </div>
                </div>
              );
            })}
          </div>
        </section>

        <section className="card attribution-card" aria-label="异常归因与端云路由">
          <div className="section-head">
            <div>
              <h2 className="card-title">异常主因分布</h2>
              <p className="card-subtitle">按 仲裁 → 执行 → 播放 → 超时 归类，点击直接下钻</p>
            </div>
          </div>
          <div className="dist-list">
            {FAILURE_KEYS.map((key) => {
              const count = data.failureBreakdown?.[key] ?? 0;
              return (
                <button
                  type="button"
                  key={key}
                  className="dist-row"
                  onClick={() => drill({ failure: key })}
                  aria-label={`${FAILURE_LABELS[key]}：${count} 轮，占异常 ${formatShare(
                    count,
                    abnormal,
                  )}，点击下钻`}
                >
                  <span className="dist-name">
                    <i className="dist-swatch" style={{ background: FAILURE_COLORS[key] }} />
                    {FAILURE_LABELS[key]}
                  </span>
                  <span className="dist-value">
                    <b className="tone-bad-text">{formatCount(count)} 轮</b>
                    <span className="muted">
                      {" "}
                      {formatShare(count, abnormal)} · 分母={formatCount(abnormal)} 异常轮
                    </span>
                  </span>
                </button>
              );
            })}
          </div>

          <div className="subsection">
            <h3 className="sub-title">端云仲裁采纳分布</h3>
            <p className="card-subtitle">
              占全部轮次（分母 {formatCount(total)}）；点击路由可查看对应轮次
            </p>
            <div className="stacked-bar" role="img" aria-label="端云仲裁采纳路由分布">
              {ROUTE_KEYS.map((key) => {
                const count = data.routes?.[key] ?? 0;
                if (count <= 0 || total <= 0) return null;
                return (
                  <div
                    key={key}
                    style={{ width: `${(count / total) * 100}%`, background: ROUTE_COLORS[key] }}
                    title={`${ROUTE_LABELS[key]}：${count} 轮（${formatShare(count, total)}）`}
                  />
                );
              })}
            </div>
            <div className="route-grid">
              {ROUTE_KEYS.map((key) => {
                const count = data.routes?.[key] ?? 0;
                return (
                  <button
                    type="button"
                    key={key}
                    className="route-chip"
                    onClick={() => drill({ route: key })}
                    aria-label={`${ROUTE_LABELS[key]}：${count} 轮，占 ${formatShare(
                      count,
                      total,
                    )}，点击下钻`}
                  >
                    <span className="route-chip-name">
                      <i className="dist-swatch" style={{ background: ROUTE_COLORS[key] }} />
                      {ROUTE_LABELS[key]}
                    </span>
                    <b>{formatShare(count, total)}</b>
                  </button>
                );
              })}
            </div>
          </div>

          <div className="subsection">
            <h3 className="sub-title">云端语义路由 · TTS 缓存 · 打断</h3>
            <div className="mini-stats">
              <div className="mini-stat">
                <div className="mini-stat-title">云端语义路由</div>
                <div className="chip-list">
                  {CLOUD_ROUTE_KEYS.map((key) => {
                    const count = data.cloudRoutes?.[key] ?? 0;
                    if (key === "absent" && count === 0) return null;
                    return (
                      <span key={key} className="stat-chip" title={`${CLOUD_ROUTE_LABELS[key]}：${count} 轮`}>
                        {CLOUD_ROUTE_LABELS[key]} <b>{formatCount(count)}</b>
                      </span>
                    );
                  })}
                </div>
              </div>
              <div className="mini-stat">
                <div className="mini-stat-title">
                  TTS 缓存 · 命中率 {formatPercent(cacheHitRate)}
                  <span className="muted">
                    {" "}
                    （{formatCount(cache?.hit ?? 0)} / {formatCount(
                      (cache?.hit ?? 0) + (cache?.miss ?? 0),
                    )}）
                  </span>
                </div>
                <div className="chip-list">
                  {CACHE_KEYS.map((key) => (
                    <span
                      key={key}
                      className="stat-chip"
                      title={`${CACHE_LABELS[key]}：${cache?.[key] ?? 0} 轮`}
                    >
                      {CACHE_LABELS[key]} <b>{formatCount(cache?.[key] ?? 0)}</b>
                    </span>
                  ))}
                </div>
              </div>
              <div className="mini-stat">
                <div className="mini-stat-title">播报打断（占全部轮次）</div>
                <div className="chip-list">
                  {BARGE_IN_KEYS.map((key) => (
                    <span
                      key={key}
                      className="stat-chip"
                      title={`${BARGE_IN_LABELS[key]}：${data.bargeIn?.[key] ?? 0} 轮`}
                    >
                      {BARGE_IN_LABELS[key]} <b>{formatCount(data.bargeIn?.[key] ?? 0)}</b>
                      <span className="muted"> {formatShare(data.bargeIn?.[key] ?? 0, total)}</span>
                    </span>
                  ))}
                </div>
                <p className="hint">主动打断（user_barge_in）不计入明确异常。</p>
              </div>
            </div>
          </div>
        </section>
      </div>

      <section className="card domain-card" aria-label="全业务域健康矩阵">
        <div className="section-head">
          <div>
            <h2 className="card-title">全业务域健康矩阵</h2>
            <p className="card-subtitle">
              覆盖车控、导航、旅行攻略、新闻、Skill/MCP、实时闲聊与内容安全；点击任意域下钻
            </p>
          </div>
          <button
            type="button"
            className="btn btn-sm"
            onClick={() => update({ tab: "domains", domain: "", turn: "", cursor: "" })}
          >
            查看导航专项 &amp; 版本对比 →
          </button>
        </div>
        {domainKeys.length === 0 ? (
          <EmptyState title="当前窗口暂无业务域数据" hint="清除业务域筛选或放宽时间范围。" />
        ) : (
          <div className="domain-grid">
            {domainKeys.map((key) => {
              const domain = data.domains[key];
              const rate =
                domain.successRate ?? (domain.total > 0 ? (domain.total - domain.abnormal) / domain.total : null);
              const tone =
                rate == null ? "muted" : rate >= 0.97 ? "ok" : rate >= 0.94 ? "warn" : "bad";
              return (
                <button
                  type="button"
                  key={key}
                  className="domain-tile"
                  onClick={() => drill({ domain: key })}
                  aria-label={`${labelDomain(key)}：无异常率 ${formatPercent(rate)}，异常 ${domain.abnormal}/${domain.total}，点击下钻`}
                >
                  <span className="domain-head">
                    <span className="domain-name">{labelDomain(key)}</span>
                    <span className={`pill pill-${tone === "ok" ? "success" : tone === "warn" ? "warning" : tone === "bad" ? "error" : "muted"}`}>
                      {formatPercent(rate)}
                    </span>
                  </span>
                  <span className="domain-meta">
                    无异常率（{formatCount(Math.max(0, domain.total - domain.abnormal))} /{" "}
                    {formatCount(domain.total)}）· 异常 {formatCount(domain.abnormal)} 轮
                  </span>
                  <span className="domain-latencies">
                    TTFR P95 <b>{formatMs(domain.ttfrP95Ms)}</b> · TTFA P95 <b>{formatMs(domain.ttfaP95Ms)}</b>
                  </span>
                  <span className="domain-foot">
                    <SmallSample n={domain.total} />
                  </span>
                </button>
              );
            })}
          </div>
        )}
      </section>

      <section className="card quality-strip" aria-label="数据质量与采集完整率">
        <div className="quality-title">
          <span className="card-title">数据可信度 (Data Quality)</span>
          <span className="pill pill-muted">口径 {data.metricVersion || "v2"}</span>
        </div>
        <div className="quality-items">
          <span>
            采集完整率{" "}
            <b className={completeness?.rate != null && completeness.rate >= 0.98 ? "tone-good-text" : "tone-warn-text"}>
              {formatPercent(completeness?.rate)}
            </b>{" "}
            <span className="muted">
              （收到 {formatCount(completeness?.receivedTurns ?? 0)} / 端侧上报{" "}
              {formatCount(qualityDenominator)} = seqΔ {formatCount(completeness?.seqDelta ?? 0)} + 丢弃 JSON{" "}
              {formatCount(completeness?.droppedJson ?? 0)}）
            </span>
          </span>
          <span>
            端侧丢弃 JSON <b>{formatCount(completeness?.droppedJson ?? 0)}</b> · 音频{" "}
            <b>{formatCount(completeness?.droppedAudio ?? 0)}</b>
          </span>
          <span>
            缺失终态 <b>{formatCount(data.missingTerminalTurns ?? 0)}</b>（缺结束事件{" "}
            {formatCount(quality?.missingEndTurns ?? 0)}）
          </span>
          <span>
            迟到回执 <b>{formatCount(quality?.lateEventTurns ?? 0)}</b> 轮 · 坏载荷{" "}
            <b>{formatCount(quality?.badPayloadTurns ?? 0)}</b> 轮
          </span>
          <span>
            端云时钟偏移 P50 <b>{formatMs(quality?.clockSkewP50Ms)}</b> / P95{" "}
            <b>{formatMs(quality?.clockSkewP95Ms)}</b>
          </span>
          <span className="muted">
            分布：{(["wake", "button", "followup", "text", "realtime", "unknown"] as const)
              .filter((entry) => (entryTypes[entry] ?? 0) > 0)
              .map((entry) => `${labelEntry(entry)} ${formatCount(entryTypes[entry] ?? 0)}`)
              .join(" · ") || "—"}
            {" · "}
            渠道：{(["open", "iflytek", "unknown"] as const)
              .filter((flavor) => (data.flavors?.[flavor] ?? 0) > 0)
              .map((flavor) => `${labelFlavor(flavor)} ${formatCount(data.flavors?.[flavor] ?? 0)}`)
              .join(" · ") || "—"}
          </span>
        </div>
      </section>
    </div>
  );
}
