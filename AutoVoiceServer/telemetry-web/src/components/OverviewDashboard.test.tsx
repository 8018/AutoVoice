import { useState } from "react";
import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, describe, expect, it, vi } from "vitest";
import { parseUrlFilters } from "../lib/filters";
import type { OverviewResponse } from "../lib/api";
import { WINDOW, makeOverview, makeTrends } from "../test/fixtures";
import OverviewDashboard from "./OverviewDashboard";

afterEach(() => {
  vi.unstubAllGlobals();
  vi.restoreAllMocks();
});

function installFetch(
  overview: OverviewResponse,
  dynamic?: () => OverviewResponse,
  trends = makeTrends(),
) {
  let overviewCalls = 0;
  const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    void init;
    const url = String(input);
    if (url.includes("/api/v2/telemetry/overview")) {
      overviewCalls += 1;
      return Response.json(overviewCalls === 1 || !dynamic ? overview : dynamic());
    }
    if (url.includes("/api/v2/telemetry/trends")) return Response.json(trends);
    throw new Error(`unexpected fetch ${url}`);
  });
  vi.stubGlobal("fetch", fetchMock);
  return { fetchMock, trends };
}

function renderOverview(update = vi.fn(), pollMs = 0) {
  return render(
    <OverviewDashboard
      filters={parseUrlFilters("")}
      window={WINDOW}
      token=""
      update={update}
      pollMs={pollMs}
    />,
  );
}

