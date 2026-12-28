import { act, render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, describe, expect, it, vi } from "vitest";
import { parseUrlFilters } from "../lib/filters";
import type { TurnSummary } from "../lib/api";
import { BASE_NOW, makeTurn } from "../test/fixtures";
import LiveTailConsole from "./LiveTailConsole";

const encoder = new TextEncoder();

interface LiveStream {
  response: Response;
  push: (text: string) => void;
  close: () => void;
}

function makeLiveStream(initial: string[] = []): LiveStream {
  let controller!: ReadableStreamDefaultController<Uint8Array>;
  const stream = new ReadableStream<Uint8Array>({
    start(c) {
      controller = c;
      for (const chunk of initial) c.enqueue(encoder.encode(chunk));
    },
  });
  return {
    response: new Response(stream, {
      status: 200,
      headers: { "Content-Type": "text/event-stream" },
    }),
    push: (text: string) => controller.enqueue(encoder.encode(text)),
    close: () => controller.close(),
  };
}

function turnFrame(turn: TurnSummary): string {
  return `event: turn\ndata: ${JSON.stringify(turn)}\n\n`;
}

const HEARTBEAT = 'event: heartbeat\ndata: {"asOfMs":1800000000000}\n\n';

afterEach(() => {
  vi.unstubAllGlobals();
  vi.restoreAllMocks();
});

function renderConsole(options: {
  adminMode?: boolean;
  token?: string;
  device?: string;
  update?: ReturnType<typeof vi.fn>;
} = {}) {
  const update = options.update ?? vi.fn();
  const device = options.device ?? "car-mi14-01";
  const view = render(
    <LiveTailConsole
      filters={parseUrlFilters(`?device=${encodeURIComponent(device)}`)}
      token={options.token ?? ""}
      update={update}
      adminMode={options.adminMode ?? false}
      maxItems={200}
    />,
  );
  return { update, ...view };
}

