import { describe, expect, it, vi } from "vitest";
import { SseParser, fetchSse, liveStreamUrl } from "./fetchSse";

const encoder = new TextEncoder();

function streamResponse(chunks: string[]): Response {
  const stream = new ReadableStream<Uint8Array>({
    start(controller) {
      for (const chunk of chunks) controller.enqueue(encoder.encode(chunk));
      controller.close();
    },
  });
  return new Response(stream, { status: 200, headers: { "Content-Type": "text/event-stream" } });
}

describe("SseParser", () => {
  it("parses event/data frames across arbitrary chunk boundaries and CRLF", () => {
    const parser = new SseParser();
    expect(parser.push('event: turn\ndata: {"a":1}\n\n')).toEqual([
      { event: "turn", data: '{"a":1}' },
    ]);
    expect(parser.push(": keepalive comment\n\n")).toEqual([]);
    expect(parser.push("event: turn\r\nda")).toEqual([]);
    expect(parser.push("ta: first\r\ndata: second\r\n")).toEqual([]);
    expect(parser.push("\r\nevent: heartbeat\ndata: {}\n\n")).toEqual([
      { event: "turn", data: "first\nsecond" },
      { event: "heartbeat", data: "{}" },
    ]);
  });

  it("supports default event type, single-space stripping, id/retry, unknown fields and ignores data-less events", () => {
    const parser = new SseParser();
    expect(parser.push("data:  two spaces\nid: 42\nretry: 1500\nunknown: x\n\n")).toEqual([
      { event: "message", data: " two spaces", id: "42", retry: 1500 },
    ]);
    expect(parser.push("event: empty\n\n")).toEqual([]);
    expect(parser.push("retry: not-a-number\ndata: ok\n\n")).toEqual([
      { event: "message", data: "ok" },
    ]);
  });

  it("flushes a trailing frame at EOF", () => {
    const parser = new SseParser();
    expect(parser.push("event: tail\ndata: last")).toEqual([]);
    expect(parser.flush()).toEqual([{ event: "tail", data: "last" }]);
    expect(parser.flush()).toEqual([]);
  });
});

describe("fetchSse", () => {
  it("streams events via fetch/ReadableStream, accepts X-Telemetry-Token header and never puts it in the URL", async () => {
    const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      void input;
      void init;
      return streamResponse([
        'event: turn\ndata: {"turnId":"t1"}\n\n',
        'event: heartbeat\ndata: {"asOfMs":1}\n\n',
      ]);
    });
    const frames: Array<{ event: string; data: string }> = [];
    let opened = 0;
    await fetchSse("/api/v2/telemetry/live?device=d1", {
      token: "secret-token",
      signal: new AbortController().signal,
      fetchImpl: fetchMock as unknown as typeof fetch,
      onEvent: (frame) => frames.push(frame),
      onOpen: () => {
        opened += 1;
      },
    });
    expect(frames).toEqual([
      { event: "turn", data: '{"turnId":"t1"}' },
      { event: "heartbeat", data: '{"asOfMs":1}' },
    ]);
    expect(opened).toBe(1);
    const [url, init] = fetchMock.mock.calls[0] as unknown as [string, RequestInit];
    expect(url).toBe("/api/v2/telemetry/live?device=d1");
    expect(url).not.toContain("secret-token");
    const headers = init.headers as Record<string, string>;
    expect(headers.Accept).toBe("text/event-stream");
    expect(headers["X-Telemetry-Token"]).toBe("secret-token");
  });

  it("stops dispatching the current chunk when the first event cancels", async () => {
    const controller = new AbortController();
    const onEvent = vi.fn(() => controller.abort());
    await fetchSse("/api/v2/telemetry/live", {
      signal: controller.signal,
      fetchImpl: async () => streamResponse(["data: first\n\ndata: second\n\n"]),
      onEvent,
    });
    expect(onEvent).toHaveBeenCalledTimes(1);
    expect(onEvent).toHaveBeenCalledWith({ event: "message", data: "first" });
  });

  it("omits X-Telemetry-Token when the token is empty", async () => {
    const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      void input;
      void init;
      return streamResponse([]);
    });
    await fetchSse("/api/v2/telemetry/live", {
      token: "   ",
      fetchImpl: fetchMock as unknown as typeof fetch,
      onEvent: () => undefined,
    });
    const init = fetchMock.mock.calls[0]?.[1] as RequestInit;
    expect((init.headers as Record<string, string>)["X-Telemetry-Token"]).toBeUndefined();
  });

  it("throws ApiError for non-OK responses (401/503) without starting the stream", async () => {
    const onEvent = vi.fn();
    const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      void input;
      void init;
      return new Response("denied", { status: 401 });
    });
    await expect(
      fetchSse("/api/v2/telemetry/live", {
        token: "viewer-token",
        fetchImpl: fetchMock as unknown as typeof fetch,
        onEvent,
      }),
    ).rejects.toMatchObject({ name: "ApiError", status: 401 });
    expect(onEvent).not.toHaveBeenCalled();

    const busy = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      void input;
      void init;
      return new Response("busy", { status: 503 });
    });
    await expect(
      fetchSse("/api/v2/telemetry/live", {
        fetchImpl: busy as unknown as typeof fetch,
        onEvent,
      }),
    ).rejects.toMatchObject({ name: "ApiError", status: 503 });
  });

  it.each(["pending", "opened"])("cancels the body when aborted while %s", async (phase) => {
    const controller = new AbortController();
    const cancel = vi.fn();
    const onOpen = vi.fn(() => controller.abort());
    const request = fetchSse("/api/v2/telemetry/live", {
      signal: controller.signal,
      fetchImpl: async () => new Response(new ReadableStream<Uint8Array>({ cancel })),
      onOpen,
      onEvent: vi.fn(),
    });
    if (phase === "pending") controller.abort();
    await vi.waitFor(() => expect(cancel).toHaveBeenCalledTimes(1));
    await request;
    expect(onOpen).toHaveBeenCalledTimes(phase === "opened" ? 1 : 0);
  });

  it("builds the live URL without any credential and includes optional filters", () => {
    expect(liveStreamUrl("", "")).toBe("/api/v2/telemetry/live");
    const url = liveStreamUrl("car 1", "iflytek");
    expect(url).toContain("device=car+1");
    expect(url).toContain("flavor=iflytek");
    expect(url).not.toMatch(/token/i);
  });
});
