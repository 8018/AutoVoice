import { useEffect, useMemo, useRef, useState, type FormEvent } from "react";
import {
  buildTurnsParams,
  fetchAudioBlob,
  fetchTurnDetail,
  fetchTurns,
  type TurnDetailResponse,
  type TurnSummary,
  type TurnsResponse,
} from "../lib/api";
import { copyToClipboard } from "../lib/clipboard";
import { ApiError, errorCopy, isAbortError, toApiError } from "../lib/fetchJson";
import { QUICK_FILTERS, type QuickFilter, type TimeWindow, type UrlFilters } from "../lib/filters";
import { formatDateTime, formatMs } from "../lib/format";
import {
  BARGE_IN_LABELS,
  CACHE_LABELS,
  FAILURE_KEYS,
  FAILURE_LABELS,
  ROUTE_KEYS,
  ROUTE_LABELS,
  labelDomain,
  labelEntry,
  labelFlavor,
} from "../lib/labels";
import { useApiQuery } from "../hooks/useApiQuery";
import { readShareUrl } from "../hooks/useUrlFilters";
import AudioPlayer from "./AudioPlayer";
import ParallelWaterfall from "./ParallelWaterfall";
import RawEventTable from "./RawEventTable";
import StatusDots from "./StatusDots";
import { ApiErrorView, EmptyState, LoadingState } from "./StateViews";

interface Props {
  filters: UrlFilters;
  window: TimeWindow;
  token: string;
  update: (patch: Partial<UrlFilters>, options?: { replace?: boolean }) => void;
  refreshNonce?: number;
  onAuth?: () => void;
  /** Admin-only UI (diagnostic audio). Server RBAC still enforces access. */
  adminMode?: boolean;
}

const ADVANCED_RESET = {
  q: "",
  quick: "all" as QuickFilter,
  failure: "",
  route: "",
  operation: "",
  minTtfr: "",
  maxTtfr: "",
  minTtfa: "",
  maxTtfa: "",
};

interface AdvancedDraft {
  q: string;
  failure: string;
  route: string;
  operation: string;
  minTtfr: string;
  maxTtfr: string;
  minTtfa: string;
  maxTtfa: string;
}

const NUMERIC_FIELDS: ReadonlyArray<{ key: keyof AdvancedDraft; label: string }> = [
  { key: "minTtfr", label: "TTFR 下限" },
  { key: "maxTtfr", label: "TTFR 上限" },
  { key: "minTtfa", label: "TTFA 下限" },
  { key: "maxTtfa", label: "TTFA 上限" },
];

function validateDraft(draft: AdvancedDraft): string | null {
  for (const field of NUMERIC_FIELDS) {
    const value = draft[field.key].trim();
    if (value && (!/^\d+(\.\d+)?$/.test(value) || Number(value) < 0)) {
      return `${field.label} 必须是非负数字（毫秒），或留空。`;
    }
  }
  const minTtfr = draft.minTtfr.trim();
  const maxTtfr = draft.maxTtfr.trim();
  if (minTtfr && maxTtfr && Number(minTtfr) > Number(maxTtfr)) return "TTFR 下限不能大于上限。";
  const minTtfa = draft.minTtfa.trim();
  const maxTtfa = draft.maxTtfa.trim();
  if (minTtfa && maxTtfa && Number(minTtfa) > Number(maxTtfa)) return "TTFA 下限不能大于上限。";
  return null;
}

function transcriptText(value: string | null | undefined): string {
  if (value === "[redacted]") return "已脱敏（需要管理员令牌与转写采集授权）";
  if (value == null || value === "") return "（无记录）";
  return value;
}

