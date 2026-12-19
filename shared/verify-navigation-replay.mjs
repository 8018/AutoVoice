// node shared/verify-navigation-replay.mjs DIR [--smoke gateway|gateway-inputs|backend/case/variant,...]
// Full acceptance always requires the entire checked-in index, regardless of what a producer ran.
import {createHash} from "node:crypto";
import {execFileSync} from "node:child_process";
import {readFileSync, readdirSync} from "node:fs";
import {join} from "node:path";
import {isDeepStrictEqual} from "node:util";

const index = JSON.parse(readFileSync(new URL("./navigation-replay-cases.json", import.meta.url)));
const sha = bytes => createHash("sha256").update(bytes).digest("hex");
const casesSha256 = sha(JSON.stringify(index));
const keyOf = c => [c.backend, c.caseId, c.variant].join("/");
const [root, flag, scope, ...extra] = process.argv.slice(2);

function check(condition, location, reason) {
  if (!condition) throw new Error(location + ": " + reason);
}

function parse(data, location) {
  let value;
  try { value = JSON.parse(data); } catch { throw new Error(location + ": invalid JSON"); }
  check(value && typeof value === "object" && !Array.isArray(value), location, "expected object");
  check(!value.skipped && !/^(skipped|not_run|failed)$/i.test(value.status), location, "skipped or failed evidence");
  return value;
}

function rows(data, file) {
  const lines = data.toString("utf8").replace(/\r?\n$/, "").split(/\r?\n/);
  return lines.map((line, i) => parse(line, file + ":" + (i + 1)));
}

function fields(actual, expected, location) {
  for (const [name, value] of Object.entries(expected)) {
    check(isDeepStrictEqual(actual[name], value), location, name + " mismatch");
  }
}

function checkFrame(frame, spec, location) {
  const {payload} = frame;
  check(frame.type === spec.frame && payload && typeof payload === "object" &&
    !Array.isArray(payload) && Object.keys(payload).length > 0, location, "final envelope");
  fields(payload, {segmentId: spec.caseId + "-" + spec.variant}, location);
  for (const key of ["intent", "intents", "action", "actions", "navigationAction", "actionId", "dialogue", "actionExpiresAtMs"]) {
    check(payload[key] == null && frame[key] == null, location, "unexpected " + key);
  }
  const p = payload.navigationProposal;
  if (spec.purpose == null) {
    check(p == null, location, "unexpected navigationProposal");
    check(payload.kind === "text" && present(payload.text), location, "read-only fallback");
    check(!/已启动导航|已为你导航/.test(payload.text + (payload.speakText ?? "")), location, "premature start");
    return;
  }
  check(p && typeof p.turnId === "string" && p.turnId.length > 0, location, "missing navigationProposal");
  fields(p, {purpose: spec.purpose, requirements: spec.requirements, turnId: payload.segmentId,
    kind: "RESOLVED", base: null}, location);
  check(present(p.queryRef), location, "queryRef");
  check((frame.type === "reply" ? payload.kind === "navigation" : payload.kind == null) &&
    ["dataBase64", "speakText", "text"].every(key => payload[key] == null), location, "mixed proposal");
  check(Array.isArray(p.stops) && p.stops.length === spec.stops, location, "stops");
  const ids = p.stops.map(s => s.stopId);
  check(ids.every(Boolean) && new Set(ids).size === ids.length, location, "stopId");
  const names = p.stops.map(s => s.candidates?.map(c => c.name));
  const choices = p.stops.flatMap(s => s.candidates ?? []);
  for (const field of ["id", "evidenceRef"]) {
    const values = choices.map(c => c[field]);
    check(values.every(present) && new Set(values).size === choices.length, location, field);
  }
  for (const candidate of choices) checkCandidate(candidate, location);
  if (spec.caseId === "G01") check(isDeepStrictEqual(names, [["上海虹桥国际机场T2航站楼"]]), location, "terminal");
  if (spec.caseId === "G09") check(isDeepStrictEqual(names, [["上海天气博物馆"]]), location, "target");
  if (["G05","G05-P"].includes(spec.caseId)) {
    check(isDeepStrictEqual(names, [["上海虹桥站"], ["静安寺"], ["外滩"]]), location, "stop order");
  }
  if (spec.caseId === "G05-M") check(p.stops[1].missing === "上海静安寺" &&
    isDeepStrictEqual(names,[["上海虹桥站"],undefined,["外滩"]]),location,"missing stop order");
  if (["G06","G07","G08"].includes(spec.caseId)) {
    check(isDeepStrictEqual(names,[["地点A","地点B","地点C"]]), location,"choices");
  }
  if (spec.caseId === "A02") {
    check(isDeepStrictEqual(p.stops.map(stop => stop.savedRef), spec.variant === "mixed" ?
      ["home","work"] : ["home"]), location, "saved address reference");
    check(p.stops.every(stop => Object.keys(stop).length === 2), location,"saved address disclosure");
  }
  if (spec.caseId === "A05") check(isDeepStrictEqual(names,[[spec.variant.startsWith("attribute-") ?
    "公开测试咖啡厅" : "北京南站"]]), location, "verified destination");
  if (spec.caseId === "G03") {
    check(names[0]?.length === 2 && names[0].every(n => n.includes("星巴克") && n.includes("北京")), location, "brand");
  }
  if (spec.caseId === "G10") check(p.stops[0].missing && !names[0], location, "missing destination");
  return p;
}

