import { describe, expect, it } from "vitest";
import type { TurnEventV2 } from "./api";
import {
  buildWaterfall,
  buildWaterfallAxis,
  findAnchor,
  pctOf,
  sortRawEvents,
} from "./waterfall";

const EPOCH = 1_800_000_000_000;

function event(id: number, stage: string, patch: Partial<TurnEventV2> = {}): TurnEventV2 {
  return {
    id,
    eventUid: `e${id}`,
    stage,
    phase: "point",
    eventEpochMs: EPOCH + id * 100,
    deviceMonoMs: 10_000 + id * 100,
    payload: {},
    ...patch,
  };
}

describe("parallel waterfall geometry", () => {
  it("anchors on the last VAD end, draws negative VAD time, pairs spans by spanId and maps schema lanes", () => {
    const events: TurnEventV2[] = [
      event(1, "vad", { phase: "end", deviceMonoMs: 10_000, eventEpochMs: EPOCH, durationMs: 1_400 }),
      event(2, "local_nlu", { deviceMonoMs: 10_080, eventEpochMs: EPOCH + 80, durationMs: 80 }),
      event(3, "cloud_asr", {
        emitter: "server",
        deviceMonoMs: null,
        eventEpochMs: EPOCH + 600,
        durationMs: 300,
      }),
      event(4, "tts_play_start", {
        phase: "start",
        spanId: "sp-play",
        deviceMonoMs: 10_600,
        eventEpochMs: EPOCH + 600,
      }),
      event(5, "tts_play_end", {
        phase: "end",
        spanId: "sp-play",
        deviceMonoMs: 11_500,
        eventEpochMs: EPOCH + 1_500,
        result: "completed",
      }),
    ];
    const model = buildWaterfall(events, "wake");
    expect(model.anchor.source).toBe("vad_end");
    expect(model.anchor.monoMs).toBe(10_000);
    expect(model.baseline).toBe("mono");
    expect(model.undatedCount).toBe(0);

    const vad = model.spans.find((span) => span.stage === "vad");
    expect(vad).toBeDefined();
    expect(vad?.startMs).toBe(-1_400);
    expect(vad?.endMs).toBe(0);
    expect(vad?.lane).toBe(0);
    expect(vad?.durationMs).toBe(1_400);
    expect(vad?.point).toBe(false);

    const nlu = model.spans.find((span) => span.stage === "local_nlu");
    expect(nlu?.startMs).toBe(0);
    expect(nlu?.endMs).toBe(80);
    expect(nlu?.lane).toBe(1);

    const asr = model.spans.find((span) => span.stage === "cloud_asr");
    expect(asr?.clock).toBe("epoch");
    expect(asr?.startMs).toBe(300);
    expect(asr?.endMs).toBe(600);
    expect(asr?.lane).toBe(2);
    expect(asr?.hasMono).toBe(false);

    const play = model.spans.find((span) => span.stage === "tts_play_start");
    expect(play?.startMs).toBe(600);
    expect(play?.endMs).toBe(1_500);
    expect(play?.lane).toBe(5);
    expect(play?.events).toHaveLength(2);
    expect(play?.clock).toBe("mono");
    // The explicit end event was consumed into the start/end pair, not rendered as a separate point.
    expect(model.spans.some((span) => span.stage === "tts_play_end")).toBe(false);

    const axis = buildWaterfallAxis(model.spans);
    expect(axis.minMs).toBeLessThanOrEqual(-1_400);
    expect(axis.maxMs).toBeGreaterThanOrEqual(1_500);
    expect(axis.ticks).toContain(0);
    expect(axis.zeroPct).toBeGreaterThan(0);
    expect(axis.zeroPct).toBeLessThan(100);
    expect(pctOf(0, axis)).toBeCloseTo(axis.zeroPct, 6);
    expect(pctOf(-1_400, axis)).toBeLessThan(axis.zeroPct);
    expect(pctOf(1_500, axis)).toBeGreaterThan(axis.zeroPct);
  });

  it("uses the earliest utterance_start for text turns and falls back to epoch without any mono", () => {
    const textEvents = [
      event(1, "utterance_start", { deviceMonoMs: 2_000, eventEpochMs: EPOCH }),
      event(2, "utterance_start", { deviceMonoMs: 2_100, eventEpochMs: EPOCH + 100 }),
      event(3, "cloud_asr", { deviceMonoMs: 2_500, eventEpochMs: EPOCH + 500, durationMs: 100 }),
    ];
    expect(findAnchor(textEvents, "text")).toMatchObject({ monoMs: 2_000, source: "utterance_start" });
    const text = buildWaterfall(textEvents, "text");
    expect(text.anchor.monoMs).toBe(2_000);
    expect(text.spans.find((span) => span.stage === "cloud_asr")?.startMs).toBe(400);

    const epochOnly = [
      event(1, "vad", { phase: "end", deviceMonoMs: null, eventEpochMs: 50_000, durationMs: 500 }),
      event(2, "cloud_asr", { deviceMonoMs: null, eventEpochMs: 50_100, durationMs: 50 }),
    ];
    const fallback = buildWaterfall(epochOnly, "button");
    expect(fallback.baseline).toBe("epoch");
    expect(fallback.anchor.source).toBe("epoch_fallback");
    expect(fallback.spans.find((span) => span.stage === "vad")?.startMs).toBe(-500);
    expect(fallback.spans.find((span) => span.stage === "cloud_asr")?.startMs).toBe(50);
  });

  it("pairs well-known start/end stage families without a spanId", () => {
    const events = [
      event(1, "vad", { phase: "end", deviceMonoMs: 10_000, eventEpochMs: EPOCH }),
      event(2, "tts_synth_request", { phase: "start", deviceMonoMs: 10_100, eventEpochMs: EPOCH + 100 }),
      event(3, "tts_synth_ok", { phase: "end", deviceMonoMs: 10_350, eventEpochMs: EPOCH + 350, durationMs: 250 }),
    ];
    const model = buildWaterfall(events, "wake");
    const synth = model.spans.find((span) => span.stage === "tts_synth_request");
    expect(synth?.startMs).toBe(100);
    expect(synth?.endMs).toBe(350);
    expect(synth?.lane).toBe(5);
    expect(model.spans.some((span) => span.stage === "tts_synth_ok")).toBe(false);
  });

  it("marks truncated, late and clipped spans", () => {
    const events: TurnEventV2[] = [
      event(1, "vad", {
        phase: "end",
        deviceMonoMs: 10_000,
        eventEpochMs: EPOCH,
        receivedMs: EPOCH + 1_000,
      }),
      event(2, "tts_play_start", {
        phase: "start",
        spanId: "open-span",
        deviceMonoMs: 10_100,
        eventEpochMs: EPOCH + 100,
        receivedMs: EPOCH + 1_100,
      }),
      event(3, "local_nlu", {
        deviceMonoMs: 10_200,
        eventEpochMs: EPOCH + 200,
        receivedMs: EPOCH + 2_500,
      }),
      event(4, "tts_play_end", {
        phase: "end",
        spanId: "closed-span",
        deviceMonoMs: 10_300,
        eventEpochMs: EPOCH + 300,
        receivedMs: EPOCH + 1_200,
      }),
      event(5, "first_feedback", {
        deviceMonoMs: 10_350,
        eventEpochMs: EPOCH + 350,
        receivedMs: EPOCH + 1_250,
      }),
      event(6, "llm", {
        deviceMonoMs: 10_100,
        eventEpochMs: EPOCH + 100,
        spanId: "inverted",
        phase: "start",
        receivedMs: EPOCH + 1_200,
      }),
      event(7, "llm_phase", {
        deviceMonoMs: 10_050,
        eventEpochMs: EPOCH + 50,
        spanId: "inverted",
        phase: "end",
        receivedMs: EPOCH + 1_200,
      }),
    ];
    const model = buildWaterfall(events, "wake");
    const open = model.spans.find((span) => span.stage === "tts_play_start");
    expect(open?.flags.truncated).toBe(true);
    expect(open?.endMs).toBe(open?.startMs);
    expect(open?.point).toBe(true);

    const late = model.spans.find((span) => span.stage === "local_nlu");
    expect(late?.flags.late).toBe(true);
    expect(model.receiptSpreadMs).toBe(1_500);
    expect(model.spans.find((span) => span.stage === "vad")?.flags.late).toBe(false);

    const inverted = model.spans.find((span) => span.spanId === "inverted");
    expect(inverted?.flags.clipped).toBe(true);
    expect(inverted?.durationMs).toBe(0);
  });
});

describe("raw event ordering", () => {
  const events: TurnEventV2[] = [
    { id: 10, eventUid: "c", stage: "cloud_asr", eventEpochMs: 300, deviceMonoMs: null, receivedMs: 500 },
    { id: 3, eventUid: "b", stage: "local_nlu", eventEpochMs: 200, deviceMonoMs: 2_200, receivedMs: 300 },
    { id: 7, eventUid: "a", stage: "vad", eventEpochMs: 100, deviceMonoMs: 2_100, receivedMs: 400 },
  ];
  it("sorts by received order, monotonic order (nulls last) and server insertion order", () => {
    expect(sortRawEvents(events, "received").map((item) => item.eventUid)).toEqual(["b", "a", "c"]);
    expect(sortRawEvents(events, "mono").map((item) => item.eventUid)).toEqual(["a", "b", "c"]);
    expect(sortRawEvents(events, "server").map((item) => item.eventUid)).toEqual(["b", "a", "c"]);
    expect(events.map((item) => item.eventUid)).toEqual(["c", "b", "a"]);
  });
});
