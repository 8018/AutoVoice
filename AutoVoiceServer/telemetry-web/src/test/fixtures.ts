import type {
  CompareResponse,
  LatencyStat,
  NavigationResponse,
  OverviewResponse,
  TrendBucket,
  TrendsResponse,
  TurnDetailResponse,
  TurnEventV2,
  TurnSummary,
  TurnsResponse,
} from "../lib/api";

export const BASE_NOW = 1_800_000_000_000;
export const WINDOW = { from: BASE_NOW - 24 * 60 * 60 * 1000, to: BASE_NOW };

function pool(count: number, p50: number, p95: number, p99: number): LatencyStat {
  return { count, p50Ms: p50, p95Ms: p95, p99Ms: p99, invalidCount: 0 };
}

export function makeOverview(): OverviewResponse {
  return {
    from: WINDOW.from,
    to: WINDOW.to,
    asOfMs: BASE_NOW - 1_000,
    metricVersion: "v2",
    totalTurns: 120,
    abnormalTurns: 6,
    abnormalRate: 0.05,
    missingTerminalTurns: 2,
    failureBreakdown: { arbiter: 1, execution: 2, playback: 2, timeout: 1 },
    latency: {
      ttfr: { ...pool(100, 280, 640, 900), invalidCount: 2 },
      ttfa: { ...pool(80, 450, 980, 1300), invalidCount: 1 },
      localNluMs: pool(90, 100, 250, 300),
      cloudAsrMs: pool(95, 300, 610, 720),
      llmTotalMs: pool(85, 500, 1300, 1600),
      llmTtftMs: pool(80, 120, 300, 400),
      arbiterWaitMs: pool(110, 310, 800, 950),
      ttsSynthMs: pool(70, 190, 480, 600),
      ttsStartupMs: pool(80, 80, 150, 200),
    },
    routes: {
      cloud_won: 80,
      local_priority: 30,
      local_fallback_timeout: 5,
      local_fallback_offline: 2,
      both_failed: 1,
      absent: 2,
    },
    cloudRoutes: {
      llm: 70,
      "nlu-traditional": 20,
      skill: 8,
      safety: 2,
      multiple: 3,
      other: 1,
      absent: 16,
    },
    cache: { hit: 60, miss: 40, mixed: 5, absent: 15, hitRate: 0.6 },
    bargeIn: { none: 110, user_barge_in: 8, system_preempted: 2 },
    entryTypes: { wake: 70, button: 20, followup: 10, text: 18, realtime: 2, unknown: 0 },
    flavors: { open: 70, iflytek: 50, unknown: 0 },
    domains: {
      vehicle: { total: 60, abnormal: 2, successRate: 0.9667, ttfrP95Ms: 520, ttfaP95Ms: 900 },
      navigation: { total: 30, abnormal: 2, successRate: 0.9333, ttfrP95Ms: 1100, ttfaP95Ms: 1500 },
      news: { total: 10, abnormal: 0, successRate: 1, ttfrP95Ms: 300, ttfaP95Ms: 500 },
    },
    dataQuality: {
      missingEndTurns: 2,
      badPayloadTurns: 1,
      lateEventTurns: 3,
      clockSkewP50Ms: 12,
      clockSkewP95Ms: 40,
    },
    completeness: { receivedTurns: 120, seqDelta: 119, droppedJson: 2, droppedAudio: 1, rate: 0.99 },
    availableFilters: {
      devices: ["car-mi14-01", "car-phone-02"],
      versions: ["1.5.0", "1.4.2"],
      flavors: ["open", "iflytek"],
    },
    comparison: {
      previousTotalTurns: 108,
      previousAbnormalTurns: 7,
      previousAbnormalRate: 0.0648,
      abnormalRateDelta: -0.0148,
      currentTtfrP95Ms: 640,
      previousTtfrP95Ms: 700,
      currentTtfaP95Ms: 980,
      previousTtfaP95Ms: 1020,
    },
  };
}

export function makeBucket(bucketStartMs: number, index: number): TrendBucket {
  const totalTurns = 10 + index * 2;
  const abnormalTurns = index % 3 === 0 ? 1 : 0;
  return {
    bucketStartMs,
    totalTurns,
    abnormalTurns,
    abnormalRate: totalTurns > 0 ? abnormalTurns / totalTurns : null,
    ttfrCount: totalTurns,
    ttfrP50Ms: 280 + index * 10,
    ttfrP95Ms: 620 + index * 25,
    ttfaCount: Math.max(1, totalTurns - 2),
    ttfaP50Ms: 440 + index * 15,
    ttfaP95Ms: 920 + index * 35,
    failArbiter: 0,
    failExecution: 0,
    failPlayback: abnormalTurns,
    failTimeout: 0,
    routeCloudWon: totalTurns - 2,
    routeLocalPriority: 2,
    routeFallback: 0,
    missingEnd: 0,
    lateEventTurns: 0,
    badPayloadTurns: 0,
  };
}

