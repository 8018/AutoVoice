import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { isDeepStrictEqual } from "node:util";
import Ajv2020 from "ajv/dist/2020.js";
import addFormats from "ajv-formats";

const root = path.dirname(fileURLToPath(import.meta.url));
const readJson = (file) => JSON.parse(fs.readFileSync(path.join(root, file), "utf8"));

const ajv = new Ajv2020({ allErrors: true, strict: false });
addFormats(ajv);
ajv.addSchema(readJson("contracts/intent.schema.json"));
ajv.addSchema(readJson("contracts/business-dialogue.schema.json"));
const gatewayCheck = ajv.compile(readJson("contracts/gateway-messages.schema.json"));

const travelSlotsCheck = ajv.compile(readJson("contracts/operations.json").operations
  .find((entry) => entry.operationId === "travel.plan_guide").slotsSchema);

export const REQUIRED_SCENARIOS = Object.freeze([
  "hello-ready",
  "text-request",
  "retry-text",
  "retry-voice",
  "audio-start-end",
  "travel-start",
  "news-start",
  "cancel-turn",
  "terminal-text-superseded",
  "terminal-voice-cancelled",
  "terminal-unnegotiated",
  "navigation-proposal",
  "error-unsupported-text",
]);

export const NORMALIZED_SESSION_ID = "session-1";
export const NORMALIZED_RESUME_TOKEN = "0".repeat(64);
export const NORMALIZED_CLOCK = 1700000000000;

export function gatewaySchemaErrors(frame) {
  if (!gatewayCheck(frame)) return [ajv.errorsText(gatewayCheck.errors, { separator: " | " })];
  const intent = frame.payload?.intent;
  if (intent?.domain === "travel" && intent.intent === "plan_guide" && !travelSlotsCheck(intent.slots)) {
    return [ajv.errorsText(travelSlotsCheck.errors, { separator: " | " })];
  }
  return [];
}

export function readTranscripts(dir) {
  const transcripts = {};
  for (const name of fs.readdirSync(dir).filter((entry) => entry.endsWith(".json")).sort()) {
    const scenario = name.slice(0, -".json".length);
    const transcript = JSON.parse(fs.readFileSync(path.join(dir, name), "utf8"));
    if (transcript.scenario !== scenario) {
      throw new Error(`${name}: scenario field ${JSON.stringify(transcript.scenario)} does not match file name`);
    }
    transcripts[scenario] = transcript;
  }
  return transcripts;
}

function same(actual, expected) {
  return isDeepStrictEqual(actual, expected);
}

function expectPayload(push, frame, expected, label) {
  if (!frame || typeof frame !== "object") {
    push(`${label}: frame missing`);
    return;
  }
  if (!same(frame.payload, expected)) {
    push(`${label}: payload ${JSON.stringify(frame.payload)} != expected ${JSON.stringify(expected)}`);
  }
}

function readyPayload(version, capabilities) {
  const payload = {
    sessionId: NORMALIZED_SESSION_ID,
    language: "zh-CN",
    resumeToken: NORMALIZED_RESUME_TOKEN,
    sessionState: "new",
    protocolVersion: version,
    serverTime: NORMALIZED_CLOCK,
  };
  if (capabilities) payload.capabilities = capabilities;
  return payload;
}

function decisionPayload(utteranceId) {
  return {
    arbiter: "cloud",
    route: "llm",
    reason: "llm_reply",
    utteranceId,
    timestampMs: NORMALIZED_CLOCK,
  };
}

function expectTypes(push, frames, expected) {
  const actual = frames.map((frame) => frame?.type);
  if (!same(actual, expected)) {
    push(`frame sequence ${JSON.stringify(actual)} != expected ${JSON.stringify(expected)}`);
  }
}

function expectFramePayloads(push, frames, expected, label) {
  if (frames.length !== expected.length) {
    push(`${label}: got ${frames.length} frames, expected ${expected.length}`);
    return;
  }
  expected.forEach((payload, index) => expectPayload(push, frames[index], payload, `${label}[${index}]`));
}

