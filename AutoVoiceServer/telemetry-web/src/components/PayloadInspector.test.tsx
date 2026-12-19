import { fireEvent, render, screen } from "@testing-library/react";
import { describe, expect, it, vi } from "vitest";
import type { TurnEventV2 } from "../lib/api";
import PayloadInspector from "./PayloadInspector";

function makeEvent(overrides: Partial<TurnEventV2> = {}): TurnEventV2 {
  return {
    id: 1,
    eventUid: "evt-1",
    turnId: "turn-1",
    spanId: "span-1",
    parentSpanId: null,
    emitter: "client",
    stage: "llm",
    phase: "point",
    eventEpochMs: 1_800_000_000_000,
    deviceMonoMs: 12_345,
    durationMs: 780,
    level: "info",
    result: "ok",
    reason: "done",
    payload: {},
    receivedMs: 1_800_000_000_500,
    ...overrides,
  };
}

describe("PayloadInspector", () => {
  it("renders the complete payload JSON without truncation, including long strings and deep nesting", () => {
    const longText = "长文本-".repeat(2_500);
    const payload = {
      text: longText,
      nested: { level1: { level2: { list: [1, 2, 3, { deep: "完整载荷" }] } } },
      escaped: "<script>alert(1)</script> & \"quotes\"",
      longArray: Array.from({ length: 200 }, (_, index) => index),
    };
    const event = makeEvent({ payload });
    render(<PayloadInspector events={[event]} label="LLM · 完整载荷" />);

    const pre = screen.getByTestId("payload-json");
    expect(pre.textContent).toBe(JSON.stringify(payload, null, 2));
    expect(pre.textContent).toContain(longText);
    expect(pre.textContent?.length).toBeGreaterThan(longText.length);
    expect(screen.getByText("evt-1")).toBeInTheDocument();
    expect(screen.getByText("span-1 / —")).toBeInTheDocument();
    expect(screen.getByText("12345")).toBeInTheDocument();
    expect(screen.getByTestId("event-json").textContent).toContain("span-1");
    expect(screen.getByTestId("event-json").textContent).toContain("evt-1");
  });

  it("switches between all events of a paired span and can copy the payload", async () => {
    const writeText = vi.fn().mockResolvedValue(undefined);
    Object.defineProperty(navigator, "clipboard", {
      value: { writeText },
      configurable: true,
    });
    const start = makeEvent({ id: 1, eventUid: "start", stage: "tts_play_start", phase: "start", payload: { startKey: "开始" } });
    const end = makeEvent({
      id: 2,
      eventUid: "end",
      stage: "tts_play_end",
      phase: "end",
      result: "completed",
      payload: { endKey: "结束", nested: { ok: true } },
    });
    render(<PayloadInspector events={[start, end]} />);

    expect(screen.getByTestId("payload-json").textContent).toContain("startKey");
    fireEvent.click(screen.getByRole("button", { name: /TTS 播放结束 · end/ }));
    expect(screen.getByTestId("payload-json").textContent).toContain("endKey");
    expect(screen.getByTestId("payload-json").textContent).toContain('"ok": true');

    fireEvent.click(screen.getByRole("button", { name: "复制 payload JSON" }));
    expect(await screen.findByRole("button", { name: "已复制" })).toBeInTheDocument();
    expect(writeText).toHaveBeenCalledWith(JSON.stringify(end.payload, null, 2));
  });

  it("handles a missing payload defensively", () => {
    render(<PayloadInspector events={[makeEvent({ payload: null })]} />);
    expect(screen.getByTestId("payload-json").textContent).toBe("{}");
  });
});
