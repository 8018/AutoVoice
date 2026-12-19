import type { ReactNode } from "react";
import { errorCopy, type ApiError } from "../lib/fetchJson";

interface ErrorProps {
  error: ApiError;
  onRetry?: () => void;
  onAuth?: () => void;
  compact?: boolean;
}

export function ApiErrorView({ error, onRetry, onAuth, compact = false }: ErrorProps) {
  const copy = errorCopy(error);
  const canAuth = error.status === 401 || error.status === 403;
  const detail = error.detail && error.detail !== copy.title ? error.detail : "";
  return (
    <div className={`state state-error${compact ? " state-compact" : ""}`} role="alert">
      <div className="state-title">{copy.title}</div>
      <div className="state-hint">{copy.hint}</div>
      {detail ? <div className="state-detail">{detail}</div> : null}
      <div className="state-actions">
        {onRetry ? (
          <button type="button" className="btn btn-sm" onClick={onRetry}>
            重试
          </button>
        ) : null}
        {canAuth && onAuth ? (
          <button type="button" className="btn btn-sm btn-primary" onClick={onAuth}>
            打开令牌设置
          </button>
        ) : null}
      </div>
    </div>
  );
}

export function LoadingState({ label = "正在加载…" }: { label?: string }) {
  return (
    <div className="state state-loading" role="status" aria-live="polite">
      <span className="spinner" aria-hidden="true" />
      <span>{label}</span>
    </div>
  );
}

export function EmptyState({
  title,
  hint,
  children,
}: {
  title: string;
  hint?: string;
  children?: ReactNode;
}) {
  return (
    <div className="state state-empty">
      <div className="state-title">{title}</div>
      {hint ? <div className="state-hint">{hint}</div> : null}
      {children}
    </div>
  );
}

export function InlineNotice({
  tone = "info",
  children,
}: {
  tone?: "info" | "warn" | "bad" | "ok";
  children: ReactNode;
}) {
  return (
    <div className={`notice notice-${tone}`} role={tone === "bad" ? "alert" : "status"}>
      {children}
    </div>
  );
}