function checkSemantics(transcript, push) {
  const frames = transcript.frames;
  if (!Array.isArray(frames)) return;
  switch (transcript.scenario) {
    case "hello-ready":
      expectTypes(push, frames, ["ready"]);
      if (frames.length === 1) expectPayload(push, frames[0], readyPayload("1.1", ["text_recognition_v1"]), "ready");
      break;

    case "text-request":
      expectTypes(push, frames, ["ready", "decision", "reply"]);
      if (frames.length !== 3) break;
      expectPayload(push, frames[0], readyPayload("1.1", ["text_recognition_v1"]), "ready");
      expectPayload(push, frames[1], decisionPayload("utt-text-1"), "decision");
      expectPayload(push, frames[2], {
        kind: "text",
        text: "text reply ok",
        speakText: "text reply ok",
        segmentId: "seg-text-1",
        requestId: "req-text-1",
      }, "text reply");
      break;

    case "retry-text":
    case "retry-voice": {
      const text = transcript.scenario === "retry-text";
      const error = (segmentId) => ({
        sessionId: NORMALIZED_SESSION_ID, segmentId,
        ...(text ? { requestId: "retry", code: "DUPLICATE_REQUEST", message: "request already accepted" }
                 : { code: "DUPLICATE_TURN", message: "turn already completed" }),
      });
      expectTypes(push, frames, text
        ? ["ready", "pending", "error", "decision", "reply", "error"]
        : ["ready", "asr_turn_started", "asr_partial", "pending", "decision", "reply", "error"]);
      expectFramePayloads(push, frames, [
        readyPayload("1.1", ["text_recognition_v1"]),
        ...(text ? [] : [{ segmentId: "original" }, { segmentId: "original", text: "speech", isFinal: true }]),
        { segmentId: "original", text: "正在处理，请稍候" },
        ...(text ? [error("other")] : []),
        decisionPayload("retry"),
        { segmentId: "original", kind: "text", text: "once", speakText: "once",
          ...(text ? { requestId: "retry" } : { asrText: "speech" }) },
        error("original"),
      ], "retry before and after reply");
      break;
    }

    case "audio-start-end":
      expectTypes(push, frames, ["ready", "asr_turn_started", "asr_partial", "decision", "reply"]);
      if (frames.length !== 5) break;
      expectPayload(push, frames[0], readyPayload("1.1", ["text_recognition_v1"]), "ready");
      expectPayload(push, frames[1], { segmentId: "seg-audio-1" }, "asr_turn_started");
      expectPayload(push, frames[2], {
        segmentId: "seg-audio-1",
        text: "set temperature to 24",
        isFinal: true,
      }, "asr_partial");
      expectPayload(push, frames[3], decisionPayload("utt-audio-1"), "decision");
      expectPayload(push, frames[4], {
        asrText: "set temperature to 24",
        kind: "action",
        intent: {
          schemaVersion: "1.0",
          domain: "climate",
          intent: "set_temperature",
          slots: {},
          confidence: 0.95,
          source: "llm.deepseek",
        },
        speakText: "Setting temperature to 24",
        segmentId: "seg-audio-1",
        actionId: "action-1",
      }, "action reply");
      break;

    case "travel-start":
      expectTypes(push, frames, [
        "ready", "decision", "reply",
        "document_stream", "document_stream", "document_stream",
      ]);
      if (frames.length !== 6) break;
      expectPayload(push, frames[0], readyPayload("1.1"), "ready");
      expectPayload(push, frames[1], decisionPayload("utt-travel-1"), "decision");
      expectPayload(push, frames[2], {
        asrText: "plan a trip",
        kind: "action",
        intent: {
          schemaVersion: "1.0",
          domain: "travel",
          intent: "plan_guide",
          slots: {
            city: { type: "string", value: "杭州" },
            days: { type: "number", value: 2 },
          },
          confidence: 1.0,
          source: "llm.plan_travel",
        },
        speakText: "Generating your travel guide",
        segmentId: "seg-travel-1",
        actionId: "action-1",
      }, "travel reply");
      expectPayload(push, frames[3], {
        segmentId: "seg-travel-1",
        utteranceId: "utt-travel-1",
        format: "text/markdown",
        operation: "start",
        text: "",
      }, "document_stream[start]");
      expectPayload(push, frames[4], {
        segmentId: "seg-travel-1",
        utteranceId: "utt-travel-1",
        format: "text/markdown",
        operation: "delta",
        text: "# Hangzhou guide",
        speakText: "Hangzhou guide",
      }, "document_stream[delta]");
      expectPayload(push, frames[5], {
        segmentId: "seg-travel-1",
        utteranceId: "utt-travel-1",
        format: "text/markdown",
        operation: "complete",
        text: "",
      }, "document_stream[complete]");
      break;

    case "news-start":
      expectTypes(push, frames, [
        "ready", "decision", "reply",
        "news_stream", "news_stream", "news_stream",
      ]);
      if (frames.length !== 6) break;
      expectPayload(push, frames[0], readyPayload("1.1", ["news_stream_v1", "markdown_reply"]), "ready");
      expectPayload(push, frames[1], decisionPayload("utt-news-1"), "decision");
      expectPayload(push, frames[2], {
        asrText: "news briefing",
        kind: "action",
        intent: {
          schemaVersion: "1.0",
          domain: "news",
          intent: "read_briefing",
          slots: {},
          confidence: 1.0,
          source: "llm.news",
        },
        speakText: "Preparing news",
        segmentId: "seg-news-1",
        actionId: "action-1",
      }, "news reply");
      expectPayload(push, frames[3], {
        segmentId: "seg-news-1",
        utteranceId: "utt-news-1",
        seq: 0,
        operation: "start",
        text: "",
      }, "news_stream[start]");
      expectPayload(push, frames[4], {
        segmentId: "seg-news-1",
        utteranceId: "utt-news-1",
        seq: 1,
        operation: "delta",
        text: "**Hangzhou** news",
      }, "news_stream[delta]");
      expectPayload(push, frames[5], {
        segmentId: "seg-news-1",
        utteranceId: "utt-news-1",
        seq: 2,
        operation: "complete",
        text: "**Hangzhou** news",
        speakText: "Hangzhou news",
      }, "news_stream[complete]");
      break;

    case "terminal-text-superseded":
      expectTypes(push, frames, ["ready", "pending", "turn_terminal", "decision", "reply"]);
      expectFramePayloads(push, frames, [
        readyPayload("1.1", ["turn_terminal_v1", "text_recognition_v1"]),
        { segmentId: "seg-first", text: "正在处理，请稍候" },
        { requestId: "req-first", segmentId: "seg-first", utteranceId: "utt-first", reason: "SUPERSEDED" },
        decisionPayload("utt-next"),
        { kind: "text", requestId: "req-next", segmentId: "seg-next", text: "next reply", speakText: "next reply" },
      ], "text supersession");
      break;

    case "terminal-voice-cancelled":
      expectTypes(push, frames, ["ready", "turn_terminal", "decision", "reply"]);
      expectFramePayloads(push, frames, [
        readyPayload("1.1", ["turn_terminal_v1"]),
        { segmentId: "seg-cancel-old", utteranceId: "utt-cancel-old", reason: "CANCELLED" },
        decisionPayload("utt-after-cancel"),
        { kind: "text", segmentId: "seg-after-cancel", asrText: "second asr",
          text: "second turn reply", speakText: "second turn reply" },
      ], "voice cancellation");
      break;

    case "terminal-unnegotiated":
    case "cancel-turn":
      expectTypes(push, frames, ["ready", "decision", "reply"]);
      if (frames.length !== 3) break;
      expectPayload(push, frames[0], readyPayload("1.1"), "ready");
      expectPayload(push, frames[1], decisionPayload("utt-after-cancel"), "decision");
      expectPayload(push, frames[2], {
        asrText: "second asr",
        kind: "text",
        text: "second turn reply",
        speakText: "second turn reply",
        segmentId: "seg-after-cancel",
      }, "post-cancel reply");
      {
        const serialized = JSON.stringify(frames);
        for (const forbidden of ["seg-cancel-old", "utt-cancel-old", "LATE_REPLY_MUST_NOT_LEAK"]) {
          if (serialized.includes(forbidden)) push(`cancelled turn leaked ${forbidden}`);
        }
      }
      break;

    case "navigation-proposal":
      expectTypes(push, frames, ["ready", "asr_turn_started", "asr_partial", "decision", "reply"]);
      if (frames.length !== 5) break;
      expectPayload(push, frames[0], readyPayload("1.2", ["navigation_proposal_v1"]), "ready");
      expectPayload(push, frames[1], { segmentId: "seg-navigation-1" }, "asr_turn_started");
      expectPayload(push, frames[2], {
        segmentId: "seg-navigation-1",
        text: "navigate to west lake",
        isFinal: true,
      }, "asr_partial");
      expectPayload(push, frames[3], decisionPayload("utt-navigation-1"), "decision");
      expectPayload(push, frames[4], {
        kind: "navigation",
        segmentId: "seg-navigation-1",
        navigationProposal: {
          turnId: "turn-navigation-1",
          base: null,
          kind: "RESOLVED",
          purpose: "NAVIGATE",
          preferences: [],
          requirements: ["AVOID_HIGHWAYS"],
          queryRef: "query-1",
          stops: [
            {
              stopId: "stop-1",
              candidates: [
                {
                  id: "candidate-1",
                  name: "West Lake",
                  evidenceRef: "evidence-1",
                  point: { lat: 30.25, crs: "GCJ02", lon: 120.15 },
                },
              ],
            },
            { stopId: "stop-2", missing: "museum" },
          ],
        },
      }, "navigation proposal");
      break;

    case "error-unsupported-text":
      expectTypes(push, frames, ["ready", "error"]);
      if (frames.length !== 2) break;
      expectPayload(push, frames[0], readyPayload("1.1"), "ready");
      expectPayload(push, frames[1], {
        sessionId: NORMALIZED_SESSION_ID,
        segmentId: "seg-error-text-1",
        requestId: "req-error-text-1",
        code: "UNSUPPORTED_CAPABILITY",
        message: "input context rejected",
      }, "text error");
      break;

    default:
      push(`no semantic expectations for scenario ${JSON.stringify(transcript.scenario)}`);
  }
}

