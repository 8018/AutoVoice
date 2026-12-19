import { useEffect, useMemo, useState } from "react";
import { LANE_LABELS } from "../generated/schemaV2";
import type { TurnEventV2, TurnSummary } from "../lib/api";
import { formatMs, formatSignedMs, formatTimeAxis } from "../lib/format";
import { labelDomain } from "../lib/labels";
import {
  buildWaterfall,
  buildWaterfallAxis,
  pctOf,
  type WaterfallSpan,
} from "../lib/waterfall";
import PayloadInspector from "./PayloadInspector";

interface Props {
  events: TurnEventV2[];
  fact: TurnSummary;
}

const LANE_SUBTITLES: Readonly<Record<number, string>> = {
  0: "端侧音频前端",
  2: "ASR / LLM / 工具",
  3: "竞速与收敛",
  5: "缓存 / 合成 / 起播",
};

const ANCHOR_SOURCE_LABELS: Readonly<Record<string, string>> = {
  vad_end: "最后一个 VAD 尾点",
  utterance_start: "最早 utterance_start",
  first_mono: "最早单调时钟事件",
  epoch_fallback: "Epoch 回退锚点",
  none: "无可用时钟",
};

function flagText(span: WaterfallSpan): string {
  const flags: string[] = [];
  if (span.flags.truncated) flags.push("未闭合/截断");
  if (span.flags.late) flags.push("迟到回执");
  if (span.flags.clipped) flags.push("时长裁切");
  return flags.join(" · ");
}

/**
 * True parallel swimlane waterfall: six lanes, EoU baseline at 0 ms, negative times allowed.
 * Every block is a button that opens the full PayloadInspector below the chart.
 */
