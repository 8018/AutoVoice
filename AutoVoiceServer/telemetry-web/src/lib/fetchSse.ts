import { ApiError, apiErrorFromResponse, authHeaders, isAbortError } from "./fetchJson";

export interface SseFrame {
  event: string;
  data: string;
  id?: string;
  retry?: number;
}

const SSE_FIELD_SPLIT = /^([^:]*)(?::(.*))?$/;

/**
 * Incremental text/event-stream parser.
 * Handles arbitrary chunk boundaries, CRLF/LF, comments, multi-line data and optional id/retry.
 */
export class SseParser {
  private buffer = "";
  private eventName: string | undefined;
  private dataLines: string[] = [];
  private frameId: string | undefined;
  private retryMs: number | undefined;

  push(chunk: string): SseFrame[] {
    this.buffer += chunk;
    const frames: SseFrame[] = [];
    let newline = this.buffer.indexOf("\n");
    while (newline !== -1) {
      let line = this.buffer.slice(0, newline);
      this.buffer = this.buffer.slice(newline + 1);
      if (line.endsWith("\r")) line = line.slice(0, -1);
      const frame = this.consumeLine(line);
      if (frame) frames.push(frame);
      newline = this.buffer.indexOf("\n");
    }
    return frames;
  }

  /** Lenient EOF handling: consume an unterminated trailing line and dispatch pending data. */
  flush(): SseFrame[] {
    const frames: SseFrame[] = [];
    if (this.buffer) {
      let line = this.buffer;
      this.buffer = "";
      if (line.endsWith("\r")) line = line.slice(0, -1);
      const frame = this.consumeLine(line);
      if (frame) frames.push(frame);
    }
    const last = this.dispatch();
    if (last) frames.push(last);
    return frames;
  }

  private consumeLine(line: string): SseFrame | null {
    if (line === "") return this.dispatch();
    if (line.startsWith(":")) return null;
    const match = SSE_FIELD_SPLIT.exec(line);
    if (!match) return null;
    const field = match[1];
    let value = match[2] ?? "";
    if (value.startsWith(" ")) value = value.slice(1);
    if (field === "event") this.eventName = value;
    else if (field === "data") this.dataLines.push(value);
    else if (field === "id") this.frameId = value;
    else if (field === "retry" && /^\d+$/.test(value)) this.retryMs = Number(value);
    // Unknown fields are ignored as required by the SSE spec.
    return null;
  }

  private dispatch(): SseFrame | null {
    if (this.dataLines.length === 0) {
      this.eventName = undefined;
      return null;
    }
    const frame: SseFrame = {
      event: this.eventName || "message",
      data: this.dataLines.join("\n"),
    };
    if (this.frameId !== undefined) {
      frame.id = this.frameId;
      this.frameId = undefined;
    }
    if (this.retryMs !== undefined) {
      frame.retry = this.retryMs;
      this.retryMs = undefined;
    }
    this.eventName = undefined;
    this.dataLines = [];
    return frame;
  }
}

export interface FetchSseOptions {
  token?: string;
  signal?: AbortSignal;
  onEvent: (frame: SseFrame) => void;
  onOpen?: () => void;
  fetchImpl?: typeof fetch;
}

/**
 * Reads an SSE endpoint with fetch + ReadableStream so X-Telemetry-Token can be sent as a
 * request header (EventSource would require putting it in the URL, which we never do).
 * Resolves when the stream ends; rejects on HTTP/network errors or abort.
 */
export async function fetchSse(url: string, options: FetchSseOptions): Promise<void> {
  const { token, signal, onEvent, onOpen, fetchImpl = fetch } = options;
  let response: Response;
  try {
    response = await fetchImpl(url, {
      method: "GET",
      signal,
      cache: "no-store",
      credentials: "same-origin",
      headers: authHeaders(token, { Accept: "text/event-stream" }),
    });
  } catch (error) {
    if (isAbortError(error) || signal?.aborted) throw error;
    throw new ApiError(
      "network",
      0,
      "无法连接实时流",
      error instanceof Error ? error.message : String(error),
    );
  }
  if (!response.ok) throw await apiErrorFromResponse(response);
  if (!response.body) {
    throw new ApiError("bad_response", response.status, "浏览器不支持流式响应", "response.body is empty");
  }

  const reader = response.body.getReader();
  const cancel = () => {
    // Some transports leave reader.read() pending after the fetch signal is aborted.
    void reader.cancel().catch(() => undefined);
  };
  signal?.addEventListener("abort", cancel, { once: true });
  const decoder = new TextDecoder();
  const parser = new SseParser();
  const dispatch = (frames: SseFrame[]) => {
    for (const frame of frames) {
      if (signal?.aborted) return;
      onEvent(frame);
    }
  };
  try {
    if (signal?.aborted) {
      cancel();
      return;
    }
    onOpen?.();
    for (;;) {
      const { value, done } = await reader.read();
      if (signal?.aborted) return;
      if (done) break;
      if (value) {
        dispatch(parser.push(decoder.decode(value, { stream: true })));
      }
    }
    const tail = decoder.decode();
    if (tail) {
      dispatch(parser.push(tail));
    }
    dispatch(parser.flush());
  } finally {
    signal?.removeEventListener("abort", cancel);
    try {
      reader.releaseLock();
    } catch {
      // The stream may already be closed/cancelled.
    }
  }
}

/** Builds the Live Tail SSE URL without any credential material in the query string. */
export function liveStreamUrl(device: string, flavor: string): string {
  const params = new URLSearchParams();
  if (device) params.set("device", device);
  if (flavor) params.set("flavor", flavor);
  const query = params.toString();
  return `/api/v2/telemetry/live${query ? `?${query}` : ""}`;
}