/**
 * Validate one recorded transcript against the shared gateway schema and the semantic
 * expectations for its scenario. Returns all discovered errors; empty means valid.
 */
export function validateTranscript(transcript, label = "transcript") {
  const errors = [];
  const push = (message) => errors.push(`${label}: ${message}`);
  if (transcript === null || typeof transcript !== "object" || Array.isArray(transcript)) {
    push("transcript must be an object");
    return errors;
  }
  if (transcript.handler !== "com.autovoice.server.gateway.VoiceGatewayHandler") {
    push(`unexpected handler ${JSON.stringify(transcript.handler)} (must be the real VoiceGatewayHandler)`);
  }
  if (!REQUIRED_SCENARIOS.includes(transcript.scenario)) {
    push(`unknown scenario ${JSON.stringify(transcript.scenario)}`);
  }
  if (!Array.isArray(transcript.frames) || transcript.frames.length === 0) {
    push("frames must be a non-empty array");
    return errors;
  }
  transcript.frames.forEach((frame, index) => {
    if (frame === null || typeof frame !== "object" || Array.isArray(frame)) {
      push(`frames[${index}] must be an object`);
      return;
    }
    const schemaErrors = gatewaySchemaErrors(frame);
    if (schemaErrors.length > 0) {
      push(`frames[${index}] (${frame.type}) violates gateway-messages.schema.json: ${schemaErrors.join("; ")}`);
    }
  });
  try {
    checkSemantics(transcript, push);
  } catch (error) {
    push(`semantic check crashed: ${error instanceof Error ? error.message : String(error)}`);
  }
  return errors;
}