function DiagnosticAudio({
  audioPath,
  token,
  onAuth,
}: {
  audioPath: string;
  token: string;
  onAuth?: () => void;
}) {
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<ApiError | null>(null);
  const [objectUrl, setObjectUrl] = useState<string | null>(null);
  const controllerRef = useRef<AbortController | null>(null);

  useEffect(() => {
    return () => {
      controllerRef.current?.abort();
      if (objectUrl) URL.revokeObjectURL(objectUrl);
    };
  }, [objectUrl]);

  async function loadAudio(): Promise<void> {
    controllerRef.current?.abort();
    const controller = new AbortController();
    controllerRef.current = controller;
    setLoading(true);
    setError(null);
    try {
      const blob = await fetchAudioBlob(audioPath, token, controller.signal);
      if (controller.signal.aborted) return;
      if (typeof URL.createObjectURL !== "function") {
        throw new ApiError("bad_response", 200, "浏览器不支持音频对象 URL", "URL.createObjectURL 不可用");
      }
      const url = URL.createObjectURL(blob);
      if (objectUrl) URL.revokeObjectURL(objectUrl);
      setObjectUrl(url);
    } catch (caught) {
      if (controller.signal.aborted || isAbortError(caught)) return;
      setError(toApiError(caught));
    } finally {
      if (!controller.signal.aborted) setLoading(false);
    }
  }

  return (
    <div className="detail-audio">
      <div className="detail-card-title">诊断录音（管理员）</div>
      {!objectUrl ? (
        <>
          <div className="detail-audio-note">
            {audioPath
              ? "本轮存在诊断音频。读取将携带 X-Telemetry-Token 并写入服务端审计日志。"
              : "本轮没有 audioPath（未开启诊断录音窗口或音频未上传）。"}
          </div>
          {audioPath ? (
            <button
              type="button"
              className="btn btn-sm"
              onClick={() => void loadAudio()}
              disabled={loading}
            >
              {loading ? "正在读取诊断录音…" : "读取诊断录音"}
            </button>
          ) : null}
        </>
      ) : (
        <AudioPlayer src={objectUrl} fileName={audioPath.split("/").pop() ?? "diagnostic.wav"} />
      )}
      {error ? (
        error.status === 404 ? (
          <div className="notice notice-warn" role="alert">
            诊断音频不存在或已过期（404）。
          </div>
        ) : (
          <ApiErrorView error={error} onRetry={() => void loadAudio()} onAuth={onAuth} compact />
        )
      ) : null}
    </div>
  );
}

