import { useEffect, useMemo, useState } from "react";
import type { TurnEventV2 } from "../lib/api";
import { copyToClipboard } from "../lib/clipboard";
import { formatDateTime, formatIso } from "../lib/format";
import { stageLabel } from "../lib/labels";

interface Props {
  events: TurnEventV2[];
  label?: string;
  onClose?: () => void;
}

function payloadText(event: TurnEventV2): string {
  const payload = event.payload ?? {};
  try {
    return JSON.stringify(payload, null, 2) ?? "null";
  } catch {
    return String(payload);
  }
}

/**
 * Full-fidelity inspector: renders the entire payload JSON (never sliced or line-clamped),
 * the event envelope on demand, and all timing/result metadata for the selected event.
 */
export default function PayloadInspector({ events, label, onClose }: Props) {
  const [index, setIndex] = useState(0);
  const [copied, setCopied] = useState(false);

  useEffect(() => {
    setIndex(0);
    setCopied(false);
  }, [events]);

  const safeIndex = Math.min(Math.max(0, index), Math.max(0, events.length - 1));
  const event = events[safeIndex];
  const payload = useMemo(() => (event ? payloadText(event) : ""), [event]);
  const fullEvent = useMemo(() => (event ? JSON.stringify(event, null, 2) : ""), [event]);

  if (!event) {
    return (
      <section className="inspector" aria-label="完整载荷检查器" data-testid="payload-inspector">
        <div className="muted">未选择事件</div>
      </section>
    );
  }

  async function copy(): Promise<void> {
    const ok = await copyToClipboard(payload);
    setCopied(ok);
  }

  return (
    <section className="inspector" aria-label="完整载荷检查器" data-testid="payload-inspector">
      <header className="inspector-head">
        <div className="inspector-title">
          <span className="eyebrow">PAYLOAD INSPECTOR</span>
          <strong>{label ?? stageLabel(event.stage)}</strong>
          <span className="pill pill-primary">{stageLabel(event.stage)}</span>
        </div>
        <div className="inspector-actions">
          {events.length > 1 ? (
            <div className="segmented" role="group" aria-label="选择 Span 内的原始事件">
              {events.map((candidate, candidateIndex) => (
                <button
                  key={`${candidate.eventUid ?? candidate.id}-${candidateIndex}`}
                  type="button"
                  className={candidateIndex === safeIndex ? "is-active" : ""}
                  aria-pressed={candidateIndex === safeIndex}
                  onClick={() => {
                    setIndex(candidateIndex);
                    setCopied(false);
                  }}
                >
                  {stageLabel(candidate.stage)} · {candidate.phase ?? "point"}
                </button>
              ))}
            </div>
          ) : null}
          {onClose ? (
            <button type="button" className="btn btn-sm" onClick={onClose} aria-label="关闭载荷检查器">
              关闭
            </button>
          ) : null}
        </div>
      </header>

      <dl className="inspector-meta">
        <div>
          <dt>stage / phase</dt>
          <dd className="mono">
            {event.stage} / {event.phase ?? "—"}
          </dd>
        </div>
        <div>
          <dt>emitter</dt>
          <dd>{event.emitter ?? "—"}</dd>
        </div>
        <div>
          <dt>level</dt>
          <dd>{event.level ?? "—"}</dd>
        </div>
        <div>
          <dt>eventUid</dt>
          <dd className="mono">{event.eventUid ?? "—"}</dd>
        </div>
        <div>
          <dt>spanId / parentSpanId</dt>
          <dd className="mono">
            {event.spanId ?? "—"} / {event.parentSpanId ?? "—"}
          </dd>
        </div>
        <div>
          <dt>result / reason</dt>
          <dd>
            {event.result ?? "—"}
            {event.reason ? ` · ${event.reason}` : ""}
          </dd>
        </div>
        <div>
          <dt>eventEpochMs</dt>
          <dd className="mono" title={formatIso(event.eventEpochMs)}>
            {event.eventEpochMs} · {formatDateTime(event.eventEpochMs)}
          </dd>
        </div>
        <div>
          <dt>deviceMonoMs</dt>
          <dd className="mono">{event.deviceMonoMs ?? "—"}</dd>
        </div>
        <div>
          <dt>durationMs</dt>
          <dd className="mono">{event.durationMs ?? "—"}</dd>
        </div>
        <div>
          <dt>receivedMs</dt>
          <dd className="mono">
            {event.receivedMs ?? "—"}
            {event.receivedMs != null && event.eventEpochMs
              ? ` (+${event.receivedMs - event.eventEpochMs} ms)`
              : ""}
          </dd>
        </div>
        <div>
          <dt>domain / operationId</dt>
          <dd className="mono">
            {event.domain ?? "—"} / {event.operationId ?? "—"}
          </dd>
        </div>
        <div>
          <dt>id</dt>
          <dd className="mono">{event.id}</dd>
        </div>
      </dl>

      <div className="inspector-payload-head">
        <span>完整 payload（无截断）</span>
        <button type="button" className="btn btn-sm" onClick={() => void copy()}>
          {copied ? "已复制" : "复制 payload JSON"}
        </button>
      </div>
      <pre className="json-block" data-testid="payload-json">
        {payload}
      </pre>

      <details className="inspector-full-event">
        <summary>完整事件信封（含元数据）</summary>
        <pre className="json-block" data-testid="event-json">
          {fullEvent}
        </pre>
      </details>
    </section>
  );
}
