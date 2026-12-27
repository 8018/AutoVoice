import { useEffect, useRef, useState } from "react";
import { APP_FLAVORS } from "../generated/schemaV2";
import {
  closeDiagnosticWindow,
  openDiagnosticWindow,
  type TurnSummary,
} from "../lib/api";
import { errorCopy, isAbortError, toApiError, type ApiError } from "../lib/fetchJson";
import { fetchSse, liveStreamUrl } from "../lib/fetchSse";
import type { UrlFilters } from "../lib/filters";
import {
  formatDateTime,
  formatDurationSeconds,
  formatMs,
} from "../lib/format";
import {
  FAILURE_LABELS,
  ROUTE_LABELS,
  labelDomain,
  labelEntry,
  labelFlavor,
} from "../lib/labels";
import StatusDots from "./StatusDots";
import { ApiErrorView, EmptyState, LoadingState } from "./StateViews";

interface Props {
  filters: UrlFilters;
  token: string;
  update: (patch: Partial<UrlFilters>, options?: { replace?: boolean }) => void;
  onAuth?: () => void;
  adminMode?: boolean;
  availableDevices?: string[];
  maxItems?: number;
}

type ConnectionStatus = "connecting" | "open" | "reconnecting" | "failed";

const DIAGNOSTIC_WINDOW_MS = 300_000;

function mergeTurns(existing: TurnSummary[], incoming: TurnSummary[], max: number): TurnSummary[] {
  const byId = new Map<string, TurnSummary>();
  for (const turn of existing) byId.set(turn.turnId, turn);
  for (const turn of incoming) {
    if (!turn || typeof turn.turnId !== "string") continue;
    const previous = byId.get(turn.turnId);
    if (!previous || (turn.revision ?? 0) >= (previous.revision ?? 0)) byId.set(turn.turnId, turn);
  }
  return [...byId.values()]
    .sort(
      (a, b) =>
        (b.startEpochMs ?? 0) - (a.startEpochMs ?? 0) || b.turnId.localeCompare(a.turnId),
    )
    .slice(0, max);
}

function LiveTurnCard({ turn, onOpen }: { turn: TurnSummary; onOpen: () => void }) {
  const transcript = turn.asrCloud || turn.asrLocal;
  const failure = turn.primaryFailure ?? "none";
  const route = turn.finalRoute ?? "absent";
  return (
    <button
      type="button"
      className="live-card"
      onClick={onOpen}
      aria-label={`查看实时轮次 ${turn.turnId} 的瀑布流`}
      data-testid="live-card"
      data-turn-id={turn.turnId}
    >
      <span className="live-card-main">
        <span className="live-card-top">
          <span className="live-time mono">{formatDateTime(turn.startEpochMs)}</span>
          <span className="pill pill-muted">{labelEntry(turn.entryType)}</span>
          <span className="pill pill-primary">{labelFlavor(turn.appFlavor)}</span>
          <span className="pill pill-muted">{turn.deviceId || "未知设备"}</span>
          {turn.appVersion ? <span className="muted small">{turn.appVersion}</span> : null}
          {turn.hasLateEvent ? <span className="pill pill-warning">迟到回执</span> : null}
          {turn.hasBadPayload ? <span className="pill pill-warning">坏载荷</span> : null}
        </span>
        <span className="live-transcript" title={transcript ?? undefined}>
          {transcript
            ? transcript === "[redacted]"
              ? "已脱敏"
              : transcript
            : "（空识别）"}
        </span>
        {turn.replyText ? (
          <span className="live-reply" title={turn.replyText}>
            答：{turn.replyText === "[redacted]" ? "已脱敏" : turn.replyText}
          </span>
        ) : null}
        <span className="live-card-meta">
          <span>
            {labelDomain(turn.domain)} · <span className="mono">{turn.operationId || "—"}</span>
          </span>
          <span>{ROUTE_LABELS[route] ?? route}</span>
          <span className="mono muted">turn {turn.turnId}</span>
        </span>
      </span>
      <span className="live-card-side">
        <StatusDots turn={turn} />
        <span className="live-latency">
          TTFR <b>{formatMs(turn.ttfrMs)}</b> · TTFA <b>{formatMs(turn.ttfaMs)}</b>
        </span>
        <span className={`pill pill-${failure !== "none" ? "error" : "success"}`}>
          {failure !== "none" ? FAILURE_LABELS[failure] ?? failure : "无明确异常"}
        </span>
        <span className="live-open">看瀑布流 →</span>
      </span>
    </button>
  );
}

/**
 * Live Tail workstation: fetch + ReadableStream SSE (header token), device lock, pause/resume
 * with buffering, clear, automatic reconnect and admin-only 5-minute diagnostic audio window.
 */
