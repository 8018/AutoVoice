import { act, renderHook, waitFor } from "@testing-library/react";
import { beforeEach, describe, expect, it } from "vitest";
import {
  DEFAULT_FILTERS,
  MAX_WINDOW_MS,
  applyFilterPatch,
  autoGranularity,
  filtersToSearch,
  parseSliceSpec,
  parseUrlFilters,
  resolveWindow,
  validWindow,
} from "../lib/filters";
import { useUrlFilters } from "./useUrlFilters";

beforeEach(() => {
  window.history.replaceState(null, "", "/telemetry/");
});

describe("filter URL codec", () => {
  it("falls back safely for invalid tabs, quick values, windows and numeric ranges", () => {
    const filters = parseUrlFilters(
      "?tab=bogus&range=custom&from=bad&to=10&minTtfr=-2&maxTtfa=oops&quick=nope&comparePrev=0&zero=1&granularity=2h",
    );
    expect(filters.tab).toBe("overview");
    expect(filters.range).toBe("24h");
    expect(filters.from).toBeNull();
    expect(filters.to).toBeNull();
    expect(filters.quick).toBe("all");
    expect(filters.minTtfr).toBe("");
    expect(filters.maxTtfa).toBe("");
    expect(filters.granularity).toBe("");
    expect(filters.comparePrev).toBe(false);
    expect(filters.zeroCols).toBe(true);
  });

  it("round-trips every URL-synced field", () => {
    const search =
      "?tab=turns&range=custom&from=1000&to=2000&flavor=open&version=1.5.0&entry=wake&device=car-1&domain=vehicle&turn=t1&q=hello&quick=slow&failure=playback&route=local_fallback_timeout&operation=climate.set&minTtfr=100&maxTtfr=900&minTtfa=200&maxTtfa=1200&comparePrev=0&granularity=5m&leftSpec=flavor:iflytek&rightSpec=entry:wake&zero=1&cursor=abc";
    const filters = parseUrlFilters(search);
    expect(filters.range).toBe("custom");
    expect(filters.from).toBe(1000);
    expect(filters.to).toBe(2000);
    expect(filters.turn).toBe("t1");
    expect(filters.q).toBe("hello");
    expect(filters.leftSpec).toBe("flavor:iflytek");
    expect(filters.rightSpec).toBe("entry:wake");
    expect(filters.zeroCols).toBe(true);
    expect(parseUrlFilters(filtersToSearch(filters))).toEqual(filters);
  });

  it("drops from/to for presets, rejects >7d custom windows, and clears cursor outside turns", () => {
    expect(parseUrlFilters("?range=1h&from=1000&to=2000").range).toBe("1h");
    expect(parseUrlFilters("?range=1h&from=1000&to=2000").from).toBeNull();
    const tooLong = parseUrlFilters(`?range=custom&from=1000&to=${1000 + MAX_WINDOW_MS + 1}`);
    expect(tooLong.range).toBe("24h");
    expect(tooLong.from).toBeNull();
    expect(validWindow(1000, 1000 + MAX_WINDOW_MS)).toBe(true);
    expect(validWindow(2000, 1000)).toBe(false);

    const patched = applyFilterPatch(
      { ...DEFAULT_FILTERS, tab: "turns", cursor: "abc", from: 1000, to: 2000, range: "custom" },
      { range: "7d" },
    );
    expect(patched.range).toBe("7d");
    expect(patched.from).toBeNull();
    expect(patched.to).toBeNull();
    const overviewPatch = applyFilterPatch({ ...DEFAULT_FILTERS, tab: "turns", cursor: "abc" }, { tab: "overview" });
    expect(overviewPatch.cursor).toBe("");
  });

  it("resolves preset windows from an anchor and picks sensible auto granularity", () => {
    const anchor = 1_800_000_000_000;
    expect(resolveWindow({ range: "1h", from: null, to: null }, anchor)).toEqual({
      from: anchor - 3_600_000,
      to: anchor,
    });
    expect(resolveWindow({ range: "custom", from: 1000, to: 2000 }, anchor)).toEqual({
      from: 1000,
      to: 2000,
    });
    expect(autoGranularity(anchor - 3_600_000, anchor)).toBe("5m");
    expect(autoGranularity(anchor - 24 * 3_600_000, anchor)).toBe("1h");
    expect(autoGranularity(anchor - 7 * 24 * 3_600_000, anchor)).toBe("1d");
  });

  it("parses compare slices with colon or equals and rejects invalid slices", () => {
    expect(parseSliceSpec("flavor:open")).toEqual({ field: "flavor", value: "open" });
    expect(parseSliceSpec("version=1.4.1")).toEqual({ field: "version", value: "1.4.1" });
    expect(parseSliceSpec("nope:value")).toBeNull();
    expect(parseSliceSpec("flavor:")).toBeNull();
    expect(parseSliceSpec("open")).toBeNull();
  });
});

describe("useUrlFilters history integration", () => {
  it("pushes filter changes, supports back and forward, and emits canonical share URLs", async () => {
    const { result } = renderHook(() => useUrlFilters());
    expect(result.current.filters.tab).toBe("overview");

    act(() => result.current.setFilters({ tab: "turns", device: "car-mi14-01" }));
    expect(result.current.filters.tab).toBe("turns");
    expect(result.current.filters.device).toBe("car-mi14-01");
    expect(window.location.search).toContain("tab=turns");
    expect(window.location.search).toContain("device=car-mi14-01");

    act(() => result.current.setFilters({ flavor: "open", q: "空调" }));
    expect(result.current.filters.flavor).toBe("open");
    expect(result.current.filters.q).toBe("空调");
    const share = result.current.shareUrl();
    expect(share).toContain("/telemetry/?");
    expect(share).toContain("tab=turns");
    expect(share).not.toContain("token");

    act(() => window.history.back());
    await waitFor(() => expect(result.current.filters.flavor).toBe(""));
    expect(result.current.filters.device).toBe("car-mi14-01");
    expect(result.current.filters.q).toBe("");

    act(() => window.history.back());
    await waitFor(() => expect(result.current.filters.tab).toBe("overview"));
    expect(result.current.filters.device).toBe("");

    act(() => window.history.forward());
    await waitFor(() => expect(result.current.filters.device).toBe("car-mi14-01"));
  });

  it("supports replace-mode normalization, custom windows and resetScope", () => {
    const { result } = renderHook(() => useUrlFilters());
    act(() => result.current.setFilters({ range: "custom", from: 1000, to: 2000, device: "dev-1" }));
    expect(result.current.filters.range).toBe("custom");
    expect(result.current.filters.from).toBe(1000);
    expect(result.current.filters.to).toBe(2000);
    expect(window.location.search).toContain("range=custom");

    act(() => result.current.setFilters({ range: "custom", from: 5000, to: 4000 }));
    expect(result.current.filters.range).toBe("24h");
    expect(window.location.search).not.toContain("from=");

    act(() => result.current.setFilters({ tab: "turns", cursor: "next", leftSpec: "version:1.5.0" }));
    act(() => result.current.resetScope());
    expect(result.current.filters.tab).toBe("turns");
    expect(result.current.filters.device).toBe("");
    expect(result.current.filters.cursor).toBe("");
    expect(result.current.filters.range).toBe("24h");
    expect(result.current.filters.leftSpec).toBe("version:1.5.0");
  });
});
