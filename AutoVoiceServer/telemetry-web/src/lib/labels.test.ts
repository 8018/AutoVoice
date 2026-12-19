import { describe, expect, it } from "vitest";
import {
  FAILURE_LABELS,
  ROUTE_LABELS,
  compactNumber,
  labelDomain,
  labelEntry,
  labelFlavor,
  labelNavigationOperation,
  labelNavigationOutcome,
  labelOperation,
  stageLabel,
  stageLane,
  stageTone,
  statusTone,
} from "./labels";

describe("presentation labels", () => {
  it("uses generated schema labels with readable fallbacks", () => {
    expect(labelEntry("wake")).toBe("语音唤醒");
    expect(labelEntry(null)).toBe("未知");
    expect(labelEntry("new_entry")).toBe("new_entry");
    expect(labelFlavor("iflytek")).toBe("小麦 讯飞");
    expect(labelFlavor("")).toBe("未知");
    expect(labelDomain("navigation")).toBe("导航");
    expect(labelDomain(null)).toBe("未分类");
    expect(labelOperation("climate.set")).toBe("climate.set");
    expect(labelOperation(null)).toBe("—");
    expect(labelNavigationOperation("trip_request")).toBe("多目的地规划");
    expect(labelNavigationOperation("unknown_op")).toBe("unknown_op");
    expect(labelNavigationOutcome("handed_off")).toBe("已交接");
    expect(labelNavigationOutcome("unknown_outcome")).toBe("unknown_outcome");
    expect(stageLabel("vad")).toBe("VAD 分段");
    expect(stageLane("vad")).toBe(0);
    expect(FAILURE_LABELS.arbiter).toBe("仲裁双败");
    expect(ROUTE_LABELS.local_fallback_timeout).toBe("云端超时 → 本地兜底");
  });

  it("derives tones and compact numbers for status dots and counters", () => {
    expect(statusTone("arbiter", "routed")).toBe("ok");
    expect(statusTone("arbiter", "fallback")).toBe("warn");
    expect(statusTone("arbiter", "failed")).toBe("bad");
    expect(statusTone("execution", "applied")).toBe("ok");
    expect(statusTone("execution", "rejected")).toBe("warn");
    expect(statusTone("playback", "completed")).toBe("ok");
    expect(statusTone("playback", "interrupted")).toBe("warn");
    expect(statusTone("playback", "failed")).toBe("bad");
    expect(statusTone("playback", null)).toBe("muted");
    expect(stageTone("absent")).toBe("muted");
    expect(stageTone("failed")).toBe("bad");
    expect(stageTone("pending")).toBe("warn");
    expect(stageTone("applied")).toBe("ok");
    expect(compactNumber(1_500_000)).toBe("1.5M");
    expect(compactNumber(15_000)).toBe("15k");
    expect(compactNumber(42)).toBe("42");
  });
});
