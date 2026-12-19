import { STAGE_BY_ID, stageLabel, stageLane } from "../generated/schemaV2";
import type { TurnEventV2 } from "./api";

export type RawSortMode = "received" | "mono" | "server";

export interface WaterfallFlags {
  /** Span has no explicit end (still open / trace cut off), or payload marks truncated data. */
  truncated: boolean;
  /** An event in this span arrived more than 500 ms after the first event of the turn. */
  late: boolean;
  /** The computed end was before the start and had to be clipped, or payload marks clipped data. */
  clipped: boolean;
}

export interface WaterfallSpan {
  id: string;
  spanId: string | null;
  label: string;
  stage: string;
  lane: number;
  startMs: number;
  endMs: number;
  durationMs: number;
  point: boolean;
  clock: "mono" | "epoch" | "mixed";
  flags: WaterfallFlags;
  events: TurnEventV2[];
  hasMono: boolean;
}

export interface WaterfallAnchor {
  monoMs: number | null;
  epochMs: number | null;
  source: "vad_end" | "utterance_start" | "first_mono" | "epoch_fallback" | "none";
}

export interface WaterfallModel {
  anchor: WaterfallAnchor;
  /** "mono" when at least one deviceMonoMs anchor was found; otherwise epoch-only alignment. */
  baseline: "mono" | "epoch";
  spans: WaterfallSpan[];
  undatedCount: number;
  /** Turn-level receipt spread (max - min receivedMs); drives late-event marking. */
  receiptSpreadMs: number | null;
}

export interface WaterfallAxis {
  minMs: number;
  maxMs: number;
  spanMs: number;
  ticks: number[];
  zeroPct: number;
}

const LATE_RECEIPT_MS = 500;

const FAMILY_ENDS: Readonly<Record<string, readonly string[]>> = {
  vad_start: ["vad_end", "vad"],
  tts_synth_request: ["tts_synth_ok", "tts_synth_failed"],
  tts_play_start: ["tts_play_end", "tts_play_interrupted", "tts_play"],
};

function num(value: unknown): number | null {
  if (typeof value === "number" && Number.isFinite(value)) return value;
  if (typeof value === "string" && /^-?\d+(\.\d+)?$/.test(value.trim())) {
    const parsed = Number(value.trim());
    return Number.isFinite(parsed) ? parsed : null;
  }
  return null;
}

function record(value: unknown): Record<string, unknown> {
  return value && typeof value === "object" && !Array.isArray(value)
    ? (value as Record<string, unknown>)
    : {};
}

export function eventMono(event: TurnEventV2): number | null {
  return num(event.deviceMonoMs);
}

export function eventEpoch(event: TurnEventV2): number | null {
  return num(event.eventEpochMs);
}

function eventDuration(event: TurnEventV2): number | null {
  const top = num(event.durationMs);
  if (top != null) return top;
  const payload = record(event.payload);
  return num(payload.durationMs) ?? num(payload.duration_ms);
}

function phaseOf(event: TurnEventV2): string {
  return String(event.phase ?? "").toLowerCase();
}

function isStartEvent(event: TurnEventV2): boolean {
  const phase = phaseOf(event);
  const kind = STAGE_BY_ID[event.stage]?.kind;
  return phase === "start" || (phase !== "end" && kind === "span_start");
}

function isEndEvent(event: TurnEventV2): boolean {
  if (isStartEvent(event)) return false;
  return phaseOf(event) === "end" || STAGE_BY_ID[event.stage]?.kind === "span_end";
}

function isVadEnd(event: TurnEventV2): boolean {
  return event.stage === "vad_end" || (event.stage === "vad" && (phaseOf(event) === "end" || !event.phase));
}

function minBy<T>(items: T[], score: (item: T) => number | null): T | undefined {
  let best: T | undefined;
  let bestScore = Number.POSITIVE_INFINITY;
  for (const item of items) {
    const value = score(item);
    if (value != null && value < bestScore) {
      best = item;
      bestScore = value;
    }
  }
  return best;
}

