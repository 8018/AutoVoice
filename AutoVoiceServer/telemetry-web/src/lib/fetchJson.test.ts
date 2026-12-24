import { afterEach, describe, expect, it, vi } from "vitest";
import { ApiError, authHeaders, errorCopy, fetchJson, toApiError } from "./fetchJson";

afterEach(() => {
  vi.unstubAllGlobals();
});

describe("fetchJson", () => {
  it("adds X-Telemetry-Token only when non-empty and keeps credentials out of URLs", async () => {
    const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      void input;
      void init;
      return Response.json({ ok: true });
    });
    vi.stubGlobal("fetch", fetchMock);
    await expect(fetchJson<{ ok: boolean }>("/api/v2/telemetry/overview?x=1", { token: " viewer-token " })).resolves.toEqual({
      ok: true,
    });
    const [url, init] = fetchMock.mock.calls[0] as unknown as [string, RequestInit];
    expect(url).toBe("/api/v2/telemetry/overview?x=1");
    expect(url).not.toContain("viewer-token");
    expect((init.headers as Record<string, string>)["X-Telemetry-Token"]).toBe("viewer-token");
    expect((init.headers as Record<string, string>).Accept).toBe("application/json");

    await fetchJson("/api/v2/telemetry/overview");
    expect((fetchMock.mock.calls[1] as unknown as [string, RequestInit])[1].headers).not.toHaveProperty(
      "X-Telemetry-Token",
    );
    expect(authHeaders(" ")).toEqual({});
    expect(authHeaders("", { Accept: "text/event-stream" })).toEqual({ Accept: "text/event-stream" });
  });

  it("maps 401/403/404/503 into actionable copy", async () => {
    for (const status of [401, 403, 404, 503]) {
      const fetchMock = vi.fn(async () =>
        new Response(JSON.stringify({ message: `detail-${status}` }), { status }),
      );
      vi.stubGlobal("fetch", fetchMock);
      try {
        await fetchJson("/api/v2/telemetry/overview");
        throw new Error("expected rejection");
      } catch (error) {
        expect(error).toBeInstanceOf(ApiError);
        expect((error as ApiError).status).toBe(status);
        expect((error as ApiError).detail).toBe(`detail-${status}`);
        const copy = errorCopy(error);
        expect(copy.title).toContain(String(status));
        if (status === 404) expect(copy.title).toContain("未启用");
        if (status === 503) expect(copy.title).toContain("暂不可用");
        if (status === 403) expect(copy.title).toContain("无权");
      }
    }
  });

  it("wraps network failures and invalid JSON with typed errors", async () => {
    vi.stubGlobal("fetch", vi.fn(async () => Promise.reject(new TypeError("connection refused"))));
    await expect(fetchJson("/api/v2/telemetry/overview")).rejects.toMatchObject({
      kind: "network",
      status: 0,
    });
    vi.stubGlobal("fetch", vi.fn(async () => new Response("not-json", { status: 200 })));
    await expect(fetchJson("/api/v2/telemetry/overview")).rejects.toMatchObject({
      kind: "bad_response",
      status: 200,
    });
    expect(errorCopy(new TypeError("socket closed")).title).toBe("无法连接遥测服务");
    expect(toApiError("weird").kind).toBe("network");
  });

  it("passes POST/DELETE methods through for diagnostic window controls", async () => {
    const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      void input;
      void init;
      return Response.json({ ok: true });
    });
    vi.stubGlobal("fetch", fetchMock);
    await fetchJson("/api/telemetry/audio/diagnostic?deviceId=d1&durationMs=300000", {
      method: "POST",
      token: "admin-token",
    });
    await fetchJson("/api/telemetry/audio/diagnostic?deviceId=d1", {
      method: "DELETE",
      token: "admin-token",
    });
    expect(fetchMock.mock.calls[0][1]).toMatchObject({ method: "POST" });
    expect(fetchMock.mock.calls[1][1]).toMatchObject({ method: "DELETE" });
  });

  it("aborts stalled requests after timeoutMs and maps to a retryable timeout error", async () => {
    vi.stubGlobal(
      "fetch",
      vi.fn(
        (_input: RequestInfo | URL, init?: RequestInit) =>
          new Promise<Response>((_resolve, reject) => {
            init?.signal?.addEventListener("abort", () => {
              reject(new DOMException("Aborted", "AbortError"));
            });
          }),
      ),
    );
    await expect(
      fetchJson("/api/v2/telemetry/overview", { timeoutMs: 25 }),
    ).rejects.toMatchObject({
      kind: "timeout",
      status: 0,
    });
    expect(errorCopy(new ApiError("timeout", 0, "遥测查询超时")).title).toBe("遥测查询超时");
  });
});