describe("OverviewDashboard", () => {
  it("renders four KPI cards with numerators, denominators, sample n, comparisons and small-sample warning", async () => {
    const overview = makeOverview();
    overview.latency.ttfr = { ...overview.latency.ttfr, count: 8 };
    const { fetchMock } = installFetch(overview);
    const update = vi.fn();
    const { container } = renderOverview(update);

    const totalCard = await screen.findByRole("button", { name: /有效交互轮次 120，点击查看轮次/ });
    expect(within(totalCard).getByText("120")).toBeInTheDocument();
    expect(within(totalCard).getByText(/语音 102 · 文本 18/)).toBeInTheDocument();
    expect(within(totalCard).getByText(/较上周期 \+12（上期 108 轮）/)).toBeInTheDocument();

    const rateCard = screen.getByRole("button", { name: /明确异常率 5.0%/ });
    expect(within(rateCard).getByText("5.0%")).toBeInTheDocument();
    expect(within(rateCard).getByText(/6 \/ 120 轮/)).toBeInTheDocument();
    expect(within(rateCard).getByText(/较上周期 -1.5 pp/)).toBeInTheDocument();

    const ttfrCard = screen.getByRole("button", { name: /首反馈延迟 TTFR P95 640 ms，n=8/ });
    expect(within(ttfrCard).getByText("640 ms")).toBeInTheDocument();
    expect(within(ttfrCard).getByText(/P50 280 ms · n = 8 条有效样本/)).toBeInTheDocument();
    expect(within(ttfrCard).getByText("小样本 n<20")).toBeInTheDocument();
    expect(within(ttfrCard).getByText(/较上周期 -60 ms/)).toBeInTheDocument();

    const ttfaCard = screen.getByRole("button", { name: /首音延迟 TTFA P95 980 ms，n=80/ });
    expect(within(ttfaCard).getByText("980 ms")).toBeInTheDocument();
    expect(within(ttfaCard).getByText(/P50 450 ms · n = 80 条有效样本/)).toBeInTheDocument();
    expect(within(ttfaCard).getByText(/较上周期 -40 ms/)).toBeInTheDocument();

    // Six latency breakdown bars, attribution, routes/cache/barge-in and data-quality strip.
    for (const label of [
      "本地识别与规则",
      "云端上行与 ASR",
      "LLM / 工具规划",
      "仲裁收敛等待",
      "TTS 合成",
      "TTS 播放启动",
    ]) {
      expect(screen.getByText(label)).toBeInTheDocument();
    }
    expect(screen.getByText("异常主因分布")).toBeInTheDocument();
    expect(screen.getByText("端云仲裁采纳分布")).toBeInTheDocument();
    expect(screen.getByText("云端语义路由 · TTS 缓存 · 打断")).toBeInTheDocument();
    expect(screen.getByText("全业务域健康矩阵")).toBeInTheDocument();
    expect(screen.getByText("数据可信度 (Data Quality)")).toBeInTheDocument();
    expect(screen.getByText("采集完整率", { exact: false })).toBeInTheDocument();
    const trendFetch = fetchMock.mock.calls.some(([url]) => String(url).includes("/trends?"));
    expect(trendFetch).toBe(true);
    expect(fetchMock.mock.calls.some(([url]) => String(url).includes("comparePrev=true"))).toBe(true);
    expect(container.querySelectorAll('[data-testid="trend-bucket"]').length).toBeGreaterThan(0);
  });

  it("drills failures, routes, domains, KPI cards and trend buckets into the right turns query state", async () => {
    const { trends } = installFetch(makeOverview());
    const update = vi.fn();
    const { container } = renderOverview(update);
    await screen.findByRole("button", { name: /有效交互轮次 120/ });

    fireEvent.click(screen.getByRole("button", { name: /播报失败：2 轮/ }));
    expect(update).toHaveBeenLastCalledWith(
      expect.objectContaining({ tab: "turns", failure: "playback", quick: "all", turn: "", cursor: "" }),
    );

    fireEvent.click(screen.getByRole("button", { name: /首反馈延迟 TTFR P95 640 ms/ }));
    expect(update).toHaveBeenLastCalledWith(expect.objectContaining({ tab: "turns", quick: "slow" }));

    fireEvent.click(screen.getByRole("button", { name: /明确异常率 5.0%/ }));
    expect(update).toHaveBeenLastCalledWith(expect.objectContaining({ tab: "turns", quick: "abnormal" }));

    fireEvent.click(screen.getByRole("button", { name: /本地优先：30 轮/ }));
    expect(update).toHaveBeenLastCalledWith(
      expect.objectContaining({ tab: "turns", route: "local_priority", failure: "" }),
    );

    fireEvent.click(screen.getByRole("button", { name: /车控：无异常率 96.7%/ }));
    expect(update).toHaveBeenLastCalledWith(expect.objectContaining({ tab: "turns", domain: "vehicle" }));

    fireEvent.click(screen.getByRole("checkbox", { name: "对比上周期" }));
    expect(update).toHaveBeenLastCalledWith({ comparePrev: false });

    fireEvent.change(screen.getByRole("combobox", { name: "趋势粒度" }), { target: { value: "5m" } });
    expect(update).toHaveBeenLastCalledWith({ granularity: "5m" });

    fireEvent.click(screen.getByRole("button", { name: /查看导航专项/ }));
    expect(update).toHaveBeenLastCalledWith(
      expect.objectContaining({ tab: "domains", domain: "", turn: "" }),
    );

    const firstBucketStart = trends.buckets[0].bucketStartMs;
    const hit = container.querySelector('[data-testid="trend-bucket"]') as Element;
    fireEvent.click(hit);
    expect(update).toHaveBeenLastCalledWith(
      expect.objectContaining({
        tab: "turns",
        range: "custom",
        from: firstBucketStart,
        to: firstBucketStart + 60 * 60 * 1000,
      }),
    );
  });

  it("stages auto-refresh data behind a non-disruptive hint and applies it on demand", async () => {
    const first = makeOverview();
    const second = makeOverview();
    second.totalTurns = 125;
    second.abnormalTurns = 7;
    second.asOfMs = first.asOfMs + 30_000;
    installFetch(first, () => second);

    renderOverview(vi.fn(), 20);
    const totalCard = await screen.findByRole("button", { name: /有效交互轮次 120/ });
    expect(within(totalCard).getByText("120")).toBeInTheDocument();

    const hint = await screen.findByTestId("new-data-hint", undefined, { timeout: 2_000 });
    expect(hint).toHaveTextContent("发现新数据");
    // The visible KPI is not yanked away while the hint waits.
    expect(screen.getByRole("button", { name: /有效交互轮次 120/ })).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: /有效交互轮次 125/ })).not.toBeInTheDocument();

    await userEvent.click(screen.getByRole("button", { name: "载入新数据" }));
    const updated = await screen.findByRole("button", { name: /有效交互轮次 125/ });
    expect(within(updated).getByText("125")).toBeInTheDocument();
    await waitFor(() => expect(screen.queryByTestId("new-data-hint")).not.toBeInTheDocument());
  });

  it("slides a rolling window via onPollWindow and still stages the fresh window behind the hint", async () => {
    const first = makeOverview();
    const second = makeOverview();
    second.from = WINDOW.from + 60_000;
    second.to = WINDOW.to + 60_000;
    second.totalTurns = 130;
    second.asOfMs = first.asOfMs + 60_000;
    const trends = makeTrends();
    const fetchMock = vi.fn(async (input: RequestInfo | URL) => {
      const url = new URL(String(input), "http://localhost");
      if (url.pathname.endsWith("/api/v2/telemetry/overview")) {
        return Response.json(url.searchParams.get("to") === String(WINDOW.to) ? first : second);
      }
      return Response.json(trends);
    });
    vi.stubGlobal("fetch", fetchMock);

    function Harness() {
      const [rollingWindow, setRollingWindow] = useState(WINDOW);
      return (
        <OverviewDashboard
          filters={parseUrlFilters("")}
          window={rollingWindow}
          token=""
          update={vi.fn()}
          pollMs={20}
          onPollWindow={() =>
            setRollingWindow((current) => ({
              from: current.from + 60_000,
              to: current.to + 60_000,
            }))
          }
        />
      );
    }

    render(<Harness />);
    expect(await screen.findByRole("button", { name: /有效交互轮次 120/ })).toBeInTheDocument();
    const hint = await screen.findByTestId("new-data-hint", undefined, { timeout: 2_000 });
    expect(hint).toBeInTheDocument();
    // The window slides in the query while the visible KPI stays pinned until "载入新数据".
    expect(screen.getByRole("button", { name: /有效交互轮次 120/ })).toBeInTheDocument();
    await waitFor(() => {
      const overviewCalls = fetchMock.mock.calls.filter(([input]) =>
        String(input).includes("/api/v2/telemetry/overview"),
      );
      expect(
        overviewCalls.some(([input]) => {
          const parsed = new URL(String(input), "http://localhost");
          return parsed.searchParams.get("from") === String(WINDOW.from + 60_000);
        }),
      ).toBe(true);
    });
    await userEvent.click(screen.getByRole("button", { name: "载入新数据" }));
    expect(await screen.findByRole("button", { name: /有效交互轮次 130/ })).toBeInTheDocument();
  });

  it("shows an actionable error for 503 and tolerates disabled/empty windows", async () => {
    vi.stubGlobal(
      "fetch",
      vi.fn(async () => new Response(JSON.stringify({ message: "warming up" }), { status: 503 })),
    );
    const firstRender = renderOverview();
    expect(await screen.findByRole("alert")).toHaveTextContent("遥测查询服务暂不可用 (503)");
    expect(screen.getByText(/warming up/)).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: /有效交互轮次/ })).not.toBeInTheDocument();
    firstRender.unmount();
    vi.unstubAllGlobals();

    const empty = makeOverview();
    empty.totalTurns = 0;
    empty.abnormalTurns = 0;
    empty.abnormalRate = null;
    empty.comparison = null;
    empty.domains = {};
    empty.completeness.rate = null;
    empty.completeness.receivedTurns = 0;
    installFetch(empty, undefined, { ...makeTrends(), buckets: [] });
    renderOverview();
    expect(await screen.findByText("当前时间窗口暂无交互轮次")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: /有效交互轮次 0/ })).toBeInTheDocument();
    expect((await screen.findAllByText("当前窗口暂无趋势数据")).length).toBeGreaterThan(0);
  });
});