export function makeTrends(): TrendsResponse {
  const span = WINDOW.to - WINDOW.from;
  const bucketMs = 60 * 60 * 1000;
  const first = WINDOW.from;
  const bucketCount = Math.floor(span / bucketMs);
  return {
    from: WINDOW.from,
    to: WINDOW.to,
    granularity: "1h",
    asOfMs: BASE_NOW - 1_000,
    buckets: Array.from({ length: bucketCount }, (_, index) =>
      makeBucket(first + index * bucketMs, index),
    ),
  };
}

export function makeTurn(turnId: string, overrides: Partial<TurnSummary> = {}): TurnSummary {
  return {
    turnId,
    sessionId: "session-1",
    deviceId: "car-mi14-01",
    deviceModel: "Xiaomi 14",
    appFlavor: "open",
    appVersion: "1.5.0",
    configVersion: "cfg-1",
    entryType: "wake",
    domain: "vehicle",
    operationId: "climate.set",
    startEpochMs: BASE_NOW - 5 * 60_000,
    endEpochMs: BASE_NOW - 4 * 60_000,
    bucket5m: 0,
    arbiterState: "routed",
    executionState: "applied",
    playbackState: "completed",
    primaryFailure: "none",
    finalRoute: "cloud_won",
    cloudRoute: "llm",
    ttsCacheState: "hit",
    bargeInType: "none",
    ttfrMs: 420,
    ttfaMs: 590,
    localNluMs: 110,
    cloudAsrMs: 340,
    llmTotalMs: 780,
    llmTtftMs: 180,
    arbiterWaitMs: 410,
    ttsSynthMs: null,
    ttsStartupMs: 170,
    latencyState: "valid",
    hasLateEvent: false,
    hasBadPayload: false,
    hasConflict: false,
    clockSkewMs: 12,
    asrCloud: null,
    asrLocal: null,
    audioPath: null,
    revision: 2,
    createdMs: BASE_NOW - 5 * 60_000,
    updatedMs: BASE_NOW - 4 * 60_000,
    ...overrides,
  };
}

let eventSequence = 1;

export function makeEvent(stage: string, overrides: Partial<TurnEventV2> = {}): TurnEventV2 {
  const id = overrides.id ?? eventSequence++;
  return {
    id,
    eventUid: `event-${id}`,
    turnId: "turn-1",
    sessionId: "session-1",
    deviceId: "car-mi14-01",
    spanId: null,
    parentSpanId: null,
    emitter: "client",
    stage,
    phase: "point",
    eventEpochMs: BASE_NOW - 30_000 + id * 100,
    deviceMonoMs: 10_000 + id * 100,
    durationMs: null,
    level: "info",
    result: null,
    reason: null,
    domain: "vehicle",
    operationId: null,
    payload: {},
    receivedMs: BASE_NOW - 29_000 + id * 100,
    ...overrides,
  };
}

/** A voice turn with VAD (negative start), local NLU, epoch-fallback cloud ASR and a paired TTS span. */
export function makeDetailEvents(): TurnEventV2[] {
  const epoch = BASE_NOW - 60_000;
  return [
    makeEvent("vad", {
      id: 1,
      phase: "end",
      eventEpochMs: epoch,
      deviceMonoMs: 10_000,
      durationMs: 1_400,
      payload: { note: "vad-payload-完整-123", bytes: 46080, maxProb: 0.96 },
      receivedMs: epoch + 100,
    }),
    makeEvent("local_nlu", {
      id: 2,
      phase: "point",
      eventEpochMs: epoch + 80,
      deviceMonoMs: 10_080,
      durationMs: 80,
      payload: { intent: "vehicle.window.open", confidence: 0.97 },
      receivedMs: epoch + 100,
    }),
    makeEvent("cloud_asr", {
      id: 3,
      emitter: "server",
      phase: "point",
      eventEpochMs: epoch + 600,
      deviceMonoMs: null,
      durationMs: 300,
      payload: { text: "[redacted]", language: "zh-CN" },
      receivedMs: epoch + 650,
    }),
    makeEvent("tts_play_start", {
      id: 4,
      phase: "start",
      spanId: "sp-play",
      eventEpochMs: epoch + 600,
      deviceMonoMs: 10_600,
      payload: { cacheHit: true, text: "已为你打开车窗" },
      receivedMs: epoch + 650,
    }),
    makeEvent("tts_play_end", {
      id: 5,
      phase: "end",
      spanId: "sp-play",
      eventEpochMs: epoch + 1_500,
      deviceMonoMs: 11_500,
      result: "completed",
      payload: { event: "completed", playedMs: 900 },
      receivedMs: epoch + 1_550,
    }),
  ];
}

export function makeDetail(): TurnDetailResponse {
  const fact = makeTurn("turn-1", {
    asrCloud: "[redacted]",
    asrLocal: "[redacted]",
    audioPath: "turn-1.wav",
  });
  return {
    fact,
    events: makeDetailEvents(),
    domainOperations: [
      {
        operationUid: "op-1",
        turnId: "turn-1",
        domain: "vehicle",
        operationName: "window.open",
        outcome: "applied",
        durationMs: 45,
        finishedEpochMs: BASE_NOW - 4 * 60_000,
      },
    ],
  };
}

