import { useEffect, useState } from "react";
import { APP_FLAVORS, DOMAINS, ENTRY_TYPES } from "../generated/schemaV2";
import {
  MAX_WINDOW_MS,
  RANGE_OPTIONS,
  hasScopeFilters,
  type PresetRange,
  type TimeWindow,
  type UrlFilters,
} from "../lib/filters";
import { labelDomain, labelEntry, labelFlavor } from "../lib/labels";
import { formatDateTime, fromDatetimeLocal, toDatetimeLocal } from "../lib/format";

interface Props {
  filters: UrlFilters;
  window: TimeWindow;
  update: (patch: Partial<UrlFilters>, options?: { replace?: boolean }) => void;
  resetScope: () => void;
  available: {
    devices: string[];
    versions: string[];
    flavors?: string[];
  };
  /** Re-anchors the rolling window when the user clicks the already-active preset range. */
  onReanchor?: () => void;
}

function unique(values: string[]): string[] {
  return Array.from(new Set(values.filter(Boolean)));
}

/**
 * Global filter bar: rolling 1h / 24h / 7d and custom time windows plus flavor, version,
 * entry, device and (where relevant) domain. Every change is persisted in the URL.
 */
export default function GlobalFilterBar({
  filters,
  window,
  update,
  resetScope,
  available,
  onReanchor,
}: Props) {
  const [editorOpen, setEditorOpen] = useState(filters.range === "custom");
  const [fromDraft, setFromDraft] = useState(() =>
    toDatetimeLocal(filters.range === "custom" && filters.from != null ? filters.from : window.from),
  );
  const [toDraft, setToDraft] = useState(() =>
    toDatetimeLocal(filters.range === "custom" && filters.to != null ? filters.to : window.to),
  );
  const [error, setError] = useState("");

  useEffect(() => {
    if (filters.range === "custom" && filters.from != null && filters.to != null) {
      setEditorOpen(true);
      setFromDraft(toDatetimeLocal(filters.from));
      setToDraft(toDatetimeLocal(filters.to));
      setError("");
    } else if (filters.range !== "custom") {
      setEditorOpen(false);
      setError("");
    }
  }, [filters.range, filters.from, filters.to]);

  function choosePreset(range: PresetRange): void {
    setEditorOpen(false);
    setError("");
    if (filters.range === range) {
      onReanchor?.();
    }
    update({ range, from: null, to: null, cursor: "", turn: "" });
  }

  function openCustom(): void {
    setFromDraft(toDatetimeLocal(filters.range === "custom" && filters.from != null ? filters.from : window.from));
    setToDraft(toDatetimeLocal(filters.range === "custom" && filters.to != null ? filters.to : window.to));
    setError("");
    setEditorOpen(true);
  }

  function applyCustom(): void {
    const from = fromDatetimeLocal(fromDraft);
    const to = fromDatetimeLocal(toDraft);
    if (!Number.isFinite(from) || !Number.isFinite(to)) {
      setError("请输入有效的开始和结束时间。");
      return;
    }
    if (from < 0) {
      setError("开始时间不能早于 Unix epoch。");
      return;
    }
    if (to <= from) {
      setError("结束时间必须晚于开始时间。");
      return;
    }
    if (to - from > MAX_WINDOW_MS) {
      setError("自定义范围跨度最多 7 天。");
      return;
    }
    setError("");
    update({ range: "custom", from, to, cursor: "", turn: "" });
  }

  function cancelCustom(): void {
    if (filters.range === "custom") {
      update({ range: "24h", from: null, to: null, cursor: "", turn: "" });
    }
    setEditorOpen(false);
    setError("");
  }

  function setFilter(
    key: "flavor" | "version" | "entry" | "device" | "domain",
    value: string,
  ): void {
    update({ [key]: value, cursor: "", turn: "" } as Partial<UrlFilters>);
  }

  const deviceValues = unique([...available.devices, filters.device]);
  const versionValues = unique([...available.versions, filters.version]);
  const flavorValues = unique([...APP_FLAVORS, ...(available.flavors ?? []), filters.flavor]);
  const showDomain = filters.tab === "overview" || filters.tab === "turns";

  return (
    <section className="filter-bar" aria-label="全局筛选">
      <div className="filter-row">
        <div className="filter-group">
          <span className="filter-group-label">时间</span>
          <div className="segmented segmented-wrap" role="group" aria-label="时间范围">
            {RANGE_OPTIONS.map((option) => (
              <button
                key={option.key}
                type="button"
                className={filters.range === option.key ? "is-active" : ""}
                aria-pressed={filters.range === option.key}
                onClick={() => choosePreset(option.key)}
              >
                {option.label}
              </button>
            ))}
            <button
              type="button"
              className={filters.range === "custom" ? "is-active" : ""}
              aria-pressed={filters.range === "custom"}
              onClick={openCustom}
            >
              自定义
            </button>
          </div>
        </div>

        <label className="filter-field">
          <span>渠道</span>
          <select
            className="select"
            aria-label="渠道"
            value={filters.flavor}
            onChange={(event) => setFilter("flavor", event.target.value)}
          >
            <option value="">全部渠道</option>
            {flavorValues.map((value) => (
              <option key={value} value={value}>
                {labelFlavor(value)}
              </option>
            ))}
          </select>
        </label>

        <label className="filter-field">
          <span>版本</span>
          <select
            className="select"
            aria-label="版本"
            value={filters.version}
            onChange={(event) => setFilter("version", event.target.value)}
          >
            <option value="">全部版本</option>
            {versionValues.map((value) => (
              <option key={value} value={value}>
                {value}
              </option>
            ))}
          </select>
        </label>

        <label className="filter-field">
          <span>入口</span>
          <select
            className="select"
            aria-label="入口"
            value={filters.entry}
            onChange={(event) => setFilter("entry", event.target.value)}
          >
            <option value="">全部入口</option>
            {ENTRY_TYPES.map((value) => (
              <option key={value} value={value}>
                {labelEntry(value)}
              </option>
            ))}
          </select>
        </label>

        <label className="filter-field">
          <span>设备</span>
          <select
            className="select"
            aria-label="设备"
            value={filters.device}
            onChange={(event) => setFilter("device", event.target.value)}
          >
            <option value="">全部设备</option>
            {deviceValues.map((value) => (
              <option key={value} value={value}>
                {value}
              </option>
            ))}
          </select>
        </label>

        {showDomain ? (
          <label className="filter-field">
            <span>业务域</span>
            <select
              className="select"
              aria-label="业务域"
              value={filters.domain}
              onChange={(event) => setFilter("domain", event.target.value)}
            >
              <option value="">全部业务域</option>
              {DOMAINS.map((value) => (
                <option key={value} value={value}>
                  {labelDomain(value)}
                </option>
              ))}
            </select>
          </label>
        ) : null}

        {hasScopeFilters(filters) ? (
          <button type="button" className="btn btn-sm reset-filters" onClick={resetScope}>
            清除筛选
          </button>
        ) : null}
        <span className="filter-window muted" title="窗口为半开区间 [from, to)；预设窗口在切换或手动刷新时重新锚定">
          {formatDateTime(window.from)} → {formatDateTime(window.to)}
        </span>
      </div>

      {editorOpen ? (
        <div className="custom-range" role="group" aria-label="自定义时间范围">
          <label className="filter-field">
            <span>开始</span>
            <input
              className="input"
              type="datetime-local"
              step={1}
              aria-label="自定义开始时间"
              value={fromDraft}
              onChange={(event) => setFromDraft(event.target.value)}
            />
          </label>
          <label className="filter-field">
            <span>结束</span>
            <input
              className="input"
              type="datetime-local"
              step={1}
              aria-label="自定义结束时间"
              value={toDraft}
              onChange={(event) => setToDraft(event.target.value)}
            />
          </label>
          <button type="button" className="btn btn-sm btn-primary" onClick={applyCustom}>
            应用范围
          </button>
          <button type="button" className="btn btn-sm" onClick={cancelCustom}>
            {filters.range === "custom" ? "改用最近 24 小时" : "取消"}
          </button>
          {error ? (
            <span className="form-error" role="alert">
              {error}
            </span>
          ) : (
            <span className="muted small">半开区间 [开始, 结束)，跨度最多 7 天；使用本地时区。</span>
          )}
        </div>
      ) : null}
    </section>
  );
}
