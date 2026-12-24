import { useEffect, useMemo, useState } from "react";
import DomainsAndCompare from "./components/DomainsAndCompare";
import GlobalFilterBar from "./components/GlobalFilterBar";
import LiveTailConsole from "./components/LiveTailConsole";
import OverviewDashboard from "./components/OverviewDashboard";
import TurnsExplorer from "./components/TurnsExplorer";
import { useApiQuery } from "./hooks/useApiQuery";
import { useTelemetryWindow } from "./hooks/useTelemetryWindow";
import { useUrlFilters } from "./hooks/useUrlFilters";
import {
  buildOptionsParams,
  fetchOverview,
  type AvailableFilters,
  type OverviewResponse,
} from "./lib/api";
import { copyToClipboard } from "./lib/clipboard";
import { TABS, type TabKey, type UrlFilters } from "./lib/filters";
import { formatClock } from "./lib/format";
import { loadAdminMode, loadToken, saveAdminMode, saveToken } from "./lib/token";

function BrandMark() {
  return (
    <span className="brand-mark" aria-hidden="true">
      <svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
        <path d="M12 2a3 3 0 0 0-3 3v7a3 3 0 0 0 6 0V5a3 3 0 0 0-3-3Z" />
        <path d="M19 10v2a7 7 0 0 1-14 0v-2" />
        <line x1="12" x2="12" y1="19" y2="22" />
      </svg>
    </span>
  );
}