function maxBy<T>(items: T[], score: (item: T) => number | null): T | undefined {
  let best: T | undefined;
  let bestScore = Number.NEGATIVE_INFINITY;
  for (const item of items) {
    const value = score(item);
    if (value != null && value > bestScore) {
      best = item;
      bestScore = value;
    }
  }
  return best;
}

/**
 * EoU anchor: text turns use the earliest utterance_start; voice turns use the last vad end.
 * Falls back to the earliest mono event and finally to eventEpochMs when mono is unavailable.
 */
export function findAnchor(events: TurnEventV2[], entryType?: string | null): WaterfallAnchor {
  const withMono = events.filter((event) => eventMono(event) != null);
  const isText = entryType === "text";
  if (withMono.length > 0) {
    const vadEnds = withMono.filter(isVadEnd);
    const utterances = withMono.filter((event) => event.stage === "utterance_start");
    let picked: TurnEventV2 | undefined;
    let source: WaterfallAnchor["source"] = "first_mono";
    if (isText) {
      picked = minBy(utterances, eventMono);
      if (picked) source = "utterance_start";
    } else {
      picked = maxBy(vadEnds, eventMono);
      if (picked) source = "vad_end";
      else {
        picked = minBy(utterances, eventMono);
        if (picked) source = "utterance_start";
      }
    }
    if (!picked) picked = minBy(withMono, eventMono);
    if (picked) {
      return { monoMs: eventMono(picked), epochMs: eventEpoch(picked), source };
    }
  }
  const withEpoch = events.filter((event) => eventEpoch(event) != null);
  if (withEpoch.length > 0) {
    let picked: TurnEventV2 | undefined;
    if (isText) {
      picked =
        minBy(withEpoch.filter((event) => event.stage === "utterance_start"), eventEpoch) ??
        minBy(withEpoch, eventEpoch);
    } else {
      picked =
        maxBy(withEpoch.filter(isVadEnd), eventEpoch) ??
        minBy(withEpoch.filter((event) => event.stage === "utterance_start"), eventEpoch) ??
        minBy(withEpoch, eventEpoch);
    }
    if (picked) {
      return { monoMs: null, epochMs: eventEpoch(picked), source: "epoch_fallback" };
    }
  }
  return { monoMs: null, epochMs: null, source: "none" };
}

interface Node {
  ev: TurnEventV2;
  rel: number;
  clock: "mono" | "epoch";
}

function keyOf(event: TurnEventV2, fallbackIndex: number): string {
  return event.eventUid ?? `id:${event.id ?? fallbackIndex}`;
}

function payloadTruncated(event: TurnEventV2): boolean {
  const payload = record(event.payload);
  if (payload.truncated === true || payload.traceTruncated === true || payload.truncatedReason != null) {
    return true;
  }
  return /truncat/i.test(event.stage);
}

function payloadClipped(event: TurnEventV2): boolean {
  const payload = record(event.payload);
  return payload.clipped === true || payload.clip === true;
}

function payloadExplicitLate(event: TurnEventV2): boolean {
  const payload = record(event.payload);
  return payload.late === true || payload.lateEvent === true;
}

function clockOf(nodes: Node[]): "mono" | "epoch" | "mixed" {
  const hasMono = nodes.some((node) => node.clock === "mono");
  const hasEpoch = nodes.some((node) => node.clock === "epoch");
  if (hasMono && hasEpoch) return "mixed";
  return hasMono ? "mono" : "epoch";
}

function flagsFor(
  nodes: Node[],
  options: { truncated: boolean; clipped: boolean; late: boolean },
): WaterfallFlags {
  return {
    truncated: options.truncated || nodes.some((node) => payloadTruncated(node.ev)),
    clipped: options.clipped || nodes.some((node) => payloadClipped(node.ev)),
    late: options.late || nodes.some((node) => payloadExplicitLate(node.ev)),
  };
}