export default function ParallelWaterfall({ events, fact }: Props) {
  const model = useMemo(() => buildWaterfall(events, fact.entryType), [events, fact.entryType]);
  const axis = useMemo(() => buildWaterfallAxis(model.spans), [model.spans]);
  const [selectedId, setSelectedId] = useState<string | null>(null);

  useEffect(() => {
    setSelectedId(null);
  }, [events]);

  const selected = model.spans.find((span) => span.id === selectedId) ?? null;
  const lanes = Array.from({ length: LANE_LABELS.length }, (_, lane) => ({
    lane,
    title: LANE_LABELS[lane],
    spans: model.spans.filter((span) => Math.max(0, Math.min(LANE_LABELS.length - 1, span.lane)) === lane),
  }));
  const epochSpans = model.spans.filter((span) => span.clock !== "mono").length;
  const spanCount = model.spans.filter((span) => !span.point).length;
  const pointCount = model.spans.length - spanCount;

  if (model.spans.length === 0) {
    return (
      <div className="wf-empty">
        <div className="state-title">暂无可绘制的时序事件</div>
        <div className="state-hint">
          {events.length === 0
            ? "该轮次没有原始事件（includeRaw=true 时应有事件）；可稍后重试。"
            : "原始事件缺少可用时间戳；请切换到「原始事件表」查看全部事件。"}
        </div>
      </div>
    );
  }

  function spanLabel(span: WaterfallSpan): string {
    const range = span.point
      ? formatTimeAxis(span.startMs)
      : `${formatTimeAxis(span.startMs)} → ${formatTimeAxis(span.endMs)}`;
    return `${span.label}，${range}，时长 ${formatMs(span.durationMs)}${flagText(span) ? `，${flagText(span)}` : ""}`;
  }

  return (
    <div className="wf-wrap" data-testid="parallel-waterfall">
      <div className="wf-summary-line">
        <span>
          基准 <b>0 ms · EoU</b>（{ANCHOR_SOURCE_LABELS[model.anchor.source] ?? model.anchor.source}）
        </span>
        <span>
          {spanCount} 个 Span · {pointCount} 个点事件 · 最小 {formatSignedMs(axis.minMs)} / 最大{" "}
          {formatSignedMs(axis.maxMs)}
        </span>
        {epochSpans > 0 ? (
          <span className="pill pill-warning" title="这些 span 的端侧单调时钟缺失，改用 eventEpochMs 对齐，可能包含端云时钟偏移">
            {epochSpans} 段使用 Epoch 回退
          </span>
        ) : (
          <span className="pill pill-success">全部使用 deviceMonoMs 对齐</span>
        )}
      </div>

      <div className="wf-scroll">
        <div className="wf" role="group" aria-label="六泳道端云并行瀑布流">
          <div className="wf-corner">泳道 / 时间</div>
          <div className="wf-axis-cell">
            <div className="wf-axis" aria-hidden="true">
              {axis.ticks.map((tick) => (
                <span
                  key={tick}
                  className={`wf-tick${tick === 0 ? " is-zero" : ""}`}
                  style={{ left: `${pctOf(tick, axis)}%` }}
                >
                  {tick === 0 ? "0 ms · EoU" : formatTimeAxis(tick)}
                </span>
              ))}
            </div>
          </div>

          {lanes.map(({ lane, title, spans }) => {
            const subtitle =
              lane === 1
                ? fact.appFlavor === "open"
                  ? "FireRed + 规则"
                  : fact.appFlavor === "iflytek"
                    ? "讯飞离线"
                    : "端侧引擎"
                : lane === 4
                  ? labelDomain(fact.domain)
                  : LANE_SUBTITLES[lane];
            return (
              <div className="wf-lane-row" key={lane} style={{ display: "contents" }}>
                <div className="wf-lane-label">
                  <span className="wf-lane-index" aria-hidden="true">
                    {lane + 1}
                  </span>
                  <span>
                    <span className="wf-lane-title">{title}</span>
                    <span className="wf-lane-sub">{subtitle}</span>
                  </span>
                </div>
                <div className="wf-track-cell">
                  <div className="wf-track" data-lane={lane}>
                    {axis.ticks.map((tick) => (
                      <i
                        key={tick}
                        className={`wf-vline${tick === 0 ? " is-zero" : ""}`}
                        style={{ left: `${pctOf(tick, axis)}%` }}
                        aria-hidden="true"
                      />
                    ))}
                    <i className="wf-baseline" style={{ left: `${axis.zeroPct}%` }} aria-hidden="true" />
                    {spans.map((span) => {
                      const classes = [
                        "wf-span-button",
                        span.point ? "wf-point" : "wf-bar",
                        `lane-${lane}`,
                        selectedId === span.id ? "is-selected" : "",
                        span.flags.truncated ? "is-truncated" : "",
                        span.flags.late ? "is-late" : "",
                        span.flags.clipped ? "is-clipped" : "",
                        span.clock !== "mono" ? "is-epoch" : "",
                      ]
                        .filter(Boolean)
                        .join(" ");
                      const aria = spanLabel(span);
                      if (span.point) {
                        return (
                          <button
                            key={span.id}
                            type="button"
                            className={classes}
                            style={{ left: `${pctOf(span.startMs, axis)}%` }}
                            aria-label={aria}
                            aria-pressed={selectedId === span.id}
                            title={aria}
                            data-testid="wf-point"
                            data-lane={lane}
                            data-stage={span.stage}
                            data-flags={[
                              span.flags.truncated ? "truncated" : "",
                              span.flags.late ? "late" : "",
                              span.flags.clipped ? "clipped" : "",
                            ]
                              .filter(Boolean)
                              .join(",")}
                            onClick={() => setSelectedId(span.id)}
                          >
                            <span className="sr-only">{span.label}</span>
                          </button>
                        );
                      }
                      const left = pctOf(span.startMs, axis);
                      const right = pctOf(span.endMs, axis);
                      let width = Math.max(right - left, 0.7);
                      let safeLeft = left;
                      if (safeLeft + width > 100) {
                        safeLeft = Math.max(0, 100 - width);
                        width = Math.min(100, 100 - safeLeft);
                      }
                      return (
                        <button
                          key={span.id}
                          type="button"
                          className={classes}
                          style={{ left: `${safeLeft}%`, width: `${width}%` }}
                          aria-label={aria}
                          aria-pressed={selectedId === span.id}
                          title={aria}
                          data-testid="wf-bar"
                          data-lane={lane}
                          data-stage={span.stage}
                          data-start={Math.round(span.startMs)}
                          data-end={Math.round(span.endMs)}
                          data-flags={[
                            span.flags.truncated ? "truncated" : "",
                            span.flags.late ? "late" : "",
                            span.flags.clipped ? "clipped" : "",
                          ]
                            .filter(Boolean)
                            .join(",")}
                          onClick={() => setSelectedId(span.id)}
                        >
                          <span className="wf-bar-label">{span.label}</span>
                        </button>
                      );
                    })}
                  </div>
                </div>
              </div>
            );
          })}
        </div>
      </div>

      <div className="wf-legend" aria-label="图例">
        <span>
          <i className="legend-swatch legend-bar" /> 实线：闭合 Span
        </span>
        <span>
          <i className="legend-swatch legend-dashed" /> 虚线：未闭合 / 截断
        </span>
        <span>
          <i className="legend-swatch legend-late" /> 橙点：封包后迟到回执
        </span>
        <span>
          <i className="legend-swatch legend-clipped" /> 斜纹：时长异常被裁切
        </span>
        <span className="wf-legend-note">
          对齐：优先 deviceMonoMs；缺失时回退 eventEpochMs（可能有端云时钟偏差）。点击任意色块查看完整 Payload。
        </span>
      </div>

      {selected ? (
        <PayloadInspector
          key={selected.id}
          events={selected.events}
          label={`${selected.label} · ${formatTimeAxis(selected.startMs)} → ${formatTimeAxis(selected.endMs)}`}
          onClose={() => setSelectedId(null)}
        />
      ) : (
        <div className="wf-hint">点击泳道中的任意色块或点，查看完整结构化 Payload。</div>
      )}
    </div>
  );
}