export function validateTranscriptSet(transcripts, label = "transcripts") {
  const errors = [];
  for (const scenario of REQUIRED_SCENARIOS) {
    if (!transcripts[scenario]) errors.push(`${label}: missing required scenario ${scenario}`);
  }
  for (const [scenario, transcript] of Object.entries(transcripts)) {
    errors.push(...validateTranscript(transcript, `${label}/${scenario}.json`));
  }
  return errors;
}

/**
 * Negative self-tests prove that both the JSON schema and the semantic expectations can fail.
 * Each mutation changes exactly one downlink field or error code. A mutation is only accepted
 * as a useful negative case when validateTranscript rejects it.
 */
export function runTamperSelfTests(transcripts) {
  const cases = [
    {
      label: "travel reply missing days",
      scenario: "travel-start",
      schemaMustAccept: false,
      mutate({ frames }) { delete frames[2].payload.intent.slots.days; },
    },
    {
      label: "fractional travel days",
      scenario: "travel-start",
      schemaMustAccept: false,
      mutate({ frames }) { frames[2].payload.intent.slots.days.value = 1.9; },
    },
    {
      label: "misdirect duplicate rejection to original text wait",
      scenario: "retry-text",
      schemaMustAccept: true,
      mutate({ frames }) { frames[2].payload.segmentId = "original"; },
    },
    {
      label: "reject original voice before reply",
      scenario: "retry-voice",
      schemaMustAccept: true,
      mutate({ frames }) { frames.splice(4, 0, frames.pop()); },
    },
    {
      label: "terminal references next request",
      scenario: "terminal-text-superseded",
      schemaMustAccept: true,
      mutate({ frames }) { frames[2].payload.requestId = "req-next"; },
    },
    {
      label: "duplicate terminal for cancelled speech",
      scenario: "terminal-voice-cancelled",
      schemaMustAccept: true,
      mutate({ frames }) { frames.splice(2, 0, structuredClone(frames[1])); },
    },
    {
      label: "terminal without ready capability",
      scenario: "terminal-voice-cancelled",
      schemaMustAccept: true,
      mutate({ frames }) { delete frames[0].payload.capabilities; },
    },
    {
      label: "rename reply.payload.speakText to speak_text (audio-start-end)",
      scenario: "audio-start-end",
      schemaMustAccept: false,
      mutate(transcript) {
        const reply = transcript.frames.find((frame) => frame.type === "reply");
        reply.payload.speak_text = reply.payload.speakText;
        delete reply.payload.speakText;
      },
    },
    {
      label: "change error.payload.code UNSUPPORTED_CAPABILITY -> UNSUPPORTED_CAPABILITY_TYPO",
      scenario: "error-unsupported-text",
      schemaMustAccept: true,
      mutate(transcript) {
        const error = transcript.frames.find((frame) => frame.type === "error");
        error.payload.code = "UNSUPPORTED_CAPABILITY_TYPO";
      },
    },
    {
      label: "rename error.payload.code to errorCode",
      scenario: "error-unsupported-text",
      schemaMustAccept: true,
      mutate(transcript) {
        const error = transcript.frames.find((frame) => frame.type === "error");
        error.payload.errorCode = error.payload.code;
        delete error.payload.code;
      },
    },
    {
      label: "change reply.payload.intent.domain climate -> news (audio-start-end)",
      scenario: "audio-start-end",
      schemaMustAccept: true,
      mutate(transcript) {
        const reply = transcript.frames.find((frame) => frame.type === "reply");
        reply.payload.intent.domain = "news";
      },
    },
  ];

  return cases.map(({ label, scenario, schemaMustAccept, mutate }) => {
    const original = transcripts[scenario];
    if (!original) throw new Error(`tamper self-test needs missing scenario ${scenario}`);
    const tampered = structuredClone(original);
    mutate(tampered);
    const schemaRejected = !tampered.frames.every((frame) => gatewaySchemaErrors(frame).length === 0);
    const errors = validateTranscript(tampered, `tampered: ${label}`);
    return {
      label,
      rejected: errors.length > 0,
      schemaRejected,
      schemaMustAccept,
      firstError: errors[0] ?? null,
    };
  });
}