function makeSpan(
  nodes: Node[],
  startMs: number,
  endMs: number,
  stageEvent: TurnEventV2,
  extra: { truncated: boolean; clipped: boolean; late: boolean; point: boolean; spanId?: string | null },
  index: number,
): WaterfallSpan {
  const hasMono = nodes.some((node) => eventMono(node.ev) != null);
  const spanId = extra.spanId ?? nodes[0]?.ev.spanId ?? stageEvent.spanId ?? null;
  return {
    id: spanId ? `span:${spanId}:${keyOf(stageEvent, index)}` : `event:${keyOf(stageEvent, index)}`,
    spanId,
    label: stageLabel(stageEvent.stage),
    stage: stageEvent.stage,
    lane: stageLane(stageEvent.stage),
    startMs,
    endMs,
    durationMs: Math.max(0, endMs - startMs),
    point: extra.point,
    clock: clockOf(nodes),
    flags: flagsFor(nodes, extra),
    events: nodes.map((node) => node.ev),
    hasMono,
  };
}

function spanFromPair(start: Node, end: Node, late: (node: Node) => boolean, index: number): WaterfallSpan {
  let startMs = start.rel;
  let endMs = end.rel;
  let clipped = false;
  if (endMs < startMs) {
    clipped = true;
    endMs = startMs;
  } else if (endMs === startMs) {
    const duration = eventDuration(end.ev) ?? eventDuration(start.ev);
    if (duration != null && duration > 0) startMs = endMs - duration;
  }
  const isPoint = endMs === startMs;
  return makeSpan(
    [start, end],
    startMs,
    endMs,
    start.ev,
    {
      truncated: false,
      clipped,
      late: late(start) || late(end),
      point: isPoint,
      spanId: start.ev.spanId ?? end.ev.spanId ?? null,
    },
    index,
  );
}

function spanFromStartOnly(start: Node, late: (node: Node) => boolean, index: number): WaterfallSpan {
  const duration = eventDuration(start.ev);
  const safeDuration = duration != null && duration > 0 ? duration : 0;
  return makeSpan(
    [start],
    start.rel,
    start.rel + safeDuration,
    start.ev,
    {
      truncated: true,
      clipped: duration != null && duration < 0,
      late: late(start),
      point: safeDuration === 0,
      spanId: start.ev.spanId ?? null,
    },
    index,
  );
}

/** A lone event: a completed duration-bearing event is back-dated from its emission time. */
function spanFromLone(node: Node, late: (node: Node) => boolean, index: number): WaterfallSpan {
  const duration = eventDuration(node.ev);
  if (duration != null && duration > 0) {
    return makeSpan(
      [node],
      node.rel - duration,
      node.rel,
      node.ev,
      { truncated: false, clipped: false, late: late(node), point: false, spanId: node.ev.spanId ?? null },
      index,
    );
  }
  return makeSpan(
    [node],
    node.rel,
    node.rel,
    node.ev,
    {
      truncated: false,
      clipped: duration != null && duration < 0,
      late: late(node),
      point: true,
      spanId: node.ev.spanId ?? null,
    },
    index,
  );
}

/**
 * Converts raw events into real spans relative to EoU (0 ms).
 * - explicit start/end pairs sharing a spanId (or a well-known stage family) become one bar;
 * - durationMs on a lone event becomes a bar ending at that event's timestamp;
 * - remaining events become point markers.
 */
