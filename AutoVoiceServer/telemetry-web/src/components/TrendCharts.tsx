import type { KeyboardEvent, ReactNode } from "react";
import type { TrendBucket, TrendsResponse } from "../lib/api";
import { granularityMs, type Granularity } from "../lib/filters";
import { formatBucketLabel, formatCount, formatMs, formatPercent } from "../lib/format";
import { niceStep } from "../lib/waterfall";
import { EmptyState } from "./StateViews";

interface Props {
  trends: TrendsResponse;
  granularity: Granularity;
  onSelectBucket: (bucketStartMs: number, bucketEndMs: number) => void;
}

const W = 760;
const H = 240;
const PAD = { left: 50, right: 18, top: 18, bottom: 34 };
const INNER_W = W - PAD.left - PAD.right;
const INNER_H = H - PAD.top - PAD.bottom;

interface ChartPoint {
  x: number;
  y: number;
}

function segments(points: Array<ChartPoint | null>): ChartPoint[][] {
  const result: ChartPoint[][] = [];
  let current: ChartPoint[] = [];
  for (const point of points) {
    if (point) current.push(point);
    else if (current.length > 0) {
      result.push(current);
      current = [];
    }
  }
  if (current.length > 0) result.push(current);
  return result;
}

function polylinePoints(points: ChartPoint[]): string {
  return points.map((point) => `${point.x.toFixed(1)},${point.y.toFixed(1)}`).join(" ");
}

function xTickIndexes(count: number): number[] {
  if (count <= 0) return [];
  if (count <= 4) return Array.from({ length: count }, (_, index) => index);
  const last = count - 1;
  return Array.from(new Set([0, Math.round(last / 3), Math.round((last * 2) / 3), last]));
}

function handleBucketKey(event: KeyboardEvent<SVGGElement>, run: () => void): void {
  if (event.key === "Enter" || event.key === " ") {
    event.preventDefault();
    run();
  }
}

