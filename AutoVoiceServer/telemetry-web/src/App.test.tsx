import { act, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import App from "./App";
import {
  makeCompare,
  makeDetail,
  makeNavigation,
  makeOverview,
  makeTrends,
  makeTurnsResponse,
} from "./test/fixtures";

function installAppFetch() {
  const overview = makeOverview();
  const trends = makeTrends();
  const turns = makeTurnsResponse();
  const detail = makeDetail();
  const navigation = makeNavigation();
  const compare = makeCompare();
  const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    void init;
    const raw = String(input);
    const url = new URL(raw, "http://localhost");
    if (url.pathname.endsWith("/api/v2/telemetry/overview")) return Response.json(overview);
    if (url.pathname.endsWith("/api/v2/telemetry/trends")) return Response.json(trends);
    if (url.pathname.endsWith("/api/v2/telemetry/turns")) return Response.json(turns);
    if (url.pathname.includes("/api/v2/telemetry/turns/")) return Response.json(detail);
    if (url.pathname.endsWith("/api/v2/telemetry/domains/navigation")) return Response.json(navigation);
    if (url.pathname.endsWith("/api/v2/telemetry/compare")) return Response.json(compare);
    if (url.pathname.endsWith("/api/v2/telemetry/live")) {
      return new Response(new ReadableStream<Uint8Array>({ start() {} }), {
        status: 200,
        headers: { "Content-Type": "text/event-stream" },
      });
    }
    throw new Error(`unexpected fetch ${raw}`);
  });
  vi.stubGlobal("fetch", fetchMock);
  return fetchMock;
}

function searchParams(): URLSearchParams {
  return new URLSearchParams(window.location.search);
}

beforeEach(() => {
  window.sessionStorage.clear();
  window.history.replaceState(null, "", "/telemetry/");
});

afterEach(() => {
  vi.unstubAllGlobals();
  vi.restoreAllMocks();
});

