import { fireEvent, render, screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, describe, expect, it, vi } from "vitest";
import { NAVIGATION_OUTCOMES } from "../generated/schemaV2";
import { parseUrlFilters } from "../lib/filters";
import { WINDOW, makeCompare, makeNavigation, makeOverview } from "../test/fixtures";
import DomainsAndCompare from "./DomainsAndCompare";

afterEach(() => {
  vi.unstubAllGlobals();
  vi.restoreAllMocks();
});

interface FetchOptions {
  compareStatus?: number;
  navigationStatus?: number;
}

function installFetch(options: FetchOptions = {}) {
  const overview = makeOverview();
  const navigation = makeNavigation();
  const compare = makeCompare();
  const fetchMock = vi.fn(async (input: RequestInfo | URL) => {
    const url = new URL(String(input), "http://localhost");
    if (url.pathname.endsWith("/api/v2/telemetry/domains/navigation")) {
      if (options.navigationStatus) return new Response("no nav", { status: options.navigationStatus });
      return Response.json(navigation);
    }
    if (url.pathname.endsWith("/api/v2/telemetry/overview")) return Response.json(overview);
    if (url.pathname.endsWith("/api/v2/telemetry/compare")) {
      if (options.compareStatus) return new Response("bad spec", { status: options.compareStatus });
      return Response.json(compare);
    }
    throw new Error(`unexpected fetch ${url.toString()}`);
  });
  vi.stubGlobal("fetch", fetchMock);
  return { fetchMock, overview, navigation, compare };
}

function renderDomains(
  update = vi.fn(),
  filterSearch = "?tab=domains",
  availableFilters = makeOverview().availableFilters,
) {
  const view = render(
    <DomainsAndCompare
      filters={parseUrlFilters(filterSearch)}
      window={WINDOW}
      token=""
      update={update}
      availableFilters={availableFilters}
    />,
  );
  return { update, ...view };
}

function cellTexts(row: HTMLElement): string[] {
  return within(row)
    .getAllByRole("cell")
    .map((cell) => (cell.textContent ?? "").replace(/\s+/g, " ").trim());
}

describe("DomainsAndCompare — navigation table", () => {
  it("renders all 13 schema operations, collapses zero outcome columns and drills via failure/timeout/sample turn ids", async () => {
    installFetch();
    const update = vi.fn();
    renderDomains(update);

    const table = await screen.findByRole("table", { name: "导航操作结果矩阵" });
    const bodyRows = table.querySelectorAll("tbody tr");
    expect(bodyRows).toHaveLength(13);
    expect(table.querySelectorAll("th.outcome-col")).toHaveLength(3);
    for (const operation of [
      "plan",
      "start",
      "stop",
      "search",
      "cancel_search",
      "map_visibility",
      "map_control",
      "audio_mute",
      "audio_volume",
      "trip_request",
      "trip_authorization",
      "sdk_submit",
      "uri_submit",
    ]) {
      expect(table.querySelector(`tr[data-operation="${operation}"]`)).not.toBeNull();
    }
    expect(within(table).getByText("路线规划")).toBeInTheDocument();
    expect(within(table).getByText("URI 发起导航")).toBeInTheDocument();
    expect(screen.getByText("已折叠 8 个零值结果列；仍保留全部 13 个操作行。")).toBeInTheDocument();

    const planRow = table.querySelector('tr[data-operation="plan"]') as HTMLElement;
    expect(within(planRow).getByText("66.7%")).toBeInTheDocument();
    expect(cellTexts(planRow).slice(1, 8)).toEqual(["3", "66.7%", "1", "0", "0", "210 ms", "400 ms"]);

    fireEvent.click(within(planRow).getByTitle("查看失败样本轮次 turn-fail"));
    expect(update).toHaveBeenLastCalledWith(
      expect.objectContaining({ tab: "turns", turn: "turn-fail", cursor: "", quick: "all" }),
    );
    fireEvent.click(within(planRow).getByTitle(/打开轮次 turn-fail/));
    expect(update).toHaveBeenLastCalledWith(expect.objectContaining({ tab: "turns", turn: "turn-fail" }));

    const searchRow = table.querySelector('tr[data-operation="search"]') as HTMLElement;
    fireEvent.click(within(searchRow).getByTitle("查看超时样本轮次 turn-timeout"));
    expect(update).toHaveBeenLastCalledWith(expect.objectContaining({ tab: "turns", turn: "turn-timeout" }));
    fireEvent.click(within(searchRow).getByTitle("查看限流样本轮次 turn-timeout"));
    expect(update).toHaveBeenLastCalledWith(expect.objectContaining({ tab: "turns", turn: "turn-timeout" }));

    fireEvent.click(screen.getByRole("button", { name: /显示零值列 \(8\)/ }));
    expect(update).toHaveBeenLastCalledWith({ zeroCols: true });

    const handshakes = screen.getByLabelText("导航协议握手分布");
    expect(handshakes).toHaveTextContent("新协议 navigation_proposal_v1 3");
    expect(handshakes).toHaveTextContent("旧协议 legacy 2");
    expect(handshakes).toHaveTextContent("被拒绝 declined 1");
  });

  it("shows all 11 outcome columns when zeroCols is enabled", async () => {
    installFetch();
    renderDomains(vi.fn(), "?tab=domains&zero=1");
    const table = await screen.findByRole("table", { name: "导航操作结果矩阵" });
    expect(table.querySelectorAll("th.outcome-col")).toHaveLength(11);
    for (const row of Array.from(table.querySelectorAll("tbody tr"))) {
      expect(row.querySelectorAll("td.outcome-col")).toHaveLength(11);
    }
    const headers = Array.from(table.querySelectorAll("th.outcome-col")).map((th) => th.textContent ?? "");
    for (const outcome of NAVIGATION_OUTCOMES) {
      expect(headers.some((header) => header.includes(outcome))).toBe(true);
    }
    expect(screen.getByRole("button", { name: "折叠零值列" })).toBeInTheDocument();
  });

  it("surfaces nav API 404/503 errors without crashing and renders domain health cards from overview", async () => {
    installFetch({ navigationStatus: 503 });
    const update = vi.fn();
    const view = renderDomains(update);
    const navPanel = screen.getByRole("region", { name: "导航专项质量" });
    expect(await within(navPanel).findByRole("alert")).toHaveTextContent("遥测查询服务暂不可用 (503)");

    const healthButtons = await screen.findAllByRole("button", { name: "查看轮次 →" });
    expect(healthButtons).toHaveLength(3);
    fireEvent.click(healthButtons[0]);
    expect(update).toHaveBeenLastCalledWith(
      expect.objectContaining({ tab: "turns", domain: "vehicle", turn: "", cursor: "" }),
    );
    expect(screen.getByText("其他业务域健康")).toBeInTheDocument();
    view.unmount();
  });
});

