import type { OverviewResponse } from "../lib/api";
import type { ApiError } from "../lib/fetchJson";
import type { UrlFilters } from "../lib/filters";
import { formatCount, formatMs, formatPercent } from "../lib/format";
import { labelDomain } from "../lib/labels";
import { ApiErrorView, EmptyState, LoadingState } from "./StateViews";

interface Props {
  data: OverviewResponse | undefined;
  ready: boolean;
  error: ApiError | undefined;
  domainEntries: string[];
  onRetry: () => void;
  onAuth?: () => void;
  update: (patch: Partial<UrlFilters>, options?: { replace?: boolean }) => void;
}

export default function DomainHealthPanel({
  data,
  ready,
  error,
  domainEntries,
  onRetry,
  onAuth,
  update,
}: Props) {
  return (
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
      {error ? (
        <ApiErrorView error={error} onRetry={onRetry} onAuth={onAuth} compact />
      ) : !data || !ready ? (
        <LoadingState label="正在加载业务域健康…" />
      ) : domainEntries.length === 0 ? (
        <EmptyState title="当前窗口暂无业务域数据" hint="调整时间范围或清除全局筛选后重试。" />
      ) : (
        <div className="domain-grid">
          {domainEntries.map((key) => {
            const domain = data.domains?.[key];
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
  );
}
