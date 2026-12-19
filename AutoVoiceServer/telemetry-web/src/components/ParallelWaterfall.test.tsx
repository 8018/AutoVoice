import { fireEvent, render, screen } from "@testing-library/react";
import { describe, expect, it } from "vitest";
import { LANE_LABELS } from "../generated/schemaV2";
import { makeDetailEvents, makeTurn } from "../test/fixtures";
import ParallelWaterfall from "./ParallelWaterfall";

describe("ParallelWaterfall", () => {
  it("renders six named lanes, the 0ms EoU baseline and negative-time bars on schema lanes", () => {
    const { container } = render(<ParallelWaterfall events={makeDetailEvents()} fact={makeTurn("turn-1")} />);
    expect(screen.getByTestId("parallel-waterfall")).toBeInTheDocument();
    expect(container.querySelectorAll(".wf-lane-label")).toHaveLength(6);
    for (const lane of LANE_LABELS) {
      expect(screen.getByText(lane)).toBeInTheDocument();
    }
    expect(container.querySelectorAll(".wf-tick.is-zero")).toHaveLength(1);
    expect(container.querySelector(".wf-tick.is-zero")).toHaveTextContent("0 ms · EoU");
    expect(screen.getByText(/基准/)).toHaveTextContent("EoU");

    const vadBar = container.querySelector('[data-testid="wf-bar"][data-stage="vad"]') as HTMLButtonElement;
    expect(vadBar).not.toBeNull();
    expect(vadBar.dataset.lane).toBe("0");
    expect(vadBar.dataset.start).toBe("-1400");
    expect(vadBar.dataset.end).toBe("0");
    const playBar = container.querySelector('[data-testid="wf-bar"][data-stage="tts_play_start"]') as HTMLButtonElement;
    expect(playBar.dataset.lane).toBe("5");
    expect(playBar.dataset.start).toBe("600");
    expect(playBar.dataset.end).toBe("1500");
    const asrBar = container.querySelector('[data-testid="wf-bar"][data-stage="cloud_asr"]') as HTMLButtonElement;
    expect(asrBar.dataset.lane).toBe("2");
    expect(asrBar.dataset.start).toBe("300");
    expect(screen.getByText(/1 段使用 Epoch 回退/)).toBeInTheDocument();
  });

  it("opens the full payload inspector when any block is clicked", () => {
    const { container } = render(<ParallelWaterfall events={makeDetailEvents()} fact={makeTurn("turn-1")} />);
    expect(screen.queryByTestId("payload-inspector")).not.toBeInTheDocument();
    const vadBar = container.querySelector('[data-testid="wf-bar"][data-stage="vad"]') as HTMLButtonElement;
    fireEvent.click(vadBar);
    const payload = screen.getByTestId("payload-json");
    expect(payload.textContent).toContain("vad-payload-完整-123");
    expect(payload.textContent).toContain("46080");

    const playBar = container.querySelector('[data-testid="wf-bar"][data-stage="tts_play_start"]') as HTMLButtonElement;
    fireEvent.click(playBar);
    expect(screen.getByTestId("payload-json").textContent).toContain("cacheHit");
    fireEvent.click(screen.getByRole("button", { name: /TTS 播放结束 · end/ }));
    expect(screen.getByTestId("payload-json").textContent).toContain("playedMs");
    fireEvent.click(screen.getByRole("button", { name: "关闭载荷检查器" }));
    expect(screen.queryByTestId("payload-inspector")).not.toBeInTheDocument();
  });

  it("visually flags truncated and late spans and explains the legend", () => {
    const events = makeDetailEvents();
    events[1] = { ...events[1], receivedMs: (events[0].receivedMs ?? 0) + 5_000 };
    const truncated = {
      ...events[2],
      id: 99,
      eventUid: "open",
      stage: "tts_play_start",
      phase: "start",
      spanId: "never-closed",
      eventEpochMs: (events[0].eventEpochMs ?? 0) + 900,
      deviceMonoMs: 10_900,
      durationMs: null,
      payload: {},
      receivedMs: (events[0].receivedMs ?? 0) + 100,
    };
    const { container } = render(
      <ParallelWaterfall events={[...events, truncated]} fact={makeTurn("turn-1")} />,
    );
    const lateBar = container.querySelector('[data-testid="wf-bar"][data-stage="local_nlu"]') as HTMLButtonElement;
    expect(lateBar).toHaveClass("is-late");
    expect(lateBar.dataset.flags).toContain("late");
    const openPoint = container.querySelector('[data-testid="wf-point"][data-stage="tts_play_start"]') as HTMLButtonElement;
    expect(openPoint).not.toBeNull();
    expect(openPoint).toHaveClass("is-truncated");
    expect(openPoint.dataset.flags).toContain("truncated");
    expect(screen.getByText("虚线：未闭合 / 截断")).toBeInTheDocument();
    expect(screen.getByText("橙点：封包后迟到回执")).toBeInTheDocument();
  });
});
