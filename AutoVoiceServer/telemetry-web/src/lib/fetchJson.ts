export type ApiErrorKind = "http" | "network" | "timeout" | "bad_response";

/** Error type shared by all telemetry v2 fetch helpers (JSON and SSE). */
export class ApiError extends Error {
  readonly kind: ApiErrorKind;
  readonly status: number;
  readonly detail: string;

  constructor(kind: ApiErrorKind, status: number, message: string, detail = "") {
    super(message);
    this.name = "ApiError";
    this.kind = kind;
    this.status = status;
    this.detail = detail;
  }
}

export function isAbortError(error: unknown): boolean {
  return (
    (error instanceof DOMException && error.name === "AbortError") ||
    (error instanceof Error && (error.name === "AbortError" || /aborted|abort/i.test(error.message)))
  );
}

function detailFromText(text: string): string {
  const raw = text.trim();
  if (!raw) return "";
  try {
    const parsed: unknown = JSON.parse(raw);
    if (parsed && typeof parsed === "object") {
      const body = parsed as Record<string, unknown>;
      const candidate = body.message ?? body.detail ?? body.error ?? body.title;
      if (typeof candidate === "string" && candidate.trim()) return candidate.trim();
    }
  } catch {
    // Plain-text error body: use it as the detail below.
  }
  return raw.slice(0, 300);
}

export async function apiErrorFromResponse(response: Response): Promise<ApiError> {
  let detail = "";
  try {
    detail = detailFromText(await response.text());
  } catch {
    detail = "";
  }
  const status = response.status;
  let message: string;
  if (status === 401) message = "需要遥测查看权限 (401)";
  else if (status === 403) message = "当前令牌无权访问 (403)";
  else if (status === 404) message = "遥测接口不可用 (404)";
  else if (status === 503) message = "遥测服务暂不可用 (503)";
  else if (status === 400) message = "查询参数无效 (400)";
  else message = `遥测查询失败 (HTTP ${status})`;
  return new ApiError("http", status, message, detail);
}

export function toApiError(error: unknown): ApiError {
  if (error instanceof ApiError) return error;
  if (error instanceof Error) return new ApiError("network", 0, "无法连接遥测服务", error.message);
  return new ApiError("network", 0, "无法连接遥测服务", String(error ?? ""));
}

export interface ErrorCopy {
  title: string;
  hint: string;
}

/** Human-facing copy for every failure mode the workstations must tolerate. */
export function errorCopy(error: unknown): ErrorCopy {
  const api = toApiError(error);
  if (api.kind === "timeout") {
    return { title: "遥测查询超时", hint: "服务端在限定时间内未响应，请重试或检查网络连接。" };
  }
  if (api.kind === "network") {
    return { title: "无法连接遥测服务", hint: "请确认网关可达、网络正常，然后重试。" };
  }
  if (api.kind === "bad_response") {
    return { title: "响应格式无法解析", hint: "服务端返回了非预期内容，请稍后重试或检查服务日志。" };
  }
  switch (api.status) {
    case 400:
      return { title: "查询参数无效 (400)", hint: api.detail || "请检查时间范围与筛选条件后重试。" };
    case 401:
      return {
        title: "需要遥测查看权限 (401)",
        hint: "请在右上角「令牌」中填入 viewer 或 admin 令牌（仅保存在本会话）。",
      };
    case 403:
      return {
        title: "当前令牌无权访问 (403)",
        hint: "该操作需要管理员令牌，或令牌权限不足；请切换令牌后重试。",
      };
    case 404:
      return {
        title: "遥测 2.0 接口未启用 (404)",
        hint: "服务端可能尚未开启 v2 查询接口（autovoice.telemetry.v2-enabled），请确认部署版本。",
      };
    case 503:
      return {
        title: "遥测查询服务暂不可用 (503)",
        hint: "服务可能正在启动或暂时繁忙，请稍后重试。",
      };
    default:
      return { title: api.message, hint: api.detail || "请稍后重试；若持续失败请检查网关日志。" };
  }
}

export const DEFAULT_FETCH_TIMEOUT_MS = 15_000;

export interface FetchJsonOptions {
  token?: string;
  signal?: AbortSignal;
  method?: "GET" | "POST" | "DELETE";
  /** Abort the request if it does not settle within this duration. Set 0 to disable. */
  timeoutMs?: number;
}

/** Only adds X-Telemetry-Token when the token is non-empty (never in the URL). */
export function authHeaders(token: string | undefined, extra: Record<string, string> = {}): Record<string, string> {
  const headers: Record<string, string> = { ...extra };
  const trimmed = (token ?? "").trim();
  if (trimmed) headers["X-Telemetry-Token"] = trimmed;
  return headers;
}

export async function fetchJson<T>(path: string, options: FetchJsonOptions = {}): Promise<T> {
  const { token, signal, method = "GET", timeoutMs = DEFAULT_FETCH_TIMEOUT_MS } = options;
  const controller = new AbortController();
  let timedOut = false;
  const onCallerAbort = () => controller.abort();
  if (signal) {
    if (signal.aborted) controller.abort();
    else signal.addEventListener("abort", onCallerAbort, { once: true });
  }
  const timer =
    timeoutMs > 0
      ? globalThis.setTimeout(() => {
          timedOut = true;
          controller.abort();
        }, timeoutMs)
      : undefined;

  try {
    let response: Response;
    try {
      response = await fetch(path, {
        method,
        signal: controller.signal,
        cache: "no-store",
        credentials: "same-origin",
        headers: authHeaders(token, method === "GET" ? { Accept: "application/json" } : {}),
      });
    } catch (error) {
      if (timedOut) {
        throw new ApiError("timeout", 0, "遥测查询超时", `超过 ${timeoutMs} ms 未收到响应`);
      }
      if (isAbortError(error) || signal?.aborted) throw error;
      throw new ApiError("network", 0, "无法连接遥测服务", error instanceof Error ? error.message : String(error));
    }
    if (!response.ok) throw await apiErrorFromResponse(response);
    try {
      return (await response.json()) as T;
    } catch (error) {
      if (timedOut) {
        throw new ApiError("timeout", 0, "遥测查询超时", `超过 ${timeoutMs} ms 未完成响应读取`);
      }
      if (isAbortError(error) || signal?.aborted) throw error;
      throw new ApiError("bad_response", response.status, "响应格式无法解析", "服务端未返回合法 JSON");
    }
  } finally {
    if (timer !== undefined) globalThis.clearTimeout(timer);
    if (signal) signal.removeEventListener("abort", onCallerAbort);
  }
}