const present = x => typeof x === "string" && x.trim().length > 0;
function checkCandidate(c, location) {
  check(present(c.id) && present(c.evidenceRef) && present(c.name), location, "unbound candidate");
  check(["GCJ02", "WGS84"].includes(c.point?.crs) && Number.isFinite(c.point.lat) &&
    Number.isFinite(c.point.lon) && Math.abs(c.point.lat) <= 90 && Math.abs(c.point.lon) <= 180,
    location, "candidate coordinates");
}

function checkContinuation(frame, spec, proposal, location) {
  const response = frame.payload;
  const refine = spec.caseId === "G05-M";
  const status = refine || spec.variant.endsWith("-valid") ? "VALID" :
    spec.variant.endsWith("-expired") || spec.variant === "session" ? "EXPIRED" :
    spec.variant.endsWith("-unavailable") ? "UNAVAILABLE" : "CHANGED";
  check(frame.type === "navigation_query_result" && response?.navigationContext?.base, location, "missing query result");
  fields(response, {status, action: refine ? "REFINE" : "REVALIDATE", queryRef: proposal.queryRef}, location);
  const ctx = response.navigationContext;
  check(present(response.sessionId) && present(response.operationId) && ctx.turnId === response.operationId &&
    ctx.expectationId === "expect-2" && ctx.base.revision === 2 && present(ctx.base.taskId) &&
    present(ctx.base.interactionId), location, "query context");
  const keys = ["sessionId","operationId","queryRef","action","navigationContext","status"];
  if (refine) {
    keys.push("resolution");
    const updated = response.resolution;
    check(present(updated?.queryRef) && updated.queryRef !== proposal.queryRef, location, "new queryRef");
    fields(updated, {turnId: ctx.turnId, base: ctx.base, purpose: proposal.purpose, requirements: proposal.requirements,
      preferences: proposal.preferences, kind: "RESOLVED"}, location);
    check(updated.stops?.length === 1 && updated.stops[0].stopId === proposal.stops[1].stopId, location, "refine stopId");
    const matches = updated.stops[0].candidates;
    check(matches?.length === 1 && matches[0].name === "静安寺", location, "refined target");
    checkCandidate(matches[0], location);
  } else if (status === "VALID") {
    keys.push("evidenceRefs");
    fields(response, {evidenceRefs: [proposal.stops[0].candidates[0].evidenceRef]}, location);
  }
  check(isDeepStrictEqual(Object.keys(response).sort(), keys.sort()), location, "unexpected query result fields");
  return status;
}

const events = {WAITING: "PRESENTED", REJECTED: "REJECTED", UNSUPPORTED: "DEGRADED",
  STARTED: "START", HANDED_OFF: "START", CANCELLED: "CANCELLED", EXITED: "EXITED",
  STOP_REQUESTED: "STOP", UNKNOWN: "START", FAILED: "START"};

function checkEffects(actual, spec, proposal, commit, framesSha256, file, review) {
  const {caseId, variant, sourceCalls, receipt, sdkStarts, uriOpens, stopCalls} = spec;
  // A delayed stop follows its own SDK attempt. Confirmations follow the displayed itinerary.
  const steps = [];
  if (sdkStarts && stopCalls) steps.push({receipt: "UNKNOWN", sdkStarts, uriOpens: 0, stopCalls: 0});
  else if (proposal && (sdkStarts || uriOpens)) steps.push({receipt: "WAITING", sdkStarts: 0, uriOpens: 0, stopCalls: 0});
  steps.push({receipt, sdkStarts: stopCalls ? 0 : sdkStarts, uriOpens, stopCalls});
  const mismatch = Math.min(steps.length, actual.length) + 1;
  check(actual.length === steps.length, file + ":" + mismatch, "missing or duplicate effect");
  const candidates = proposal?.stops[0]?.candidates;
  actual.forEach((row, i) => {
    const location = file + ":" + (i + 1);
    const step = steps[i];
    fields(row, {caseId, variant, commit, framesSha256, ...step, event: events[step.receipt],
      sourceCalls: i === 0 ? sourceCalls : {}}, location);
    check(present(row.turnId), location, "turnId");
    check(row.review == null ? !(review && i === actual.length - 1) :
      i === actual.length - 1 && row.review === review, location, "review");
    fields(row, {additionalSourceCalls: caseId === "G05-M" ? {maps_text_search: 1} : undefined}, location);
    for (const key of ["taskId", "operationId", "subjectId"]) {
      check(row[key] === null || present(row[key]), location, key);
    }
    check(Number.isSafeInteger(row.revision) && row.revision >= 0, location, "revision");
    if (row.event === "PRESENTED" || row.event === "START") {
      check(present(row.taskId) && row.revision > 0, location, "taskId or revision");
    }
    if (i === 0 && proposal) check(row.turnId === proposal.turnId, location, "turnId");
    if (i > 0) {
      const previous = actual[i - 1];
      check(row.taskId === previous.taskId && (row.event === "STOP" ?
        row.subjectId === previous.subjectId : row.revision > previous.revision), location, "task or revision");
    }
    if (row.event === "START" || row.event === "STOP") {
      check(present(row.operationId) && present(row.subjectId), location, "operationId or subjectId");
    }
    if (caseId === "G06" && row.event === "START") {
      const choices = candidates?.map(c => c.id) ?? ["A","B","C"];
      check(isDeepStrictEqual(row.choiceIds, choices), location, "choiceIds");
      check(row.subjectId === choices[1], location, "second subjectId");
    } else if (proposal && row.event === "START") {
      const last = proposal.stops.at(-1);
      check(row.subjectId === (last.savedRef ?? last.candidates?.[0]?.id), location, "wrong destination subjectId");
    } else if (candidates?.length === 1 && proposal.stops.length === 1 && row.subjectId != null) {
      check(row.subjectId === candidates[0].id, location, "subjectId");
    }
  });
}