export function makeTurnsResponse(): TurnsResponse {
  return {
    items: [
      makeTurn("turn-1"),
      makeTurn("turn-2", {
        startEpochMs: BASE_NOW - 10 * 60_000,
        primaryFailure: "playback",
        playbackState: "failed",
        finalRoute: "cloud_won",
        ttfrMs: 820,
        ttfaMs: 1_100,
        operationId: "navigation.plan",
        domain: "navigation",
        appFlavor: "iflytek",
        hasLateEvent: true,
      }),
    ],
    total: 2,
    nextCursor: "cursor-page-2",
  };
}

export function makeNavigation(): NavigationResponse {
  const zeroOutcomes = () => ({
    succeeded: 0,
    accepted: 0,
    unknown: 0,
    unsupported: 0,
    missing_location: 0,
    failed: 0,
    timeout: 0,
    cancelled: 0,
    no_results: 0,
    rejected: 0,
    handed_off: 0,
  });
  return {
    from: WINDOW.from,
    to: WINDOW.to,
    operations: [
      {
        operation: "plan",
        total: 3,
        successRate: 0.6667,
        outcomes: { ...zeroOutcomes(), succeeded: 2, failed: 1 },
        failureCount: 1,
        timeoutCount: 0,
        rateLimitedCount: 0,
        p50Ms: 210,
        p95Ms: 400,
        sampleTurnIds: ["turn-fail"],
        sampleOperationUids: ["op-fail"],
        samples: [
          {
            operationUid: "op-fail",
            turnId: "turn-fail",
            outcome: "failed",
            durationMs: 300,
            finishedEpochMs: BASE_NOW - 1000,
          },
        ],
      },
      {
        operation: "search",
        total: 2,
        successRate: 0,
        outcomes: { ...zeroOutcomes(), timeout: 1, failed: 1 },
        failureCount: 1,
        timeoutCount: 1,
        rateLimitedCount: 1,
        p50Ms: 500,
        p95Ms: 900,
        sampleTurnIds: ["turn-timeout", "turn-fail"],
        sampleOperationUids: ["op-timeout", "op-fail"],
        samples: [
          {
            operationUid: "op-timeout",
            turnId: "turn-timeout",
            outcome: "timeout",
            durationMs: 900,
            finishedEpochMs: BASE_NOW - 900,
          },
          {
            operationUid: "op-fail",
            turnId: "turn-fail",
            outcome: "failed",
            durationMs: 300,
            finishedEpochMs: BASE_NOW - 1000,
          },
        ],
      },
    ],
    handshakes: { navigation_proposal_v1: 3, legacy: 2, declined: 1 },
  };
}

export function makeCompare(): CompareResponse {
  return {
    from: WINDOW.from,
    to: WINDOW.to,
    left: {
      spec: "flavor:open",
      n: 120,
      metrics: {
        totalTurns: 120,
        abnormalTurns: 6,
        abnormalRate: 0.05,
        ttfrN: 100,
        ttfrP50Ms: 280,
        ttfrP95Ms: 640,
        ttfaN: 80,
        ttfaP50Ms: 450,
        ttfaP95Ms: 980,
        localDirectRate: 0.25,
        cacheHitRate: 0.6,
      },
    },
    right: {
      spec: "flavor:iflytek",
      n: 18,
      metrics: {
        totalTurns: 18,
        abnormalTurns: 2,
        abnormalRate: 0.1111,
        ttfrN: 15,
        ttfrP50Ms: 310,
        ttfrP95Ms: 700,
        ttfaN: 12,
        ttfaP50Ms: 500,
        ttfaP95Ms: 1020,
        localDirectRate: 0.1,
        cacheHitRate: 0.4,
      },
    },
    rows: [
      { key: "abnormalRate", label: "明确异常率", left: 0.05, right: 0.1111, delta: -0.0611, leftN: 120, rightN: 18 },
      { key: "ttfrP50Ms", label: "TTFR P50", left: 280, right: 310, delta: -30, leftN: 100, rightN: 15 },
      { key: "ttfrP95Ms", label: "TTFR P95", left: 640, right: 700, delta: -60, leftN: 100, rightN: 15 },
      { key: "ttfaP50Ms", label: "TTFA P50", left: 450, right: 500, delta: -50, leftN: 80, rightN: 12 },
      { key: "ttfaP95Ms", label: "TTFA P95", left: 980, right: 1020, delta: -40, leftN: 80, rightN: 12 },
      { key: "localDirectRate", label: "本地直出率", left: 0.25, right: 0.1, delta: 0.15, leftN: 120, rightN: 18 },
      { key: "cacheHitRate", label: "缓存命中率", left: 0.6, right: 0.4, delta: 0.2, leftN: 120, rightN: 18 },
    ],
    comparability: {
      comparable: false,
      warnings: ["右侧样本 n=18 < 20（小样本）", "样本分层不可比，仅供描述性参考"],
      leftDistribution: { entry: { wake: 100, text: 20 }, device: { "car-mi14-01": 120 } },
      rightDistribution: { entry: { wake: 18 }, device: { "car-mi14-01": 18 } },
    },
  };
}