export function buildWaterfall(events: TurnEventV2[], entryType?: string | null): WaterfallModel {
  const anchor = findAnchor(events, entryType);
  const baseline: "mono" | "epoch" = anchor.monoMs != null ? "mono" : "epoch";
  const received = events
    .map((event) => num(event.receivedMs))
    .filter((value): value is number => value != null);
  const minReceived = received.length > 0 ? Math.min(...received) : null;
  const maxReceived = received.length > 0 ? Math.max(...received) : null;
  const receiptSpreadMs = minReceived != null && maxReceived != null ? maxReceived - minReceived : null;
  const late = (node: Node): boolean => {
    const receivedMs = num(node.ev.receivedMs);
    return (
      receivedMs != null &&
      minReceived != null &&
      receiptSpreadMs != null &&
      receiptSpreadMs > LATE_RECEIPT_MS &&
      receivedMs - minReceived > LATE_RECEIPT_MS
    );
  };

  const nodes: Node[] = [];
  let undatedCount = 0;
  for (const ev of events) {
    if (anchor.monoMs != null) {
      const mono = eventMono(ev);
      if (mono != null) {
        nodes.push({ ev, rel: mono - anchor.monoMs, clock: "mono" });
        continue;
      }
    }
    const epoch = eventEpoch(ev);
    if (epoch != null && anchor.epochMs != null) {
      nodes.push({ ev, rel: epoch - anchor.epochMs, clock: "epoch" });
      continue;
    }
    undatedCount += 1;
  }

  const bySpan = new Map<string, Node[]>();
  const singles: Node[] = [];
  for (const node of nodes) {
    const spanId = node.ev.spanId;
    if (spanId) {
      const group = bySpan.get(spanId) ?? [];
      group.push(node);
      bySpan.set(spanId, group);
    } else singles.push(node);
  }

  const spans: WaterfallSpan[] = [];
  let index = 0;
  const nextIndex = () => ++index;
  const byTimeThenId = (a: Node, b: Node) => a.rel - b.rel || (a.ev.id ?? 0) - (b.ev.id ?? 0);

  const consumeGroup = (group: Node[]) => {
    if (group.length === 1 && !isStartEvent(group[0].ev) && !isEndEvent(group[0].ev)) {
      spans.push(spanFromLone(group[0], late, nextIndex()));
      return;
    }
    const starts = group.filter((node) => isStartEvent(node.ev)).sort(byTimeThenId);
    const ends = group.filter((node) => isEndEvent(node.ev)).sort(byTimeThenId);
    const points = group.filter((node) => !isStartEvent(node.ev) && !isEndEvent(node.ev));
    if (starts.length === 0 && ends.length === 0) {
      for (const node of points) spans.push(spanFromLone(node, late, nextIndex()));
      return;
    }
    const usedEnds = new Set<Node>();
    for (const start of starts) {
      const end =
        ends.find((candidate) => !usedEnds.has(candidate) && candidate.rel >= start.rel) ??
        ends.find((candidate) => !usedEnds.has(candidate));
      if (end) {
        usedEnds.add(end);
        spans.push(spanFromPair(start, end, late, nextIndex()));
      } else {
        spans.push(spanFromStartOnly(start, late, nextIndex()));
      }
    }
    for (const end of ends) {
      if (!usedEnds.has(end)) spans.push(spanFromLone(end, late, nextIndex()));
    }
    for (const point of points) spans.push(spanFromLone(point, late, nextIndex()));
  };

  for (const group of bySpan.values()) consumeGroup(group);

  // Singles: pair well-known stage families, then render each remaining single independently.
  const usedSingles = new Set<Node>();
  const familyStarts = singles
    .filter((node) => node.ev.stage in FAMILY_ENDS && isStartEvent(node.ev))
    .sort(byTimeThenId);
  for (const start of familyStarts) {
    const allowed = FAMILY_ENDS[start.ev.stage] ?? [];
    const end = singles
      .filter(
        (node) =>
          !usedSingles.has(node) &&
          node !== start &&
          allowed.includes(node.ev.stage) &&
          (isEndEvent(node.ev) || node.ev.stage === "vad" || node.ev.stage === "tts_play"),
      )
      .sort(byTimeThenId)
      .find((node) => node.rel >= start.rel);
    usedSingles.add(start);
    if (end) {
      usedSingles.add(end);
      spans.push(spanFromPair(start, end, late, nextIndex()));
    } else {
      spans.push(spanFromStartOnly(start, late, nextIndex()));
    }
  }
  for (const node of singles) {
    if (!usedSingles.has(node)) spans.push(spanFromLone(node, late, nextIndex()));
  }

  return { anchor, baseline, spans, undatedCount, receiptSpreadMs };
}