describe("DomainsAndCompare — compare panel", () => {
  it("calls /compare with both specs and renders side-by-side rows, n1/n2, delta, small-sample and comparability warnings", async () => {
    const { fetchMock } = installFetch();
    renderDomains(vi.fn(), "?tab=domains&leftSpec=flavor%3Aopen&rightSpec=flavor%3Aiflytek");

    const table = await screen.findByRole("table", { name: "切片对比表" });
    expect(table.querySelectorAll("tbody tr")).toHaveLength(7);
    const abnormalRow = within(table).getByText("明确异常率").closest("tr") as HTMLElement;
    expect(cellTexts(abnormalRow).slice(1)).toEqual(["5.0%", "11.1%", "-6.1 pp", "120 / 18"]);
    const ttfrRow = within(table).getByText("TTFR P50").closest("tr") as HTMLElement;
    expect(cellTexts(ttfrRow).slice(1)).toEqual(["280 ms", "310 ms", "-30 ms", "100 / 15"]);
    expect(within(table).getByText("样本 n1 / n2")).toBeInTheDocument();
    expect(within(table).getAllByText("flavor:open").length).toBeGreaterThan(0);
    expect(within(table).getAllByText("flavor:iflytek").length).toBeGreaterThan(0);
    const warningList = screen.getByRole("status", { name: "可比性警告" });
    expect(warningList).toHaveTextContent("小样本");
    expect(warningList).toHaveTextContent("样本分层不可比，仅供描述性参考");
    expect(screen.getByText("左侧 n = 120")).toBeInTheDocument();
    expect(screen.getByText("右侧 n = 18")).toBeInTheDocument();
    expect(screen.getAllByText("小样本 n<20").length).toBeGreaterThan(0);
    expect(screen.getByText("样本分层不可比，仅供描述性参考", { selector: ".pill" })).toBeInTheDocument();
    expect(screen.getByText("查看分层构成（入口 / 设备）与可比性依据")).toBeInTheDocument();

    const compareCall = fetchMock.mock.calls.find(([input]) =>
      String(input).includes("/api/v2/telemetry/compare"),
    ) as unknown as [string, RequestInit];
    const compareUrl = new URL(compareCall[0], "http://localhost");
    expect(compareUrl.searchParams.get("leftSpec")).toBe("flavor:open");
    expect(compareUrl.searchParams.get("rightSpec")).toBe("flavor:iflytek");
    expect(compareUrl.searchParams.get("from")).toBe(String(WINDOW.from));
    expect(compareUrl.searchParams.get("to")).toBe(String(WINDOW.to));
  });

  it("updates leftSpec/rightSpec via slice selects and preset buttons", async () => {
    installFetch();
    const update = vi.fn();
    renderDomains(update, "?tab=domains");
    await screen.findByRole("table", { name: "切片对比表" });

    await userEvent.selectOptions(screen.getByLabelText("左侧切片维度"), "version");
    expect(update).toHaveBeenLastCalledWith({ leftSpec: "version:1.5.0" });

    fireEvent.click(screen.getByRole("button", { name: "渠道：Open vs 讯飞" }));
    expect(update).toHaveBeenLastCalledWith({ leftSpec: "flavor:open", rightSpec: "flavor:iflytek" });
    fireEvent.click(screen.getByRole("button", { name: "按版本对比" }));
    expect(update).toHaveBeenLastCalledWith({
      leftSpec: "version:1.5.0",
      rightSpec: "version:1.4.2",
    });
  });

  it("does not call /compare for an invalid slice and shows a clear prompt", async () => {
    const { fetchMock } = installFetch();
    renderDomains(vi.fn(), "?tab=domains&leftSpec=");
    await screen.findByRole("table", { name: "导航操作结果矩阵" });
    expect(screen.getByText(/请为左右两侧选择有效的切片取值后再对比/)).toBeInTheDocument();
    expect(screen.getByText(/尚未选择/)).toBeInTheDocument();
    expect(fetchMock.mock.calls.some(([input]) => String(input).includes("/compare"))).toBe(false);
  });

  it("surfaces invalid compare requests (400) from the server", async () => {
    installFetch({ compareStatus: 400 });
    renderDomains(vi.fn(), "?tab=domains&leftSpec=flavor%3Aopen&rightSpec=flavor%3Aiflytek");
    const panel = screen.getByRole("region", { name: "版本与渠道对比" });
    expect(await within(panel).findByRole("alert")).toHaveTextContent("查询参数无效 (400)");
  });
});