function TurnDetailView({
  detail,
  adminMode,
  token,
  onBack,
  update,
  onAuth,
}: {
  detail: TurnDetailResponse;
  adminMode: boolean;
  token: string;
  onBack: () => void;
  update: Props["update"];
  onAuth?: () => void;
}) {
  const fact: TurnSummary = detail.fact;
  const events = detail.events ?? [];
  const domainOperations = detail.domainOperations ?? [];
  const [mode, setMode] = useState<"waterfall" | "raw">("waterfall");
  const [copyState, setCopyState] = useState<"idle" | "ok" | "fail">("idle");
  const primaryFailure = fact.primaryFailure ?? "none";
  const route = fact.finalRoute ?? "absent";
  const cacheState = fact.ttsCacheState ?? "absent";
  const bargeIn = fact.bargeInType ?? "none";

  async function copyLink(): Promise<void> {
    const ok = await copyToClipboard(readShareUrl());
    setCopyState(ok ? "ok" : "fail");
  }

  return (
    <section className="card turn-detail" aria-label={`轮次详情 ${fact.turnId}`}>
      <div className="turn-head">
        <div className="turn-head-main">
          <button type="button" className="btn btn-sm" onClick={onBack}>
            ← 返回列表
          </button>
          <span className="turn-id mono">{fact.turnId}</span>
          <span className="pill pill-primary">
            {labelFlavor(fact.appFlavor)} · {fact.appVersion || "版本未知"}
          </span>
          <span className="pill pill-muted">{labelEntry(fact.entryType)}</span>
          <span className="pill pill-muted">{fact.deviceId || "设备未知"}</span>
          {primaryFailure !== "none" ? (
            <span className="pill pill-error">主因：{FAILURE_LABELS[primaryFailure] ?? primaryFailure}</span>
          ) : (
            <span className="pill pill-success">无明确异常</span>
          )}
          {fact.hasLateEvent ? <span className="pill pill-warning">含封包后迟到回执</span> : null}
          {fact.hasBadPayload ? <span className="pill pill-warning">含坏载荷</span> : null}
          {fact.hasConflict ? <span className="pill pill-warning">终态冲突</span> : null}
          {fact.latencyState === "invalid" ? <span className="pill pill-error">延迟口径非法</span> : null}
        </div>
        <div className="turn-head-actions">
          {copyState === "ok" ? <span className="muted">已复制本轮链接</span> : null}
          {copyState === "fail" ? <span className="muted">复制失败，请复制地址栏</span> : null}
          <button type="button" className="btn btn-sm" onClick={() => void copyLink()}>
            复制本轮链接
          </button>
        </div>
      </div>

      <div className="detail-summary-grid">
        <div className="detail-summary-card detail-transcript">
          <div className="detail-card-title">识别与回答文本（受权视图）</div>
          <div className="kv-row">
            <span className="kv-key">云端 ASR</span>
            <span className="kv-value">{transcriptText(fact.asrCloud)}</span>
          </div>
          <div className="kv-row">
            <span className="kv-key">本地 ASR</span>
            <span className="kv-value">{transcriptText(fact.asrLocal)}</span>
          </div>
          <div className="kv-row">
            <span className="kv-key">回答文本</span>
            <span className="kv-value">{transcriptText(fact.replyText)}</span>
          </div>
          <div className="kv-row">
            <span className="kv-key">业务动作</span>
            <span className="kv-value mono">
              {labelDomain(fact.domain)} · {fact.operationId || "（无 operationId）"}
            </span>
          </div>
          <div className="detail-mini-meta muted">
            开始 {formatDateTime(fact.startEpochMs)}
            {fact.endEpochMs ? ` · 结束 ${formatDateTime(fact.endEpochMs)}` : " · 尚无结束时间"}
            {fact.deviceModel ? ` · ${fact.deviceModel}` : ""}
            {fact.configVersion ? ` · 配置 ${fact.configVersion}` : ""}
          </div>
        </div>

        <div className="detail-summary-card detail-latencies">
          <div className="detail-latency-hero">
            <div>
              <div className="muted">首反馈 TTFR</div>
              <div className="detail-big-value">{formatMs(fact.ttfrMs)}</div>
            </div>
            <div>
              <div className="muted">首音 TTFA</div>
              <div className="detail-big-value">{formatMs(fact.ttfaMs)}</div>
            </div>
          </div>
          <div className="detail-latency-list">
            <span>本地 NLU <b>{formatMs(fact.localNluMs)}</b></span>
            <span>云端 ASR <b>{formatMs(fact.cloudAsrMs)}</b></span>
            <span>LLM 总耗时 <b>{formatMs(fact.llmTotalMs)}</b></span>
            <span>LLM TTFT <b>{formatMs(fact.llmTtftMs)}</b></span>
            <span>仲裁等待 <b>{formatMs(fact.arbiterWaitMs)}</b></span>
            <span>TTS 合成 <b>{formatMs(fact.ttsSynthMs)}</b></span>
            <span>TTS 起播 <b>{formatMs(fact.ttsStartupMs)}</b></span>
            <span>时钟偏移 <b>{formatMs(fact.clockSkewMs)}</b></span>
          </div>
          <div className="detail-badges">
            <span>
              路由 <b>{ROUTE_LABELS[route] ?? route}</b>
            </span>
            <span>
              TTS 缓存 <b>{CACHE_LABELS[cacheState] ?? cacheState}</b>
            </span>
            <span>
              打断 <b>{BARGE_IN_LABELS[bargeIn] ?? bargeIn}</b>
            </span>
            <span>
              延迟口径 <b>{fact.latencyState ?? "unknown"}</b>
            </span>
            {fact.revision != null ? (
              <span>
                修订 <b>r{fact.revision}</b>
              </span>
            ) : null}
          </div>
        </div>

        <div className="detail-summary-card detail-domain-ops">
          <div className="detail-card-title">业务操作与域操作事实</div>
          {domainOperations.length === 0 ? (
            <div className="muted">本轮没有 domainOperations 记录。</div>
          ) : (
            <ul className="domain-op-list">
              {domainOperations.map((operation, index) => (
                <li key={operation.operationUid ?? `${operation.turnId ?? "op"}-${index}`}>
                  <span className="mono">{operation.operationName ?? "—"}</span>
                  <span className={`pill pill-${operation.outcome === "succeeded" ? "success" : "muted"}`}>
                    {operation.outcome ?? "unknown"}
                  </span>
                  <span className="muted">{formatMs(operation.durationMs)}</span>
                </li>
              ))}
            </ul>
          )}
          {adminMode ? (
            <DiagnosticAudio audioPath={fact.audioPath ?? ""} token={token} onAuth={onAuth} />
          ) : fact.audioPath ? (
            <div className="hint">诊断录音仅管理员可见：请在令牌面板中开启「管理员模式」。</div>
          ) : null}
        </div>
      </div>

      <div className="detail-toolbar">
        <div>
          <h2 className="card-title">端云并行执行时间线</h2>
          <p className="card-subtitle">
            以 t = 0 ms（VAD 尾点 / EoU）为基准线；点击任意色块查看完整 Payload。原始事件 {events.length} 条。
          </p>
        </div>
        <div className="segmented segmented-lg" role="group" aria-label="详情视图">
          <button
            type="button"
            className={mode === "waterfall" ? "is-active" : ""}
            aria-pressed={mode === "waterfall"}
            onClick={() => setMode("waterfall")}
          >
            泳道瀑布流
          </button>
          <button
            type="button"
            className={mode === "raw" ? "is-active" : ""}
            aria-pressed={mode === "raw"}
            onClick={() => setMode("raw")}
          >
            原始事件表 ({events.length})
          </button>
        </div>
      </div>

      {mode === "waterfall" ? (
        <ParallelWaterfall events={events} fact={fact} />
      ) : (
        <RawEventTable events={events} />
      )}

      {mode === "waterfall" ? (
        <div className="detail-footnote">
          <button
            type="button"
            className="btn btn-sm"
            onClick={() => update({ tab: "turns", turn: "", cursor: "" })}
          >
            在同筛选下查看轮次列表
          </button>
        </div>
      ) : null}
    </section>
  );
}

