import { describe, expect, it } from "vitest";
import {
  buildCompareParams,
  buildNavigationParams,
  buildOverviewParams,
  buildTurnsParams,
  buildTrendsParams,
} from "./api";
import { parseUrlFilters } from "./filters";

const WINDOW = { from: 1_000, to: 2_000 };
const ALL_FILTERS = parseUrlFilters(
  "?tab=turns&flavor=open&version=1.5.0&entry=wake&device=car-1&domain=vehicle&q=nav&failure=playback&route=local_fallback_timeout&operation=plan&minTtfr=100&maxTtfr=900&minTtfa=200&maxTtfa=1200&leftSpec=flavor%3Aopen&rightSpec=flavor%3Aiflytek",
);

describe("telemetry v2 query builders", () => {
  it("overview: common filters plus comparePrev true|false", () => {
    const params = buildOverviewParams(ALL_FILTERS, WINDOW, true);
    expect(params.get("from")).toBe("1000");
    expect(params.get("to")).toBe("2000");
    expect(params.get("comparePrev")).toBe("true");
    for (const [key, value] of [
      ["flavor", "open"],
      ["version", "1.5.0"],
      ["entry", "wake"],
      ["device", "car-1"],
      ["domain", "vehicle"],
    ]) {
      expect(params.get(key)).toBe(value);
    }
    expect(params.get("q")).toBeNull();
    expect(params.get("failure")).toBeNull();
    expect(buildOverviewParams(ALL_FILTERS, WINDOW, false).get("comparePrev")).toBe("false");
  });

  it("trends: common filters and explicit granularity", () => {
    const params = buildTrendsParams(ALL_FILTERS, WINDOW, "5m");
    expect(params.get("granularity")).toBe("5m");
    expect(params.get("domain")).toBe("vehicle");
    expect(params.get("entry")).toBe("wake");
  });

  it("turns: sends all advanced filters, cursor and limit; quick presets map to contract params", () => {
    const params = buildTurnsParams(ALL_FILTERS, WINDOW);
    expect(params.get("q")).toBe("nav");
    expect(params.get("failure")).toBe("playback");
    expect(params.get("route")).toBe("local_fallback_timeout");
    expect(params.get("operation")).toBe("plan");
    expect(params.get("minTtfr")).toBe("100");
    expect(params.get("maxTtfr")).toBe("900");
    expect(params.get("minTtfa")).toBe("200");
    expect(params.get("maxTtfa")).toBe("1200");
    expect(params.get("limit")).toBe("50");
    expect(params.get("cursor")).toBeNull();
    expect(params.get("abnormal")).toBeNull();

    const withCursor = buildTurnsParams({ ...ALL_FILTERS, cursor: "opaque-cursor" }, WINDOW);
    expect(withCursor.get("cursor")).toBe("opaque-cursor");
    expect(buildTurnsParams(ALL_FILTERS, WINDOW, null).get("cursor")).toBeNull();
    expect(buildTurnsParams(ALL_FILTERS, WINDOW, undefined, 999).get("limit")).toBe("200");

    const abnormal = buildTurnsParams(
      { ...parseUrlFilters(""), quick: "abnormal" },
      WINDOW,
    );
    expect(abnormal.get("abnormal")).toBe("true");
    expect(abnormal.get("failure")).toBeNull();
    const fallback = buildTurnsParams({ ...parseUrlFilters(""), quick: "fallback" }, WINDOW);
    expect(fallback.get("route")).toBe("local_fallback_timeout");
    const slow = buildTurnsParams({ ...parseUrlFilters(""), quick: "slow" }, WINDOW);
    expect(slow.get("minTtfr")).toBe("800");
  });

  it("navigation: only from/to/device/flavor/version; compare: only from/to plus both specs", () => {
    const nav = buildNavigationParams(ALL_FILTERS, WINDOW);
    expect(nav.get("from")).toBe("1000");
    expect(nav.get("to")).toBe("2000");
    expect(nav.get("device")).toBe("car-1");
    expect(nav.get("flavor")).toBe("open");
    expect(nav.get("version")).toBe("1.5.0");
    for (const key of ["entry", "domain", "q", "failure", "route", "minTtfr"]) {
      expect(nav.get(key)).toBeNull();
    }
    const compare = buildCompareParams(WINDOW, "version:1.5.0", "version:1.4.2");
    expect(Array.from(compare.keys()).sort()).toEqual(["from", "leftSpec", "rightSpec", "to"]);
    expect(compare.get("leftSpec")).toBe("version:1.5.0");
    expect(compare.get("rightSpec")).toBe("version:1.4.2");
  });
});