export default function TrendCharts({ trends, granularity, onSelectBucket }: Props) {
  const buckets = trends.buckets ?? [];
  const from = trends.from;
  const to = trends.to;
  const span = Math.max(1, to - from);
  const bucketMs = granularityMs(granularity);
  const count = Math.max(1, buckets.length);

  const xFor = (ms: number) => PAD.left + ((ms - from) / span) * INNER_W;
  const centerFor = (bucket: TrendBucket) => xFor(bucket.bucketStartMs + bucketMs / 2);
  const barWidth = Math.max(2, Math.min(26, (bucketMs / span) * INNER_W * 0.62));
  const hitWidth = Math.max(6, (bucketMs / span) * INNER_W);

  const maxTotal = Math.max(1, ...buckets.map((bucket) => bucket.totalTurns ?? 0));
  const maxRate = Math.max(
    0.05,
    ...buckets.map((bucket) =>
      bucket.abnormalRate != null && Number.isFinite(bucket.abnormalRate) ? bucket.abnormalRate : 0,
    ),
  );
  const totalY = (value: number) => PAD.top + INNER_H - (value / maxTotal) * INNER_H;
  const rateY = (value: number) => PAD.top + INNER_H - (value / maxRate) * INNER_H;

  const latencyKeys = ["ttfrP50Ms", "ttfrP95Ms", "ttfaP50Ms", "ttfaP95Ms"] as const;
  const latencySeries = [
    { key: "ttfrP50Ms", label: "TTFR P50", color: "var(--chart-1)", dashed: true },
    { key: "ttfrP95Ms", label: "TTFR P95", color: "var(--chart-2)", dashed: false },
    { key: "ttfaP50Ms", label: "TTFA P50", color: "var(--chart-4)", dashed: true },
    { key: "ttfaP95Ms", label: "TTFA P95", color: "var(--chart-5)", dashed: false },
  ] as const;
  let maxLatency = 100;
  for (const bucket of buckets) {
    for (const key of latencyKeys) {
      const value = bucket[key];
      if (value != null && Number.isFinite(value) && value > maxLatency) maxLatency = value;
    }
  }
  const latencyStep = niceStep(maxLatency / 4);
  const latencyTop = Math.max(latencyStep, Math.ceil(maxLatency / latencyStep) * latencyStep);
  const latencyY = (value: number) => PAD.top + INNER_H - (value / latencyTop) * INNER_H;
  const latencyTicks = Array.from({ length: 5 }, (_, index) => (latencyTop / 4) * index);

  function bucketLabel(bucket: TrendBucket): string {
    const startLabel = formatBucketLabel(bucket.bucketStartMs, span);
    const endLabel = formatBucketLabel(bucket.bucketStartMs + bucketMs, span);
    return `${startLabel}–${endLabel}`;
  }

  function bucketAria(bucket: TrendBucket): string {
    return `下钻 ${bucketLabel(bucket)}：${formatCount(bucket.totalTurns ?? 0)} 轮，异常 ${formatCount(
      bucket.abnormalTurns ?? 0,
    )} 轮`;
  }

  if (buckets.length === 0) {
    return (
      <div className="trend-grid">
        <section className="card chart-card" aria-label="吞吐量与明确异常率趋势">
          <ChartHeader
            title="吞吐量与明确异常率趋势"
            subtitle="柱体为轮次量，折线为明确异常率；点击异常桶直接下钻"
          />
          <EmptyState title="当前窗口暂无趋势数据" hint="尝试放宽时间范围或清除筛选条件。" />
        </section>
        <section className="card chart-card" aria-label="用户感知延迟趋势">
          <ChartHeader title="用户感知延迟趋势 (EoU 基准)" subtitle="端侧单调时钟口径，剔除说话停顿与时钟偏移" />
          <EmptyState title="当前窗口暂无趋势数据" hint="趋势桶只返回有数据的区间。" />
        </section>
      </div>
    );
  }

  const xIndexes = xTickIndexes(buckets.length);
  const ratePoints: Array<ChartPoint | null> = buckets.map((bucket) =>
    bucket.abnormalRate != null && Number.isFinite(bucket.abnormalRate)
      ? { x: centerFor(bucket), y: rateY(bucket.abnormalRate) }
      : null,
  );

  return (
    <div className="trend-grid">
      <section className="card chart-card" aria-label="吞吐量与明确异常率趋势">
        <ChartHeader
          title="吞吐量与明确异常率趋势"
          subtitle="柱体为轮次量，红线为明确异常率（右轴按最大值自适应）；点击任意桶下钻到轮次检索"
          legend={
            <span className="chart-legend">
              <i className="legend-swatch legend-bar" /> 轮次量
              <i className="legend-swatch legend-line" style={{ background: "var(--danger)" }} /> 明确异常率（峰值{" "}
              {formatPercent(maxRate)}）
            </span>
          }
        />
        <svg
          className="chart-svg"
          viewBox={`0 0 ${W} ${H}`}
          role="img"
          aria-label={`吞吐量与明确异常率趋势，共 ${buckets.length} 个时间桶`}
        >
          {[0, 0.25, 0.5, 0.75, 1].map((fraction) => {
            const y = PAD.top + INNER_H - fraction * INNER_H;
            return (
              <g key={fraction}>
                <line x1={PAD.left} y1={y} x2={W - PAD.right} y2={y} className="chart-grid-line" />
                <text x={PAD.left - 8} y={y + 4} textAnchor="end" className="chart-axis-text">
                  {formatCount(Math.round(maxTotal * fraction))}
                </text>
              </g>
            );
          })}
          {buckets.map((bucket) => {
            const center = centerFor(bucket);
            const value = bucket.totalTurns ?? 0;
            const y = totalY(value);
            const height = Math.max(0, PAD.top + INNER_H - y);
            return (
              <rect
                key={`bar-${bucket.bucketStartMs}`}
                x={center - barWidth / 2}
                y={y}
                width={barWidth}
                height={height}
                rx={Math.min(3, barWidth / 3)}
                className="chart-bar"
              >
                <title>{`${bucketLabel(bucket)} · ${formatCount(value)} 轮 · 异常 ${formatCount(
                  bucket.abnormalTurns ?? 0,
                )} 轮`}</title>
              </rect>
            );
          })}
          {segments(ratePoints).map((segment, segmentIndex) => (
            <polyline
              key={`rate-segment-${segmentIndex}`}
              points={polylinePoints(segment)}
              fill="none"
              stroke="var(--danger)"
              strokeWidth={2}
              strokeLinecap="round"
              strokeLinejoin="round"
              className="chart-line"
            />
          ))}
          {ratePoints.map((point, index) =>
            point ? (
              <circle
                key={`rate-dot-${index}`}
                cx={point.x}
                cy={point.y}
                r={3}
                fill="var(--danger)"
                className="chart-dot"
              />
            ) : null,
          )}
          {xIndexes.map((index) => (
            <text
              key={`x-${index}`}
              x={centerFor(buckets[index])}
              y={H - 12}
              textAnchor="middle"
              className="chart-axis-text"
            >
              {formatBucketLabel(buckets[index].bucketStartMs, span)}
            </text>
          ))}
          {buckets.map((bucket) => {
            const center = centerFor(bucket);
            const left = Math.max(PAD.left, Math.min(W - PAD.right - hitWidth, center - hitWidth / 2));
            const run = () => onSelectBucket(bucket.bucketStartMs, bucket.bucketStartMs + bucketMs);
            return (
              <g
                key={`hit-${bucket.bucketStartMs}`}
                className="trend-bucket"
                role="button"
                tabIndex={0}
                aria-label={bucketAria(bucket)}
                data-testid="trend-bucket"
                data-bucket-start={bucket.bucketStartMs}
                onClick={run}
                onKeyDown={(event) => handleBucketKey(event, run)}
              >
                <rect x={left} y={PAD.top} width={hitWidth} height={INNER_H} fill="transparent" />
                <title>{bucketAria(bucket)}</title>
              </g>
            );
          })}
        </svg>
        <p className="chart-caption">点击任一柱所在时间桶，将时间窗设为该桶并跳到「轮次检索」。</p>
      </section>

      <section className="card chart-card" aria-label="用户感知延迟趋势">
        <ChartHeader
          title="用户感知延迟趋势 (EoU 基准)"
          subtitle="端侧单调时钟口径，剔除说话停顿与时钟偏移；虚线为 P50，实线为 P95"
          legend={
            <span className="chart-legend chart-legend-wide">
              {latencySeries.map((series) => (
                <span key={series.key} className="chart-legend-item">
                  <i
                    className={`legend-swatch legend-line${series.dashed ? " is-dashed" : ""}`}
                    style={{ background: series.color }}
                  />
                  {series.label}
                </span>
              ))}
            </span>
          }
        />
        <svg
          className="chart-svg"
          viewBox={`0 0 ${W} ${H}`}
          role="img"
          aria-label={`TTFR 与 TTFA 的 P50/P95 延迟趋势，共 ${buckets.length} 个时间桶`}
        >
          {latencyTicks.map((tick) => {
            const y = latencyY(tick);
            return (
              <g key={tick}>
                <line x1={PAD.left} y1={y} x2={W - PAD.right} y2={y} className="chart-grid-line" />
                <text x={PAD.left - 8} y={y + 4} textAnchor="end" className="chart-axis-text">
                  {formatCount(Math.round(tick))}
                </text>
              </g>
            );
          })}
          <text x={8} y={PAD.top + 2} className="chart-axis-title">
            ms
          </text>
          {latencySeries.map((series) => {
            const points: Array<ChartPoint | null> = buckets.map((bucket) => {
              const value = bucket[series.key];
              return value != null && Number.isFinite(value)
                ? { x: centerFor(bucket), y: latencyY(value) }
                : null;
            });
            return (
              <g key={series.key} data-testid={`latency-series-${series.key}`}>
                {segments(points).map((segment, segmentIndex) => (
                  <polyline
                    key={`${series.key}-segment-${segmentIndex}`}
                    points={polylinePoints(segment)}
                    fill="none"
                    stroke={series.color}
                    strokeWidth={series.dashed ? 1.7 : 2.2}
                    strokeDasharray={series.dashed ? "5 4" : undefined}
                    strokeLinecap="round"
                    strokeLinejoin="round"
                    className="chart-line"
                  />
                ))}
                {points.map((point, index) =>
                  point ? (
                    <circle
                      key={`${series.key}-dot-${index}`}
                      cx={point.x}
                      cy={point.y}
                      r={2.6}
                      fill={series.color}
                      className="chart-dot"
                    >
                      <title>{`${series.label} · ${formatMs(buckets[index][series.key])}`}</title>
                    </circle>
                  ) : null,
                )}
              </g>
            );
          })}
          {xIndexes.map((index) => (
            <text
              key={`x-${index}`}
              x={centerFor(buckets[index])}
              y={H - 12}
              textAnchor="middle"
              className="chart-axis-text"
            >
              {formatBucketLabel(buckets[index].bucketStartMs, span)}
            </text>
          ))}
          {buckets.map((bucket) => {
            const center = centerFor(bucket);
            const left = Math.max(PAD.left, Math.min(W - PAD.right - hitWidth, center - hitWidth / 2));
            const run = () => onSelectBucket(bucket.bucketStartMs, bucket.bucketStartMs + bucketMs);
            return (
              <g
                key={`hit-${bucket.bucketStartMs}`}
                className="trend-bucket"
                role="button"
                tabIndex={0}
                aria-label={bucketAria(bucket)}
                data-testid="trend-bucket"
                data-bucket-start={bucket.bucketStartMs}
                onClick={run}
                onKeyDown={(event) => handleBucketKey(event, run)}
              >
                <rect x={left} y={PAD.top} width={hitWidth} height={INNER_H} fill="transparent" />
                <title>{bucketAria(bucket)}</title>
              </g>
            );
          })}
        </svg>
        <p className="chart-caption">
          样本量来自每桶有效分位计数；缺失分位不插值、不补零。当前 {count} 个有数据的时间桶。
        </p>
      </section>
    </div>
  );
}

function ChartHeader({
  title,
  subtitle,
  legend,
}: {
  title: string;
  subtitle: string;
  legend?: ReactNode;
}) {
  return (
    <div className="chart-head">
      <div>
        <h2 className="card-title">{title}</h2>
        <p className="card-subtitle">{subtitle}</p>
      </div>
      {legend ? <div className="chart-legend-wrap">{legend}</div> : null}
    </div>
  );
}