export default function TurnsExplorer({
  filters,
  window,
  token,
  update,
  refreshNonce = 0,
  onAuth,
  adminMode = false,
}: Props) {
  const turnId = filters.turn.trim();
  const listParams = buildTurnsParams(filters, window, undefined, 50);
  const listKey = `turns?${listParams.toString()}|refresh:${refreshNonce}|token:${token}`;
  const baseKey = `turns-base?${buildTurnsParams(filters, window, "", 50).toString()}|token:${token}`;
  const detailKey = `turn:${encodeURIComponent(turnId)}|refresh:${refreshNonce}|token:${token}`;

  const listQuery = useApiQuery<TurnsResponse>(
    listKey,
    (signal) => fetchTurns(listParams, token, signal),
    { enabled: !turnId },
  );
  const detailQuery = useApiQuery<TurnDetailResponse>(
    detailKey,
    (signal) => fetchTurnDetail(turnId, token, signal),
    { enabled: Boolean(turnId) },
  );

  const advancedFromFilters: AdvancedDraft = useMemo(
    () => ({
      q: filters.q,
      failure: filters.failure,
      route: filters.route,
      operation: filters.operation,
      minTtfr: filters.minTtfr,
      maxTtfr: filters.maxTtfr,
      minTtfa: filters.minTtfa,
      maxTtfa: filters.maxTtfa,
    }),
    [
      filters.q,
      filters.failure,
      filters.route,
      filters.operation,
      filters.minTtfr,
      filters.maxTtfr,
      filters.minTtfa,
      filters.maxTtfa,
    ],
  );
  const [draft, setDraft] = useState<AdvancedDraft>(advancedFromFilters);
  const [formError, setFormError] = useState("");
  const cursorStack = useRef<string[]>([]);

  useEffect(() => {
    setDraft(advancedFromFilters);
  }, [advancedFromFilters]);
  useEffect(() => {
    cursorStack.current = [];
  }, [baseKey, refreshNonce]);

  if (turnId) {
    if (detailQuery.data && detailQuery.key === detailKey) {
      return (
        <TurnDetailView
          key={detailQuery.data.fact.turnId}
          detail={detailQuery.data}
          adminMode={adminMode}
          token={token}
          onBack={() => update({ turn: "" })}
          update={update}
          onAuth={onAuth}
        />
      );
    }
    return (
      <div className="card turn-detail-state">
        <button type="button" className="btn btn-sm" onClick={() => update({ turn: "" })}>
          ← 返回列表
        </button>
        {detailQuery.error ? (
          <>
            {detailQuery.error.status === 404 ? (
              <div className="notice notice-warn">若遥测 2.0 接口已启用，该轮次可能不存在、已过保留期，或来自其它实例。</div>
            ) : null}
            <ApiErrorView error={detailQuery.error} onRetry={detailQuery.reload} onAuth={onAuth} />
          </>
        ) : (
          <LoadingState label="正在加载轮次详情…" />
        )}
      </div>
    );
  }

  const data = listQuery.data && listQuery.key === listKey ? listQuery.data : undefined;
  const items = data?.items ?? [];
  const hasTurnFilters = Boolean(
    filters.q ||
      filters.quick !== "all" ||
      filters.failure ||
      filters.route ||
      filters.operation ||
      filters.minTtfr ||
      filters.maxTtfr ||
      filters.minTtfa ||
      filters.maxTtfa,
  );

  function applyQuick(key: QuickFilter): void {
    update({
      ...ADVANCED_RESET,
      quick: key,
      ...(key === "fallback" ? { route: "local_fallback_timeout" } : {}),
      ...(key === "slow" ? { minTtfr: "800" } : {}),
      cursor: "",
      turn: "",
    });
  }

  function clearTurnFilters(): void {
    setFormError("");
    update({ ...ADVANCED_RESET, cursor: "", turn: "" });
  }

  function submitAdvanced(event: FormEvent<HTMLFormElement>): void {
    event.preventDefault();
    const cleaned: AdvancedDraft = {
      q: draft.q.trim(),
      failure: draft.failure,
      route: draft.route,
      operation: draft.operation.trim(),
      minTtfr: draft.minTtfr.trim(),
      maxTtfr: draft.maxTtfr.trim(),
      minTtfa: draft.minTtfa.trim(),
      maxTtfa: draft.maxTtfa.trim(),
    };
    const error = validateDraft(cleaned);
    if (error) {
      setFormError(error);
      return;
    }
    setFormError("");
    update({ ...cleaned, quick: "all", cursor: "", turn: "" });
  }

  function nextPage(): void {
    const nextCursor = data?.nextCursor;
    if (!nextCursor) return;
    if (!filters.cursor) cursorStack.current = [];
    cursorStack.current.push(filters.cursor);
    update({ cursor: nextCursor });
  }

  function previousPage(): void {
    const previous = cursorStack.current.pop();
    update({ cursor: previous ?? "" });
  }

  function setField<K extends keyof AdvancedDraft>(key: K, value: AdvancedDraft[K]): void {
    setDraft((previous) => ({ ...previous, [key]: value }));
  }

  return (
    <section className="card turns-explorer" aria-label="轮次检索">
      <div className="section-head">
        <div>
          <h2 className="card-title">轮次检索与端云并行瀑布流</h2>
          <p className="card-subtitle">
            游标分页（每页 50 条）· 窗口 {formatDateTime(window.from)} → {formatDateTime(window.to)}（半开）
            · 点击任意行查看 6 泳道瀑布流
          </p>
        </div>
      </div>

      <div className="quick-row">
        <div className="quick-chips" role="group" aria-label="快捷筛选">
          {QUICK_FILTERS.map((filter) => (
            <button
              key={filter.key}
              type="button"
              className={`chip${filters.quick === filter.key ? " is-active" : ""}`}
              aria-pressed={filters.quick === filter.key}
              onClick={() => applyQuick(filter.key)}
            >
              {filter.label}
            </button>
          ))}
        </div>
        {hasTurnFilters ? (
          <button type="button" className="btn btn-sm" onClick={clearTurnFilters}>
            清除检索条件
          </button>
        ) : null}
      </div>

      <form className="advanced-filters" onSubmit={submitAdvanced} aria-label="高级筛选">
        <label className="field field-wide">
          <span>搜索 q</span>
          <input
            className="input"
            type="search"
            aria-label="搜索 q"
            placeholder="turn_id / deviceId / operationId / 转写（受权）"
            value={draft.q}
            onChange={(event) => setField("q", event.target.value)}
          />
        </label>
        <label className="field">
          <span>失败类型 failure</span>
          <select
            className="select"
            aria-label="失败类型 failure"
            value={draft.failure}
            onChange={(event) => setField("failure", event.target.value)}
          >
            <option value="">全部</option>
            {FAILURE_KEYS.map((key) => (
              <option key={key} value={key}>
                {FAILURE_LABELS[key]}
              </option>
            ))}
          </select>
        </label>
        <label className="field">
          <span>最终路由 route</span>
          <select
            className="select"
            aria-label="最终路由 route"
            value={draft.route}
            onChange={(event) => setField("route", event.target.value)}
          >
            <option value="">全部</option>
            {ROUTE_KEYS.map((key) => (
              <option key={key} value={key}>
                {ROUTE_LABELS[key]}
              </option>
            ))}
          </select>
        </label>
        <label className="field">
          <span>动作 operationId</span>
          <input
            className="input"
            aria-label="动作 operationId"
            placeholder="例如 climate.set"
            value={draft.operation}
            onChange={(event) => setField("operation", event.target.value)}
          />
        </label>
        <label className="field field-num">
          <span>TTFR 下限 minTtfr (ms)</span>
          <input
            className="input"
            type="number"
            min={0}
            aria-label="TTFR 下限 minTtfr (ms)"
            value={draft.minTtfr}
            onChange={(event) => setField("minTtfr", event.target.value)}
          />
        </label>
        <label className="field field-num">
          <span>TTFR 上限 maxTtfr (ms)</span>
          <input
            className="input"
            type="number"
            min={0}
            aria-label="TTFR 上限 maxTtfr (ms)"
            value={draft.maxTtfr}
            onChange={(event) => setField("maxTtfr", event.target.value)}
          />
        </label>
        <label className="field field-num">
          <span>TTFA 下限 minTtfa (ms)</span>
          <input
            className="input"
            type="number"
            min={0}
            aria-label="TTFA 下限 minTtfa (ms)"
            value={draft.minTtfa}
            onChange={(event) => setField("minTtfa", event.target.value)}
          />
        </label>
        <label className="field field-num">
          <span>TTFA 上限 maxTtfa (ms)</span>
          <input
            className="input"
            type="number"
            min={0}
            aria-label="TTFA 上限 maxTtfa (ms)"
            value={draft.maxTtfa}
            onChange={(event) => setField("maxTtfa", event.target.value)}
          />
        </label>
        <div className="advanced-actions">
          <button type="submit" className="btn btn-primary btn-sm">
            应用筛选
          </button>
          <button
            type="button"
            className="btn btn-sm"
            onClick={() => {
              setDraft(ADVANCED_RESET);
              setFormError("");
            }}
          >
            清空草稿
          </button>
        </div>
        {formError ? (
          <div className="form-error" role="alert">
            {formError}
          </div>
        ) : null}
      </form>

      <div className="turns-results">
        {listQuery.error && !data ? (
          <ApiErrorView error={listQuery.error} onRetry={listQuery.reload} onAuth={onAuth} />
        ) : !data ? (
          <LoadingState label="正在查询轮次…" />
        ) : (
          <>
            <div className="turns-meta">
              <span>
                命中 <b>{data.total ?? items.length}</b> 轮次 · 当前页 {items.length} 条 · 游标分页
              </span>
              <span className="muted">
                {filters.quick === "abnormal" ? "仅明确异常（服务端 abnormal 筛选）· " : ""}
                按 start_epoch_ms DESC, turn_id DESC 排序
              </span>
            </div>

            {listQuery.error ? (
              <div className="notice notice-warn" role="alert">
                刷新轮次列表失败：{errorCopy(listQuery.error).title}
                <button type="button" className="btn btn-sm" onClick={listQuery.reload}>
                  重试
                </button>
              </div>
            ) : null}

            {items.length === 0 ? (
              <EmptyState
                title="当前筛选条件下暂无匹配轮次"
                hint="尝试放宽时间范围、切换快捷筛选或清除高级条件。"
              >
                {hasTurnFilters ? (
                  <button type="button" className="btn btn-sm" onClick={clearTurnFilters}>
                    清除检索条件
                  </button>
                ) : null}
              </EmptyState>
            ) : (
              <div className="table-wrap">
                <table className="data-table turns-table" aria-label="遥测轮次列表">
                  <thead>
                    <tr>
                      <th>时间 / turnId</th>
                      <th>入口</th>
                      <th>设备 / 渠道 / 版本</th>
                      <th>识别摘要</th>
                      <th>回答文本</th>
                      <th>业务域 / 动作</th>
                      <th>最终路由</th>
                      <th>仲裁 / 执行 / 播放</th>
                      <th className="num">TTFR</th>
                      <th className="num">TTFA</th>
                      <th>失败</th>
                    </tr>
                  </thead>
                  <tbody>
                    {items.map((turn) => {
                      const summary = turn.asrCloud || turn.asrLocal;
                      const failure = turn.primaryFailure ?? "none";
                      const route = turn.finalRoute ?? "absent";
                      const open = () => update({ turn: turn.turnId });
                      return (
                        <tr
                          key={turn.turnId}
                          className="clickable-row turn-row"
                          data-turn-id={turn.turnId}
                          onClick={open}
                        >
                          <td className="nowrap">
                            <button
                              type="button"
                              className="linkish time-link"
                              aria-label={`查看轮次 ${turn.turnId}`}
                              onClick={(event) => {
                                event.stopPropagation();
                                open();
                              }}
                            >
                              {formatDateTime(turn.startEpochMs)}
                            </button>
                            <div className="cell-sub mono">{turn.turnId}</div>
                          </td>
                          <td className="nowrap">
                            <span className="pill pill-muted">{labelEntry(turn.entryType)}</span>
                          </td>
                          <td className="nowrap">
                            <div className="cell-main">
                              {turn.deviceId || "—"}
                              {turn.deviceModel ? <span className="muted"> · {turn.deviceModel}</span> : null}
                            </div>
                            <div className="cell-sub">
                              {labelFlavor(turn.appFlavor)} · {turn.appVersion || "版本未知"}
                            </div>
                          </td>
                          <td className="transcript-cell">
                            <div className="transcript" title={summary ?? undefined}>
                              {summary
                                ? summary === "[redacted]"
                                  ? "已脱敏"
                                  : summary
                                : "（识别为空）"}
                            </div>
                            <div className="cell-flags">
                              {turn.hasLateEvent ? <span className="mini-flag mini-flag-warn">迟到</span> : null}
                              {turn.hasBadPayload ? <span className="mini-flag mini-flag-warn">坏载荷</span> : null}
                              {turn.hasConflict ? <span className="mini-flag mini-flag-warn">冲突</span> : null}
                              {turn.latencyState === "invalid" ? (
                                <span className="mini-flag mini-flag-bad">延迟非法</span>
                              ) : null}
                            </div>
                          </td>
                          <td className="transcript-cell">
                            <div className="transcript" title={turn.replyText ?? undefined}>
                              {turn.replyText
                                ? turn.replyText === "[redacted]"
                                  ? "已脱敏"
                                  : turn.replyText
                                : "（无回答）"}
                            </div>
                          </td>
                          <td className="nowrap">
                            <div className="cell-main">{labelDomain(turn.domain)}</div>
                            <div className="cell-sub mono">{turn.operationId || "—"}</div>
                          </td>
                          <td className="nowrap">
                            <span className={`route-text route-${route}`}>{ROUTE_LABELS[route] ?? route}</span>
                          </td>
                          <td className="nowrap">
                            <StatusDots turn={turn} />
                          </td>
                          <td
                            className={`num mono nowrap${
                              turn.ttfrMs != null && turn.ttfrMs >= 800 ? " tone-warn-text" : ""
                            }`}
                          >
                            {formatMs(turn.ttfrMs)}
                          </td>
                          <td className="num mono nowrap">{formatMs(turn.ttfaMs)}</td>
                          <td className="nowrap">
                            {failure !== "none" ? (
                              <span className="pill pill-error">{FAILURE_LABELS[failure] ?? failure}</span>
                            ) : (
                              <span className="muted">—</span>
                            )}
                          </td>
                        </tr>
                      );
                    })}
                  </tbody>
                </table>
              </div>
            )}

            <div className="pagination">
              <span className="muted">
                命中总数 {data.total ?? 0} 条 · {filters.cursor ? "后续页（游标）" : "第 1 页"} · 本页 {items.length} 条
              </span>
              <div className="pagination-actions">
                <button
                  type="button"
                  className="btn btn-sm"
                  disabled={!filters.cursor}
                  onClick={previousPage}
                >
                  上一页
                </button>
                {filters.cursor ? (
                  <button type="button" className="btn btn-sm" onClick={() => update({ cursor: "" })}>
                    回到第一页
                  </button>
                ) : null}
                <button
                  type="button"
                  className="btn btn-sm btn-primary"
                  disabled={!data.nextCursor}
                  onClick={nextPage}
                >
                  下一页
                </button>
              </div>
            </div>
          </>
        )}
      </div>
    </section>
  );
}