export function niceStep(rawStep: number): number {
  if (!Number.isFinite(rawStep) || rawStep <= 0) return 1;
  const power = 10 ** Math.floor(Math.log10(rawStep));
  const fraction = rawStep / power;
  const nice = fraction <= 1 ? 1 : fraction <= 2 ? 2 : fraction <= 5 ? 5 : 10;
  return nice * power;
}

/** Time axis always contains 0 ms (EoU) and covers every span start/end. */
export function buildWaterfallAxis(spans: WaterfallSpan[]): WaterfallAxis {
  let minMs = Math.min(0, ...spans.map((span) => span.startMs));
  let maxMs = Math.max(0, ...spans.map((span) => span.endMs));
  if (!Number.isFinite(minMs)) minMs = 0;
  if (!Number.isFinite(maxMs)) maxMs = 0;
  if (maxMs <= minMs) maxMs = minMs + 1000;
  const span = maxMs - minMs;
  const pad = Math.max(50, span * 0.05);
  if (minMs < 0) minMs -= pad;
  maxMs += pad;
  const step = niceStep((maxMs - minMs) / 6);
  const ticks: number[] = [];
  const first = Math.ceil(minMs / step) * step;
  for (let value = first; value <= maxMs + step * 1e-6; value += step) {
    ticks.push(Math.round(value));
  }
  if (!ticks.includes(0) && minMs <= 0 && maxMs >= 0) ticks.push(0);
  ticks.sort((a, b) => a - b);
  const uniqueTicks = ticks.filter((value, position) => position === 0 || value !== ticks[position - 1]);
  const total = maxMs - minMs;
  return {
    minMs,
    maxMs,
    spanMs: total,
    ticks: uniqueTicks,
    zeroPct: ((0 - minMs) / total) * 100,
  };
}

export function pctOf(value: number, axis: WaterfallAxis): number {
  if (axis.spanMs <= 0) return 0;
  return Math.max(0, Math.min(100, ((value - axis.minMs) / axis.spanMs) * 100));
}

export function sortRawEvents(events: TurnEventV2[], mode: RawSortMode): TurnEventV2[] {
  const copy = [...events];
  const idKey = (event: TurnEventV2) => event.id ?? 0;
  if (mode === "received") {
    copy.sort((a, b) => {
      const ar = num(a.receivedMs) ?? Number.MAX_SAFE_INTEGER;
      const br = num(b.receivedMs) ?? Number.MAX_SAFE_INTEGER;
      return ar - br || idKey(a) - idKey(b);
    });
  } else if (mode === "mono") {
    copy.sort((a, b) => {
      const am = eventMono(a);
      const bm = eventMono(b);
      if (am == null && bm != null) return 1;
      if (am != null && bm == null) return -1;
      if (am != null && bm != null && am !== bm) return am - bm;
      const ae = eventEpoch(a) ?? Number.MAX_SAFE_INTEGER;
      const be = eventEpoch(b) ?? Number.MAX_SAFE_INTEGER;
      return ae - be || idKey(a) - idKey(b);
    });
  } else {
    copy.sort((a, b) => idKey(a) - idKey(b));
  }
  return copy;
}

export const RAW_SORT_OPTIONS: ReadonlyArray<{ key: RawSortMode; label: string }> = [
  { key: "received", label: "接收序" },
  { key: "mono", label: "单调序" },
  { key: "server", label: "服务端序" },
];
