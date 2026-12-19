import { useEffect, useMemo, useState } from "react";
import type { TurnEventV2 } from "../lib/api";
import { formatClock, formatDateTime, formatMs } from "../lib/format";
import { stageLabel } from "../lib/labels";
import { RAW_SORT_OPTIONS, sortRawEvents, type RawSortMode } from "../lib/waterfall";
import PayloadInspector from "./PayloadInspector";

interface Props {
  events: TurnEventV2[];
}

/**
 * Raw event table: every event is listed, including events without deviceMonoMs.
 * Sort modes: receipt order, monotonic-clock order, server insertion order.
 */
export default function RawEventTable({ events }: Props) {
  const [sortMode, setSortMode] = useState<RawSortMode>("received");
  const [selectedId, setSelectedId] = useState<string | null>(null);

  useEffect(() => {
    setSortMode("received");
    setSelectedId(null);
  }, [events]);

  const sorted = useMemo(() => sortRawEvents(events, sortMode), [events, sortMode]);
  const selected = sorted.find((event) => eventKey(event) === selectedId) ?? null;
  const missingMono = events.filter((event) => event.deviceMonoMs == null).length;

  if (events.length === 0) {
    return (
      <div className="state state-empty">
        <div className="state-title">该轮次没有原始事件</div>
        <div className="state-hint">可能尚未采集，或详情接口返回了空的 events。</div>
      </div>
    );
  }

  return (
    <div className="raw-events">
      <div className="raw-toolbar">
        <div className="segmented" role="group" aria-label="事件排序">
          {RAW_SORT_OPTIONS.map((option) => (
            <button
              key={option.key}
              type="button"
              className={sortMode === option.key ? "is-active" : ""}
              aria-pressed={sortMode === option.key}
              onClick={() => setSortMode(option.key)}
            >
              {option.label}
            </button>
          ))}
        </div>
        <span className="muted">
          共 {events.length} 条事件
          {missingMono > 0 ? ` · ${missingMono} 条缺少 deviceMonoMs（仍完整列出）` : " · 全部含 deviceMonoMs"}
          {" · "}点击任意行查看完整 Payload
        </span>
      </div>

      <div className="table-wrap">
        <table className="data-table raw-table" aria-label="原始事件表">
          <thead>
            <tr>
              <th>时间</th>
              <th>stage / phase</th>
              <th>emitter</th>
              <th>level</th>
              <th className="num">deviceMonoMs</th>
              <th className="num">durationMs</th>
              <th>result / reason</th>
              <th>spanId</th>
              <th className="num">receivedMs</th>
            </tr>
          </thead>
          <tbody>
            {sorted.map((event) => {
              const key = eventKey(event);
              const isSelected = selectedId === key;
              return (
                <tr
                  key={key}
                  className={`clickable-row${isSelected ? " is-selected" : ""}${
                    (event.level ?? "info") !== "info" ? " raw-noninfo" : ""
                  }`}
                  onClick={() => setSelectedId(key)}
                >
                  <td className="nowrap">
                    <button
                      type="button"
                      className="linkish"
                      aria-label={`查看事件 ${event.eventUid ?? event.id} 的完整载荷`}
                      onClick={(clickEvent) => {
                        clickEvent.stopPropagation();
                        setSelectedId(key);
                      }}
                    >
                      {formatDateTime(event.eventEpochMs)}
                    </button>
                    <div className="cell-sub mono">{event.eventEpochMs}</div>
                  </td>
                  <td className="nowrap">
                    <span className="raw-stage">{stageLabel(event.stage)}</span>
                    <div className="cell-sub mono">
                      {event.stage} / {event.phase ?? "—"}
                    </div>
                  </td>
                  <td>{event.emitter ?? "—"}</td>
                  <td>
                    <span className={`pill pill-${event.level === "error" ? "error" : event.level === "warn" ? "warning" : "muted"}`}>
                      {event.level ?? "info"}
                    </span>
                  </td>
                  <td className="num mono" title={event.deviceMonoMs == null ? "缺少单调时钟，瀑布流会回退到 eventEpochMs 对齐" : undefined}>
                    {event.deviceMonoMs ?? "—"}
                  </td>
                  <td className="num mono">{formatMs(event.durationMs)}</td>
                  <td>
                    <span className="raw-result">{event.result ?? "—"}</span>
                    {event.reason ? <div className="cell-sub">{event.reason}</div> : null}
                  </td>
                  <td className="mono cell-sub">{event.spanId ?? "—"}</td>
                  <td className="num nowrap">
                    <span className="mono">{event.receivedMs ?? "—"}</span>
                    {event.receivedMs != null ? <div className="cell-sub">{formatClock(event.receivedMs)}</div> : null}
                  </td>
                </tr>
              );
            })}
          </tbody>
        </table>
      </div>

      {selected ? (
        <PayloadInspector
          key={eventKey(selected)}
          events={[selected]}
          label={`${stageLabel(selected.stage)} · ${sortMode === "mono" ? "单调序" : sortMode === "server" ? "服务端序" : "接收序"}`}
          onClose={() => setSelectedId(null)}
        />
      ) : (
        <div className="hint">点击任意行（含没有 deviceMonoMs 的事件）查看完整结构化 Payload。</div>
      )}
    </div>
  );
}

function eventKey(event: TurnEventV2): string {
  return event.eventUid ?? `id:${event.id}`;
}