export default function LiveTailConsole({
  filters,
  token,
  update,
  onAuth,
  adminMode = false,
  availableDevices = [],
  maxItems = 200,
}: Props) {
  const device = filters.device;
  const flavor = filters.flavor;
  const [items, setItems] = useState<TurnSummary[]>([]);
  const [status, setStatus] = useState<ConnectionStatus>("connecting");
  const [error, setError] = useState<ApiError | null>(null);
  const [paused, setPaused] = useState(false);
  const [bufferedCount, setBufferedCount] = useState(0);
  const [lastHeartbeat, setLastHeartbeat] = useState<number | null>(null);
  const [reconnectNonce, setReconnectNonce] = useState(0);
  const [retryDelayMs, setRetryDelayMs] = useState(0);
  const [attempt, setAttempt] = useState(0);

  const pausedRef = useRef(false);
  const bufferRef = useRef<TurnSummary[]>([]);

  useEffect(() => {
    let disposed = false;
    const controller = new AbortController();
    let timer: number | undefined;
    let attemptCount = 0;
    const url = liveStreamUrl(device, flavor);

    setItems([]);
    bufferRef.current = [];
    setBufferedCount(0);
    setLastHeartbeat(null);
    setError(null);
    setRetryDelayMs(0);
    setAttempt(0);
    setStatus("connecting");

    const scheduleReconnect = (): void => {
      if (disposed) return;
      const delay = Math.min(15_000, 1_000 * 2 ** Math.min(attemptCount, 4));
      attemptCount += 1;
      setRetryDelayMs(delay);
      setAttempt(attemptCount);
      setStatus("reconnecting");
      timer = window.setTimeout(() => {
        void connect();
      }, delay);
    };

    const connect = async (): Promise<void> => {
      if (disposed) return;
      setError(null);
      try {
        await fetchSse(url, {
          token,
          signal: controller.signal,
          onOpen: () => {
            if (disposed) return;
            // A full broker can return HTTP 200 followed by EOF. Only data proves recovery.
            setStatus("open");
            setError(null);
          },
          onEvent: (frame) => {
            if (disposed) return;
            if (frame.event === "heartbeat") {
              try {
                const heartbeat = JSON.parse(frame.data) as { asOfMs?: number };
                if (typeof heartbeat.asOfMs === "number" && Number.isFinite(heartbeat.asOfMs)) {
                  attemptCount = 0;
                  setLastHeartbeat(heartbeat.asOfMs);
                }
              } catch {
                // Ignore a malformed heartbeat; it must never break the stream.
              }
              return;
            }
            if (frame.event !== "turn") return;
            let turn: TurnSummary;
            try {
              turn = JSON.parse(frame.data) as TurnSummary;
            } catch {
              return;
            }
            if (!turn || typeof turn.turnId !== "string" || !turn.turnId.trim()) return;
            attemptCount = 0;
            if (pausedRef.current) {
              bufferRef.current = mergeTurns(bufferRef.current, [turn], Math.max(maxItems, 500));
              setBufferedCount(bufferRef.current.length);
            } else {
              setItems((previous) => mergeTurns(previous, [turn], maxItems));
            }
          },
        });
        if (disposed) return;
        scheduleReconnect();
      } catch (caught) {
        if (disposed || controller.signal.aborted || isAbortError(caught)) return;
        const apiError = toApiError(caught);
        setError(apiError);
        if (
          apiError.status === 400 ||
          apiError.status === 401 ||
          apiError.status === 403 ||
          apiError.status === 404
        ) {
          setStatus("failed");
          return;
        }
        scheduleReconnect();
      }
    };

    void connect();
    return () => {
      disposed = true;
      controller.abort();
      if (timer !== undefined) window.clearTimeout(timer);
    };
  }, [device, flavor, token, reconnectNonce, maxItems]);

  // ----- Admin diagnostic audio window -----
  const [diag, setDiag] = useState<{ deviceId: string; endsAt: number } | null>(null);
  const [diagBusy, setDiagBusy] = useState(false);
  const [diagError, setDiagError] = useState<ApiError | null>(null);
  const [diagNotice, setDiagNotice] = useState("");
  const [clock, setClock] = useState(() => Date.now());
  const diagController = useRef<AbortController | null>(null);

  useEffect(() => {
    return () => diagController.current?.abort();
  }, []);

  useEffect(() => {
    if (!diag) return;
    setClock(Date.now());
    const timer = window.setInterval(() => setClock(Date.now()), 500);
    return () => window.clearInterval(timer);
  }, [diag]);

  useEffect(() => {
    if (diag && diag.endsAt <= clock) {
      setDiag(null);
      setDiagNotice("5 分钟诊断录音窗口已到期，设备将停止上传诊断音频。");
    }
  }, [diag, clock]);

  async function startDiagnostic(): Promise<void> {
    if (!device) return;
    diagController.current?.abort();
    const controller = new AbortController();
    diagController.current = controller;
    setDiagBusy(true);
    setDiagError(null);
    setDiagNotice("");
    try {
      const response = await openDiagnosticWindow(device, token, controller.signal, DIAGNOSTIC_WINDOW_MS);
      if (controller.signal.aborted) return;
      const durationMs =
        typeof response.durationMs === "number" && response.durationMs > 0
          ? response.durationMs
          : DIAGNOSTIC_WINDOW_MS;
      const now = Date.now();
      setClock(now);
      setDiag({ deviceId: device, endsAt: now + durationMs });
      setDiagNotice(`已为 ${device} 开启诊断录音窗口（${Math.round(durationMs / 1000)} 秒）。`);
    } catch (caught) {
      if (controller.signal.aborted || isAbortError(caught)) return;
      setDiagError(toApiError(caught));
    } finally {
      if (!controller.signal.aborted) setDiagBusy(false);
    }
  }

  async function stopDiagnostic(): Promise<void> {
    if (!diag) return;
    diagController.current?.abort();
    const controller = new AbortController();
    diagController.current = controller;
    setDiagBusy(true);
    setDiagError(null);
    try {
      await closeDiagnosticWindow(diag.deviceId, token, controller.signal);
      if (controller.signal.aborted) return;
      setDiag(null);
      setDiagNotice(`已立即关闭 ${diag.deviceId} 的诊断录音窗口。`);
    } catch (caught) {
      if (controller.signal.aborted || isAbortError(caught)) return;
      setDiagError(toApiError(caught));
    } finally {
      if (!controller.signal.aborted) setDiagBusy(false);
    }
  }

  function togglePause(): void {
    if (pausedRef.current) {
      pausedRef.current = false;
      setPaused(false);
      const buffered = bufferRef.current;
      bufferRef.current = [];
      setBufferedCount(0);
      if (buffered.length > 0) {
        setItems((previous) => mergeTurns(previous, buffered, maxItems));
      }
    } else {
      pausedRef.current = true;
      setPaused(true);
    }
  }

  function clearItems(): void {
    bufferRef.current = [];
    setBufferedCount(0);
    setItems([]);
  }

  function openTurn(turn: TurnSummary): void {
    update({ tab: "turns", turn: turn.turnId, cursor: "" });
  }

  const deviceOptions = Array.from(new Set([...availableDevices, device].filter(Boolean)));
  const flavorOptions = Array.from(new Set<string>([...APP_FLAVORS, flavor].filter(Boolean)));
  const diagRemaining = diag ? Math.max(0, diag.endsAt - clock) : 0;
  const statusText =
    status === "connecting"
      ? "正在连接实时流…"
      : status === "open"
        ? paused
          ? "已连接 · 已暂停（继续接收并缓冲）"
          : "已连接 · 实时推送中"
        : status === "reconnecting"
          ? `连接中断 · ${Math.round(retryDelayMs / 1000)}s 后第 ${attempt} 次自动重连`
          : "连接失败 · 已停止自动重连";

  return (
    <div className="live">
      <div className={`live-top-grid${adminMode ? "" : " single"}`}>
        <section className="card live-control-card" aria-label="实时流控制">
          <div className="section-head">
            <div>
              <h2 className="card-title">
                <span
                  className={`live-dot${status === "open" && !paused ? " is-live" : ""}${
                    paused ? " is-paused" : ""
                  }`}
                  aria-hidden="true"
                />
                SSE 实时联调流（Live Tail）
              </h2>
              <p className="card-subtitle">
                面向真机联调：说完一句秒出卡片，点击即看端云并行瀑布流。使用 fetch 流式读取并仅在请求头携带令牌。
              </p>
            </div>
          </div>
          <div className="live-controls">
            <label className="field">
              <span>锁定设备</span>
              <select
                className="select"
                aria-label="锁定设备"
                value={device}
                onChange={(event) => update({ device: event.target.value })}
              >
                <option value="">不锁定（全部设备）</option>
                {deviceOptions.map((value) => (
                  <option key={value} value={value}>
                    {value}
                  </option>
                ))}
              </select>
            </label>
            <label className="field">
              <span>渠道过滤</span>
              <select
                className="select"
                aria-label="实时渠道过滤"
                value={flavor}
                onChange={(event) => update({ flavor: event.target.value })}
              >
                <option value="">全部渠道</option>
                {flavorOptions.map((value) => (
                  <option key={value} value={value}>
                    {labelFlavor(value)}
                  </option>
                ))}
              </select>
            </label>
            <div className="live-control-buttons">
              <button type="button" className="btn btn-sm" onClick={togglePause} aria-pressed={paused}>
                {paused ? `▶ 恢复推送${bufferedCount > 0 ? `（缓冲 ${bufferedCount} 条）` : ""}` : "⏸ 暂停"}
              </button>
              <button type="button" className="btn btn-sm" onClick={clearItems} disabled={items.length === 0 && bufferedCount === 0}>
                清空
              </button>
              <button
                type="button"
                className="btn btn-sm"
                onClick={() => setReconnectNonce((value) => value + 1)}
              >
                重连
              </button>
            </div>
          </div>
          <div className="live-status-row">
            <span className={`live-status live-status-${status}`} role="status" aria-live="polite">
              {statusText}
            </span>
            {lastHeartbeat != null ? (
              <span className="muted">最近心跳 {formatDateTime(lastHeartbeat)}</span>
            ) : null}
            {bufferedCount > 0 ? (
              <span className="pill pill-warning">暂停期间已缓冲 {bufferedCount} 条</span>
            ) : null}
          </div>
          {error && status === "failed" ? (
            <ApiErrorView
              error={error}
              onRetry={() => setReconnectNonce((value) => value + 1)}
              onAuth={onAuth}
              compact
            />
          ) : null}
          {error && status !== "failed" ? (
            <div className="notice notice-warn" role="status">
              实时流暂时不可用：{errorCopy(error).title}
              {error.detail ? `（${error.detail}）` : ""}，正在自动重连。
            </div>
          ) : null}
        </section>

        {adminMode ? (
          <section className="card diag-card" aria-label="临时诊断录音窗口">
            <div className="section-head">
              <div>
                <h2 className="card-title">
                  临时诊断录音窗口 <span className="pill pill-muted">RBAC: admin</span>
                </h2>
                <p className="card-subtitle">
                  目标设备：<b>{device || "请先锁定设备"}</b> · 默认关闭，5 分钟后自动到期回收
                </p>
              </div>
            </div>
            {diag ? (
              <div className="diag-active">
                <div>
                  <div className="diag-countdown-label">采集中</div>
                  <div className="diag-countdown mono" data-testid="diag-countdown">
                    {formatDurationSeconds(diagRemaining)}
                  </div>
                  <div className="muted small">设备 {diag.deviceId}</div>
                </div>
                <button type="button" className="btn btn-sm" onClick={() => void stopDiagnostic()} disabled={diagBusy}>
                  {diagBusy ? "正在关闭…" : "立即关闭"}
                </button>
              </div>
            ) : (
              <button
                type="button"
                className="btn btn-sm"
                onClick={() => void startDiagnostic()}
                disabled={!device || diagBusy}
                title={!device ? "请先锁定设备" : undefined}
              >
                {diagBusy ? "正在开启…" : "开启 5 分钟诊断录音"}
              </button>
            )}
            {diagNotice ? (
              <div className="hint" role="status">
                {diagNotice}
              </div>
            ) : null}
            {diagError ? (
              <ApiErrorView error={diagError} onAuth={onAuth} compact />
            ) : null}
            <p className="hint">仅管理员可操作；请求通过 POST/DELETE /api/telemetry/audio/diagnostic 发出。</p>
          </section>
        ) : null}
      </div>

      <div className="live-stream-head">
        <div>
          <h2 className="card-title">实时轮次流</h2>
          <p className="card-subtitle">
            最新在上，最多保留 {maxItems} 条 · 当前显示 {items.length} 条
            {paused ? " · 视图已暂停" : ""}
          </p>
        </div>
        <span className="muted">SSE 事件：turn（TurnSummary）/ heartbeat</span>
      </div>

      {items.length === 0 ? (
        status === "open" ? (
          <div className="card">
            <EmptyState
              title="已连接，等待新轮次…"
              hint={
                device
                  ? `已锁定设备 ${device}，在设备上说一句话或触发一轮交互，卡片会在几秒内出现在这里。`
                  : "尚未锁定设备；可在上方选择设备，或等待任意设备的新轮次（会在 15 秒内收到心跳）。"
              }
            />
          </div>
        ) : status === "failed" ? null : (
          <div className="card">
            <LoadingState label={status === "reconnecting" ? "实时流重连中…" : "正在连接实时流…"} />
          </div>
        )
      ) : (
        <div className="live-cards" aria-live="polite">
          {items.map((turn) => (
            <LiveTurnCard key={turn.turnId} turn={turn} onOpen={() => openTurn(turn)} />
          ))}
        </div>
      )}
    </div>
  );
}