describe("LiveTailConsole", () => {
  it("renders SSE turns newest-first, sends the header token and opens a card into the waterfall", async () => {
    const first = makeTurn("t1", { startEpochMs: BASE_NOW - 100_000, asrCloud: "打开车窗" });
    const second = makeTurn("t2", {
      startEpochMs: BASE_NOW - 50_000,
      asrCloud: "导航去深圳北站",
      domain: "navigation",
      operationId: "navigation.plan",
    });
    const live = makeLiveStream([turnFrame(first), HEARTBEAT, turnFrame(second)]);
    const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      if (url.includes("/api/v2/telemetry/live")) return live.response;
      throw new Error(`unexpected fetch ${url} ${init?.method ?? "GET"}`);
    });
    vi.stubGlobal("fetch", fetchMock);
    const { update } = renderConsole({ token: "viewer-token" });

    const cards = await screen.findAllByTestId("live-card");
    expect(cards).toHaveLength(2);
    expect(cards[0]).toHaveAttribute("data-turn-id", "t2");
    expect(cards[1]).toHaveAttribute("data-turn-id", "t1");
    expect(screen.getByText("导航去深圳北站")).toBeInTheDocument();
    expect(await screen.findByText("已连接 · 实时推送中")).toBeInTheDocument();
    expect(screen.getByText(/最近心跳/)).toBeInTheDocument();

    const [url, init] = fetchMock.mock.calls[0] as [string, RequestInit];
    expect(url).toContain("/api/v2/telemetry/live?device=car-mi14-01");
    expect(url).not.toContain("viewer-token");
    const headers = init.headers as Record<string, string>;
    expect(headers["X-Telemetry-Token"]).toBe("viewer-token");
    expect(headers.Accept).toBe("text/event-stream");

    await userEvent.click(cards[0]);
    expect(update).toHaveBeenCalledWith({ tab: "turns", turn: "t2", cursor: "" });
  });

  it("pauses into a buffer, resumes newest-first and clears the view", async () => {
    const first = makeTurn("t1", { asrCloud: "第一条" });
    const second = makeTurn("t2", { startEpochMs: BASE_NOW - 30_000, asrCloud: "暂停时到达" });
    const live = makeLiveStream([turnFrame(first)]);
    vi.stubGlobal(
      "fetch",
      vi.fn(async (input: RequestInfo | URL) => {
        if (String(input).includes("/api/v2/telemetry/live")) return live.response;
        throw new Error("unexpected fetch");
      }),
    );
    renderConsole();
    expect(await screen.findByText("第一条")).toBeInTheDocument();
    expect(await screen.findByText("已连接 · 实时推送中")).toBeInTheDocument();

    await userEvent.click(screen.getByRole("button", { name: "⏸ 暂停" }));
    expect(screen.getByRole("button", { name: /恢复推送/ })).toBeInTheDocument();
    act(() => {
      live.push(turnFrame(second));
    });
    await waitFor(() =>
      expect(screen.getByRole("button", { name: /恢复推送（缓冲 1 条）/ })).toBeInTheDocument(),
    );
    expect(screen.getAllByTestId("live-card")).toHaveLength(1);
    expect(screen.queryByText("暂停时到达")).not.toBeInTheDocument();

    await userEvent.click(screen.getByRole("button", { name: /恢复推送/ }));
    await waitFor(() => expect(screen.getAllByTestId("live-card")).toHaveLength(2));
    expect(screen.getAllByTestId("live-card")[0]).toHaveAttribute("data-turn-id", "t2");
    expect(screen.getByText("暂停时到达")).toBeInTheDocument();

    await userEvent.click(screen.getByRole("button", { name: "清空" }));
    await waitFor(() => expect(screen.queryAllByTestId("live-card")).toHaveLength(0));
    expect(screen.getByText("已连接，等待新轮次…")).toBeInTheDocument();
  });

  it("shows admin diagnostic controls only in admin mode, posts and deletes the 5-minute window with countdown", async () => {
    const live = makeLiveStream([]);
    const diagCalls: Array<{ url: string; method: string; headers: Record<string, string> }> = [];
    const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      const method = init?.method ?? "GET";
      if (url.includes("/api/v2/telemetry/live")) return live.response;
      if (url.includes("/api/telemetry/audio/diagnostic")) {
        diagCalls.push({ url, method, headers: (init?.headers ?? {}) as Record<string, string> });
        if (method === "POST") {
          return Response.json({ deviceId: "car-mi14-01", durationMs: 300_000, activeDevices: [] });
        }
        return Response.json({ deviceId: "car-mi14-01", activeDevices: [] });
      }
      throw new Error(`unexpected fetch ${url}`);
    });
    vi.stubGlobal("fetch", fetchMock);
    const nonAdmin = renderConsole({ adminMode: false });
    expect(await screen.findByText("已连接 · 实时推送中")).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: /诊断录音/ })).not.toBeInTheDocument();
    expect(screen.queryByRole("region", { name: "临时诊断录音窗口" })).not.toBeInTheDocument();
    nonAdmin.unmount();

    // Remount in admin mode with a fresh live stream.
    const adminLive = makeLiveStream([]);
    fetchMock.mockImplementation(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      const method = init?.method ?? "GET";
      if (url.includes("/api/v2/telemetry/live")) return adminLive.response;
      if (url.includes("/api/telemetry/audio/diagnostic")) {
        diagCalls.push({ url, method, headers: (init?.headers ?? {}) as Record<string, string> });
        if (method === "POST") {
          return Response.json({ deviceId: "car-mi14-01", durationMs: 300_000, activeDevices: [] });
        }
        return Response.json({ deviceId: "car-mi14-01", activeDevices: [] });
      }
      throw new Error(`unexpected fetch ${url}`);
    });
    renderConsole({ adminMode: true, token: "admin-token" });
    const startButton = await screen.findByRole("button", { name: "开启 5 分钟诊断录音" });
    expect(startButton).toBeEnabled();
    await userEvent.click(startButton);
    expect(await screen.findByTestId("diag-countdown")).toHaveTextContent("05:00");
    expect(diagCalls[0]).toMatchObject({ method: "POST" });
    expect(diagCalls[0].url).toContain("deviceId=car-mi14-01");
    expect(diagCalls[0].url).toContain("durationMs=300000");
    expect(diagCalls[0].headers["X-Telemetry-Token"]).toBe("admin-token");

    await userEvent.click(screen.getByRole("button", { name: "立即关闭" }));
    await waitFor(() => expect(screen.queryByTestId("diag-countdown")).not.toBeInTheDocument());
    expect(diagCalls[1]).toMatchObject({ method: "DELETE" });
    expect(diagCalls[1].url).toContain("deviceId=car-mi14-01");
    expect(diagCalls[1].headers["X-Telemetry-Token"]).toBe("admin-token");
    expect(screen.getByText(/已立即关闭/)).toBeInTheDocument();
  });

  it("stops auto-retry on 401 and shows an actionable alert, plus 403 for admin diagnostics", async () => {
    const forbidden = new Response(JSON.stringify({ message: "login required" }), { status: 401 });
    const fetchMock = vi.fn(async (input: RequestInfo | URL) => {
      if (String(input).includes("/api/v2/telemetry/live")) return forbidden.clone();
      throw new Error("unexpected fetch");
    });
    vi.stubGlobal("fetch", fetchMock);
    renderConsole();
    const alert = await screen.findByRole("alert");
    expect(alert).toHaveTextContent("需要遥测查看权限 (401)");
    await new Promise((resolve) => setTimeout(resolve, 60));
    expect(fetchMock).toHaveBeenCalledTimes(1);
    expect(screen.getByText("连接失败 · 已停止自动重连")).toBeInTheDocument();
    expect(screen.queryByTestId("live-card")).not.toBeInTheDocument();
    vi.unstubAllGlobals();
  });

  it.each([
    ["turn", turnFrame(makeTurn("recovered"))],
    ["heartbeat", HEARTBEAT],
  ])("backs off on repeated HTTP 200 EOF and resets only on valid %s", async (_, validFrame) => {
    vi.useFakeTimers();
    try {
      const frames = ["", "", "", "event: heartbeat\ndata: {}\n\n", "event: turn\ndata: {}\n\n", "", validFrame];
      const fetchMock = vi.fn(async () => {
        const stream = makeLiveStream([frames.shift() ?? ""]);
        stream.close();
        return stream.response;
      });
      vi.stubGlobal("fetch", fetchMock);
      renderConsole();
      const tick = async (ms: number) => {
        await act(async () => { await vi.advanceTimersByTimeAsync(ms); });
      };
      await tick(0);
      let calls = 1;
      for (const seconds of [1, 2, 4, 8, 15, 15, 1]) {
        await tick(seconds * 1000 - 1);
        expect(fetchMock).toHaveBeenCalledTimes(calls);
        await tick(1);
        expect(fetchMock).toHaveBeenCalledTimes(++calls);
      }
    } finally {
      vi.useRealTimers();
    }
  });

  it("auto-reconnects after 503 and recovers the stream", async () => {
    let liveCalls = 0;
    const fetchMock = vi.fn(async (input: RequestInfo | URL) => {
      if (String(input).includes("/api/v2/telemetry/live")) {
        liveCalls += 1;
        if (liveCalls === 1) return new Response("busy", { status: 503 });
        return makeLiveStream([turnFrame(makeTurn("recovered", { asrCloud: "重连成功" }))]).response;
      }
      throw new Error("unexpected fetch");
    });
    vi.stubGlobal("fetch", fetchMock);
    renderConsole();
    expect(await screen.findByText(/实时流暂时不可用/)).toHaveTextContent(
      "遥测查询服务暂不可用 (503)",
    );
    const card = await screen.findByTestId("live-card", undefined, { timeout: 3_000 });
    expect(card).toHaveAttribute("data-turn-id", "recovered");
    expect(await screen.findByText("已连接 · 实时推送中")).toBeInTheDocument();
    expect(liveCalls).toBe(2);
  });

  it("shows a 403 alert when a viewer tries to open the admin diagnostic window", async () => {
    const live = makeLiveStream([]);
    const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      if (url.includes("/api/v2/telemetry/live")) return live.response;
      if (url.includes("/api/telemetry/audio/diagnostic")) {
        expect(init?.method).toBe("POST");
        return new Response(JSON.stringify({ message: "admin required" }), { status: 403 });
      }
      throw new Error("unexpected fetch");
    });
    vi.stubGlobal("fetch", fetchMock);
    renderConsole({ adminMode: true, token: "viewer-token" });
    const startButton = await screen.findByRole("button", { name: "开启 5 分钟诊断录音" });
    await userEvent.click(startButton);
    expect(await screen.findByRole("alert")).toHaveTextContent("当前令牌无权访问 (403)");
    expect(screen.queryByTestId("diag-countdown")).not.toBeInTheDocument();
    // Still connected; the failed admin call must not break the live stream.
    expect(await screen.findByText("已连接 · 实时推送中")).toBeInTheDocument();
  });
});