describe("Telemetry 2.0 shell", () => {
  it("ignores a late turn list after switching windows even if fetch ignores abort", async () => {
    window.history.replaceState(null, "", "/telemetry/?tab=turns");
    const fallback = installAppFetch();
    let finish!: (response: Response) => void;
    const pending = new Promise<Response>((resolve) => { finish = resolve; });
    let oldSignal: AbortSignal | null | undefined;
    vi.stubGlobal("fetch", (input: RequestInfo | URL, init?: RequestInit) => {
      if (!oldSignal && String(input).includes("/turns?")) {
        oldSignal = init?.signal;
        return pending;
      }
      return fallback(input, init);
    });
    render(<App />);
    expect(oldSignal?.aborted).toBe(false);
    fireEvent.click(screen.getByRole("button", { name: "最近 1 小时" }));
    await screen.findByRole("button", { name: "查看轮次 turn-1" });
    expect(oldSignal?.aborted).toBe(true);
    await act(async () => finish(Response.json({ ...makeTurnsResponse(), items: [], total: 0 })));
    expect(screen.getByRole("button", { name: "查看轮次 turn-1" })).toBeInTheDocument();
  });

  it("cancels the live reader on tab change and the next subscription on unmount", async () => {
    const fallback = installAppFetch();
    const cancel = vi.fn();
    const signals: AbortSignal[] = [];
    vi.stubGlobal("fetch", (input: RequestInfo | URL, init?: RequestInit) => {
      if (!String(input).includes("/telemetry/live")) return fallback(input, init);
      signals.push(init!.signal!);
      return Promise.resolve(new Response(new ReadableStream<Uint8Array>({ cancel })));
    });
    const view = render(<App />);
    const live = screen.getByRole("tab", { name: "实时联调" });
    await userEvent.click(live);
    expect(signals[0].aborted).toBe(false);
    await userEvent.click(screen.getByRole("tab", { name: "总览" }));
    expect(signals[0].aborted).toBe(true);
    expect(cancel).toHaveBeenCalledTimes(1);
    await userEvent.click(live);
    expect(signals[1].aborted).toBe(false);
    view.unmount();
    expect(signals[1].aborted).toBe(true);
    expect(cancel).toHaveBeenCalledTimes(2);
  });

  it.each([
    [401, "需要遥测查看权限 (401)"],
    [403, "当前令牌无权访问 (403)"],
    [404, "遥测 2.0 接口未启用 (404)"],
    [503, "遥测查询服务暂不可用 (503)"],
  ])("tolerates HTTP %i with a clear alert and keeps the shell usable", async (status, expected) => {
    vi.stubGlobal(
      "fetch",
      vi.fn(async () => new Response(JSON.stringify({ message: `upstream-${status}` }), { status })),
    );
    const view = render(<App />);
    const alerts = await screen.findAllByRole("alert");
    expect(alerts.some((alert) => alert.textContent?.includes(expected))).toBe(true);
    expect(screen.getByRole("heading", { level: 1 })).toHaveTextContent(
      "车载语音链路可观测性与质量决策台",
    );
    expect(screen.getByRole("tab", { name: "总览" })).toHaveAttribute("aria-selected", "true");
    // The shell and filter bar still exist even when every query fails.
    expect(screen.getByRole("group", { name: "时间范围" })).toBeInTheDocument();
    expect(screen.getByLabelText("渠道")).toBeInTheDocument();
    view.unmount();
    vi.unstubAllGlobals();
  });

  it("stores an optional access token in sessionStorage and sends it only in X-Telemetry-Token", async () => {
    const fetchMock = installAppFetch();
    render(<App />);
    await screen.findByRole("button", { name: /有效交互轮次 120/ });

    await userEvent.click(screen.getByRole("button", { name: /^令牌/ }));
    const panel = screen.getByRole("region", { name: "访问令牌设置" });
    const input = within(panel).getByLabelText("遥测访问令牌");
    await userEvent.type(input, "viewer-secret");
    await userEvent.click(within(panel).getByRole("button", { name: "保存令牌" }));

    expect(window.sessionStorage.getItem("autovoice.telemetry.token")).toBe("viewer-secret");
    await waitFor(() =>
      expect(
        fetchMock.mock.calls.some(
          ([, init]) =>
            (init?.headers as Record<string, string> | undefined)?.["X-Telemetry-Token"] ===
            "viewer-secret",
        ),
      ).toBe(true),
    );
    expect(window.location.href).not.toContain("viewer-secret");
    for (const [url] of fetchMock.mock.calls) expect(String(url)).not.toContain("viewer-secret");
    expect(within(panel).getByText(/当前已保存令牌（已隐藏）/)).toBeInTheDocument();

    const adminMode = within(panel).getByRole("checkbox", { name: /管理员模式/ });
    await userEvent.click(adminMode);
    expect(window.sessionStorage.getItem("autovoice.telemetry.adminMode")).toBe("1");
    await userEvent.click(within(panel).getByRole("button", { name: "清除令牌" }));
    expect(window.sessionStorage.getItem("autovoice.telemetry.token")).toBeNull();
  });

  it("loads a previously saved session token and sends it as a header on the first request", async () => {
    window.sessionStorage.setItem("autovoice.telemetry.token", "saved-session-token");
    const fetchMock = installAppFetch();
    render(<App />);
    await screen.findByRole("button", { name: /有效交互轮次 120/ });
    const firstInit = fetchMock.mock.calls[0]?.[1] as RequestInit | undefined;
    expect((firstInit?.headers as Record<string, string>)["X-Telemetry-Token"]).toBe("saved-session-token");
  });

  it("drills from an overview failure into Turns, then selects a turn and fetches includeRaw=true detail", async () => {
    const fetchMock = installAppFetch();
    render(<App />);
    fireEvent.click(await screen.findByRole("button", { name: /播报失败：2 轮/ }));

    await waitFor(() => expect(searchParams().get("tab")).toBe("turns"));
    expect(searchParams().get("failure")).toBe("playback");
    const rowButton = await screen.findByRole("button", { name: "查看轮次 turn-1" });
    const turnsCall = fetchMock.mock.calls.find(([url]) => {
      const parsed = new URL(String(url), "http://localhost");
      return (
        parsed.pathname.endsWith("/api/v2/telemetry/turns") &&
        parsed.searchParams.get("failure") === "playback"
      );
    });
    expect(turnsCall).toBeDefined();
    expect(
      new URL(String(turnsCall?.[0]), "http://localhost").searchParams.get("from"),
    ).toBeTruthy();
    expect(screen.getByRole("table", { name: "遥测轮次列表" })).toBeInTheDocument();
    expect(
      within(screen.getByRole("table", { name: "遥测轮次列表" })).getByLabelText("播放：failed"),
    ).toBeInTheDocument();

    fireEvent.click(rowButton);
    await waitFor(() => expect(searchParams().get("turn")).toBe("turn-1"));
    expect(searchParams().get("tab")).toBe("turns");
    expect(await screen.findByText("端云并行执行时间线")).toBeInTheDocument();
    expect(
      fetchMock.mock.calls.some(([url]) =>
        String(url).includes("/api/v2/telemetry/turns/turn-1?includeRaw=true"),
      ),
    ).toBe(true);
    expect(screen.getAllByText("0 ms · EoU").length).toBeGreaterThan(0);
    expect(screen.getAllByText("已脱敏（需要管理员令牌与转写采集授权）").length).toBeGreaterThan(0);
    // Admin-only diagnostic audio controls stay hidden without explicit admin mode.
    expect(screen.queryByRole("button", { name: "读取诊断录音" })).not.toBeInTheDocument();
    expect(screen.getByText(/诊断录音仅管理员可见/)).toBeInTheDocument();

    // Switching to raw event table shows every event (including the epoch-only cloud event).
    fireEvent.click(screen.getByRole("button", { name: /原始事件表 \(5\)/ }));
    expect(await screen.findByRole("table", { name: "原始事件表" })).toBeInTheDocument();
    expect(screen.getByText(/1 条缺少 deviceMonoMs/)).toBeInTheDocument();
  });

  it("syncs tabs, filters and q with the URL, copies a share link, and restores history", async () => {
    installAppFetch();
    const writeText = vi.fn().mockResolvedValue(undefined);
    Object.defineProperty(navigator, "clipboard", {
      value: { writeText },
      configurable: true,
    });
    render(<App />);
    await screen.findByRole("button", { name: /有效交互轮次 120/ });

    await userEvent.click(screen.getByRole("tab", { name: "轮次检索" }));
    await waitFor(() => expect(searchParams().get("tab")).toBe("turns"));
    const searchInput = await screen.findByRole("searchbox", { name: "搜索 q" });
    await userEvent.type(searchInput, "导航");
    await userEvent.click(screen.getByRole("button", { name: "应用筛选" }));
    await waitFor(() => expect(searchParams().get("q")).toBe("导航"));
    expect(searchParams().get("tab")).toBe("turns");
    expect(screen.getByRole("button", { name: /仅明确异常/ })).toBeInTheDocument();

    await userEvent.selectOptions(screen.getByLabelText("渠道"), "open");
    await waitFor(() => expect(searchParams().get("flavor")).toBe("open"));
    await userEvent.click(screen.getByRole("button", { name: "复制分享链接" }));
    await waitFor(() => expect(writeText).toHaveBeenCalledTimes(1));
    const copied = writeText.mock.calls[0][0] as string;
    expect(copied).toContain("tab=turns");
    expect(copied).toContain("flavor=open");
    expect(copied).toContain("q=");
    expect(copied).not.toContain("token");
    expect(await screen.findByText("分享链接已复制（包含当前筛选与视图）")).toBeInTheDocument();

    act(() => {
      window.history.back();
    });
    await waitFor(() => expect(searchParams().get("flavor")).toBeNull());
    expect(searchParams().get("q")).toBe("导航");
    expect(searchParams().get("tab")).toBe("turns");
  });

  it("shows the domain filter only where relevant and hides admin diagnostics by default", async () => {
    installAppFetch();
    render(<App />);
    await screen.findByRole("button", { name: /有效交互轮次 120/ });
    expect(screen.getByLabelText("业务域")).toBeInTheDocument();
    await userEvent.click(screen.getByRole("tab", { name: "业务域 & 版本" }));
    await waitFor(() => expect(searchParams().get("tab")).toBe("domains"));
    expect(screen.queryByLabelText("业务域")).not.toBeInTheDocument();
    expect(await screen.findByRole("table", { name: "导航操作结果矩阵" })).toBeInTheDocument();
    await userEvent.click(screen.getByRole("tab", { name: "实时联调" }));
    await waitFor(() => expect(searchParams().get("tab")).toBe("live"));
    expect(screen.queryByLabelText("业务域")).not.toBeInTheDocument();
    expect(screen.getByRole("heading", { name: /SSE 实时联调流/ })).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: /开启 5 分钟诊断录音/ })).not.toBeInTheDocument();
  });

  it("switches 24h -> 1h -> 24h -> 7d -> 24h cleanly on both Overview and Turns without dropping URL updates", async () => {
    const fetchMock = installAppFetch();
    render(<App />);
    await screen.findByRole("button", { name: /有效交互轮次 120/ });

    // Overview: 24h -> 1h -> 24h -> 7d -> 24h
    for (const [label, expectedRange] of [
      ["最近 1 小时", "1h"],
      ["最近 24 小时", null],
      ["最近 7 天", "7d"],
      ["最近 24 小时", null],
    ] as const) {
      const before = fetchMock.mock.calls.length;
      fireEvent.click(screen.getByRole("button", { name: label }));
      await waitFor(() => {
        expect(searchParams().get("range")).toBe(expectedRange);
        expect(screen.getByRole("button", { name: label })).toHaveAttribute("aria-pressed", "true");
        expect(fetchMock.mock.calls.length).toBeGreaterThan(before);
      });
    }

    // Turns: 24h -> 1h -> 24h -> 7d -> 24h
    fireEvent.click(screen.getByRole("tab", { name: "轮次检索" }));
    await screen.findByRole("table", { name: "遥测轮次列表" });
    for (const [label, expectedRange] of [
      ["最近 1 小时", "1h"],
      ["最近 24 小时", null],
      ["最近 7 天", "7d"],
      ["最近 24 小时", null],
    ] as const) {
      const before = fetchMock.mock.calls.length;
      fireEvent.click(screen.getByRole("button", { name: label }));
      await waitFor(() => {
        expect(searchParams().get("range")).toBe(expectedRange);
        expect(screen.getByRole("button", { name: label })).toHaveAttribute("aria-pressed", "true");
        expect(fetchMock.mock.calls.length).toBeGreaterThan(before);
      });
    }
  });
});