function verify() {
  check(root && !extra.length && (flag == null || (flag === "--smoke" && scope)), "usage",
    "node shared/verify-navigation-replay.mjs DIR [--smoke gateway|gateway-inputs|backend/case/variant,...]");
const commit = (process.env.NAV_REPLAY_COMMIT ||
  execFileSync("git", ["rev-parse", "HEAD"], {encoding: "utf8"})).trim();
  const frozen = new Map(index.cases.map(c => [keyOf(c), c]));
  check(frozen.size === 82 && frozen.size === index.cases.length, "index", "missing or duplicate frozen case");
  const keys = !scope ? [...frozen.keys()] : scope === "gateway-inputs" ? index.gatewayInputs :
    scope === "gateway" ? index.gatewayInputs.filter(k => !/^classic\/(G06|G08|X01)\//.test(k)) : scope.split(",");
  check(keys.length && keys.length === new Set(keys).size && keys.every(k => frozen.has(k)), "index", "invalid selection");
  const files = ["manifest.json", "frames.jsonl", "expected.json", "effects.jsonl"];
  // Compare exact paths, including empty directories, before trusting any reported case count.
  function inventory(path, names, depth) {
    const entries = readdirSync(path, {withFileTypes: true});
    const wanted = new Set(names.map(s => s.split("/")[depth]));
    for (const e of entries) {
      check(wanted.delete(e.name) && (depth === 3 ? e.isFile() : e.isDirectory()),
        join(path, e.name), "unexpected or duplicate evidence");
    }
    check(!wanted.size, path, "missing " + [...wanted].join(", "));
    if (depth < 3) for (const e of entries) {
      inventory(join(path, e.name), names.filter(s => s.split("/")[depth] === e.name), depth + 1);
    }
  }
  inventory(root, keys.flatMap(k => files.map(f => k + "/" + f)), 0);
  for (const key of keys) {
    const spec = frozen.get(key);
    const read = file => readFileSync(join(root, key, file));
    const manifest = parse(read("manifest.json"), key + "/manifest.json:1");
    const raw = read("frames.jsonl");
    const expected = read("expected.json");
    const frames = rows(raw, key + "/frames.jsonl");
    const continuation = ["A05","G05-M"].includes(spec.caseId);
    check(frames.length === (continuation ? 2 : 1), key + "/frames.jsonl:2", "missing or duplicate final frame");
    const legacy = spec.backend === "omni" || ["legacy-client","legacy-server","disabled"].includes(spec.variant);
    const refusal = spec.variant === "preview" ? "UNSUPPORTED_CAPABILITY" :
      spec.variant === "text-no-task" ? "CONTEXT_MISSING" : undefined;
    const framesSha256 = sha(raw);
    fields(manifest, {commit, casesSha256, backend: spec.backend, caseId: spec.caseId, variant: spec.variant,
      protocol: legacy ? "legacy" : "navigation_proposal_v1", policy: index.policy, refusal,
      additionalSourceCalls: spec.caseId === "G05-M" ? {maps_text_search: 1} : undefined,
      framesSha256, expectedSha256: sha(expected), sourceCalls: spec.sourceCalls}, key + "/manifest.json:1");
    const expectedAt = key + "/expected.json:1";
    check(isDeepStrictEqual(parse(expected, expectedAt), spec), expectedAt, "different from checked-in case");
    const proposal = checkFrame(frames[0], spec, key + "/frames.jsonl:1");
    const effectsAt = key + "/effects.jsonl";
    const review = continuation ? checkContinuation(frames[1], spec, proposal, key + "/frames.jsonl:2") : null;
    checkEffects(rows(read("effects.jsonl"), effectsAt), spec, proposal, commit, framesSha256, effectsAt, review);
  }
  console.log((scope ? "SMOKE ONLY (incomplete acceptance)" : "FULL REPLAY") +
    " verified " + keys.length + "/" + frozen.size + " cases at " + commit);
}

try { verify(); } catch (error) {
  console.error("Navigation replay rejected: " + error.message);
  process.exitCode = 1;
}