export default function App() {
  const { filters, setFilters, resetScope, shareUrl } = useUrlFilters();
  const timeWindow = useTelemetryWindow(filters);
  const [token, setToken] = useState<string>(() => loadToken());
  const [tokenDraft, setTokenDraft] = useState<string>(() => loadToken());
  const [adminMode, setAdminMode] = useState<boolean>(() => loadAdminMode());
  const [tokenOpen, setTokenOpen] = useState(false);
  const [toast, setToast] = useState("");
  const [refreshNonce, setRefreshNonce] = useState(0);
  const [overviewAvailable, setOverviewAvailable] = useState<AvailableFilters | undefined>(undefined);

  const optionsParams = buildOptionsParams({ from: timeWindow.from, to: timeWindow.to });
  const optionsKey = `filter-options:${timeWindow.from}:${timeWindow.to}:${token}:${refreshNonce}`;
  const optionsQuery = useApiQuery<OverviewResponse>(
    optionsKey,
    (signal) => fetchOverview(optionsParams, token, signal),
    { enabled: filters.tab !== "overview" },
  );
  const available: AvailableFilters | undefined =
    filters.tab === "overview"
      ? (overviewAvailable ?? optionsQuery.data?.availableFilters)
      : (optionsQuery.data?.availableFilters ?? overviewAvailable);

  useEffect(() => {
    if (!toast) return;
    const timer = window.setTimeout(() => setToast(""), 4000);
    return () => window.clearTimeout(timer);
  }, [toast]);

  const filterOptions = useMemo(
    () => ({
      devices: available?.devices ?? [],
      versions: available?.versions ?? [],
      flavors: available?.flavors ?? [],
    }),
    [available],
  );

  function selectTab(tab: TabKey): void {
    const patch: Partial<UrlFilters> = { tab, turn: "", cursor: "" };
    if (tab === "live" || tab === "domains") patch.domain = "";
    setFilters(patch);
  }

  function refreshAll(): void {
    timeWindow.reanchor();
    setRefreshNonce((value) => value + 1);
    setToast("已刷新当前视图");
  }

  async function copyShare(): Promise<void> {
    const ok = await copyToClipboard(shareUrl());
    setToast(ok ? "分享链接已复制（包含当前筛选与视图）" : "复制失败，请手动复制地址栏 URL");
  }

  function saveAccessToken(): void {
    const trimmed = tokenDraft.trim();
    saveToken(trimmed);
    setToken(trimmed);
    setToast(trimmed ? "访问令牌已保存到本会话（sessionStorage）" : "已清除访问令牌");
  }

  function clearAccessToken(): void {
    saveToken("");
    setTokenDraft("");
    setToken("");
    setToast("已清除访问令牌");
  }

  function toggleAdminMode(enabled: boolean): void {
    setAdminMode(enabled);
    saveAdminMode(enabled);
  }

  function openTokenPanel(): void {
    setTokenOpen(true);
  }

  const workstations = (() => {
    switch (filters.tab) {
      case "turns":
        return (
          <TurnsExplorer
            filters={filters}
            window={timeWindow}
            token={token}
            update={setFilters}
            refreshNonce={refreshNonce}
            onAuth={openTokenPanel}
            adminMode={adminMode}
          />
        );
      case "live":
        return (
          <LiveTailConsole
            filters={filters}
            token={token}
            update={setFilters}
            onAuth={openTokenPanel}
            adminMode={adminMode}
            availableDevices={filterOptions.devices}
          />
        );
      case "domains":
        return (
          <DomainsAndCompare
            filters={filters}
            window={timeWindow}
            token={token}
            update={setFilters}
            refreshNonce={refreshNonce}
            onAuth={openTokenPanel}
            availableFilters={available}
          />
        );
      case "overview":
      default:
        return (
          <OverviewDashboard
            filters={filters}
            window={timeWindow}
            token={token}
            update={setFilters}
            refreshNonce={refreshNonce}
            onAuth={openTokenPanel}
            onPollWindow={timeWindow.reanchor}
            onAvailableFilters={setOverviewAvailable}
          />
        );
    }
  })();

  return (
    <div className="shell">
      <header className="app-header card">
        <div className="brand-row">
          <div className="brand">
            <BrandMark />
            <div className="brand-text">
              <div className="brand-eyebrow">
                AUTOVOICE / 遥测 <span className="pill pill-muted">口径 v2</span>
              </div>
              <h1>车载语音链路可观测性与质量决策台</h1>
            </div>
          </div>
          <div className="header-actions">
            <span className="auto-status" title="总览工作台每 60 秒在后台刷新；新数据会先以提示条出现，不打断当前视图">
              <span className="live-dot is-live" aria-hidden="true" />
              总览自动更新
            </span>
            <button type="button" className="btn btn-sm" onClick={refreshAll}>
              刷新
            </button>
            <button type="button" className="btn btn-sm" onClick={() => void copyShare()}>
              复制分享链接
            </button>
            <button
              type="button"
              className={`btn btn-sm${tokenOpen ? " is-active" : ""}`}
              onClick={() => setTokenOpen((open) => !open)}
              aria-expanded={tokenOpen}
              aria-controls="token-panel"
            >
              令牌{token ? " ●" : ""}
            </button>
          </div>
        </div>

        <nav className="tabs" role="tablist" aria-label="工作台">
          {TABS.map((tab) => (
            <button
              key={tab.key}
              type="button"
              role="tab"
              aria-selected={filters.tab === tab.key}
              className={`tab${filters.tab === tab.key ? " is-active" : ""}`}
              onClick={() => selectTab(tab.key)}
            >
              {tab.label}
            </button>
          ))}
        </nav>

        <GlobalFilterBar
          filters={filters}
          window={timeWindow}
          update={setFilters}
          resetScope={resetScope}
          available={filterOptions}
          onReanchor={timeWindow.reanchor}
        />
      </header>

      {tokenOpen ? (
        <section className="card token-panel" id="token-panel" aria-label="访问令牌设置">
          <div className="section-head">
            <div>
              <h2 className="card-title">访问令牌与管理员模式</h2>
              <p className="card-subtitle">
                viewer 或 admin 令牌均可查询；诊断录音与诊断窗口需要管理员令牌。令牌仅保存在本会话的
                sessionStorage，只通过 X-Telemetry-Token 请求头发送，绝不写入 URL。
              </p>
            </div>
            <button type="button" className="btn btn-sm" onClick={() => setTokenOpen(false)}>
              关闭
            </button>
          </div>
          <form
            className="token-form"
            onSubmit={(event) => {
              event.preventDefault();
              saveAccessToken();
            }}
          >
            <label className="field field-wide">
              <span>遥测访问令牌</span>
              <input
                className="input"
                type="password"
                aria-label="遥测访问令牌"
                autoComplete="off"
                placeholder="可选；viewer / admin 令牌"
                value={tokenDraft}
                onChange={(event) => setTokenDraft(event.target.value)}
              />
            </label>
            <button type="submit" className="btn btn-sm btn-primary">
              保存令牌
            </button>
            <button type="button" className="btn btn-sm" onClick={clearAccessToken}>
              清除令牌
            </button>
          </form>
          <div className="token-panel-row">
            <label className="check-label">
              <input
                type="checkbox"
                checked={adminMode}
                onChange={(event) => toggleAdminMode(event.target.checked)}
              />
              管理员模式（显示诊断录音 / 诊断窗口控件）
            </label>
            <span className="muted" role="status">
              {token ? "当前已保存令牌（已隐藏）" : "当前未设置令牌（仅适用于未开启鉴权的部署）"}
            </span>
          </div>
          <p className="hint">
            管理员模式只是前端显隐开关，所有权限仍由服务端 RBAC 强制校验；401/403 会明确提示。
          </p>
        </section>
      ) : null}

      <main className="app-main">{workstations}</main>

      <footer className="app-footer muted">
        <span>AUTOVOICE / 遥测 2.0 · 统一口径 v2 · 半开窗口 [from, to)</span>
        <span>
          时间按浏览器本地时区显示 · 数据截至 {formatClock(optionsQuery.data?.asOfMs)} · 筛选条件与 URL
          双向同步，可直接复制分享
        </span>
      </footer>

      <div className={`toast${toast ? " is-visible" : ""}`} role="status" aria-live="polite">
        {toast}
      </div>
    </div>
  );
}
