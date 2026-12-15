import {test} from "node:test";
import assert from "node:assert/strict";
import {createHash} from "node:crypto";
import {execFileSync, spawnSync} from "node:child_process";
import {mkdirSync, mkdtempSync, rmSync, writeFileSync} from "node:fs";
import {tmpdir} from "node:os";
import {join} from "node:path";
import {fileURLToPath} from "node:url";

const script = fileURLToPath(new URL("./verify-navigation-replay.mjs", import.meta.url));
const commit = execFileSync("git", ["rev-parse", "HEAD"], {encoding: "utf8"}).trim();
const sha = text => createHash("sha256").update(text).digest("hex");
const key = "classic/G09/voice";

test("frozen replay rejects corrupted or incomplete evidence, including rehashed mutations", t => {
  const root = mkdtempSync(join(tmpdir(), "navigation-replay-"));
  t.after(() => rmSync(root, {recursive: true, force: true}));
  let dir = join(root, key);
  mkdirSync(dir, {recursive: true});
  const verify = (...options) => spawnSync(process.execPath, [script, root, ...options], {encoding: "utf8"});
  const smoke = () => verify("--smoke", key);
  function fixture() {
    const expected = {backend: "classic", caseId: "G09", variant: "voice", frame: "reply",
      purpose: "NAVIGATE", stops: 1, requirements: [], sourceCalls: {maps_text_search: 1},
      sdkStarts: 0, uriOpens: 0, stopCalls: 0, receipt: "WAITING"};
    const manifest = {backend: "classic", caseId: "G09", variant: "voice", commit,
      protocol: "navigation_proposal_v1", policy: "v1", sourceCalls: {maps_text_search: 1}};
    const proposal = {kind: "RESOLVED", base: null, turnId: "t", purpose: "NAVIGATE",
      requirements: [], preferences: [], stops: [{stopId: "s", candidates: [
        {id: "c", name: "上海天气博物馆", point: {lat: 1, lon: 2, crs: "GCJ02"}, evidenceRef: "e"},
      ]}]};
    const frames = [{type: "reply", payload: {kind: "navigation", navigationProposal: proposal}}];
    const effects = [{caseId: "G09", variant: "voice", commit, turnId: "t", taskId: "T", revision: 1,
      operationId: null, event: "PRESENTED", subjectId: "c", sourceCalls: {maps_text_search: 1},
      sdkStarts: 0, uriOpens: 0, stopCalls: 0, receipt: "WAITING"}];
    return {expected, manifest, frames, effects};
  }
  function emit(mutate = () => {}) {
    const input = fixture();
    mutate(input);
    const lines = rows => rows.map(row => JSON.stringify(row) + "\n").join("");
    const {expected, manifest, frames, effects} = input;
    const raw = lines(frames);
    const want = JSON.stringify(expected);
    manifest.framesSha256 = sha(raw);
    manifest.expectedSha256 = sha(want);
    for (const effect of effects) effect.framesSha256 ??= sha(raw);
    for (const [name, text] of Object.entries({"frames.jsonl": raw, "expected.json": want,
      "manifest.json": JSON.stringify(manifest), "effects.jsonl": lines(effects)})) {
      writeFileSync(join(dir, name), text);
    }
  }
  emit();
  const original = smoke();
  assert.equal(original.status, 0, original.stderr);
  assert.match(original.stdout, /SMOKE/);
  assert.notEqual(verify().status, 0, "one passing case is not full acceptance");
  for (const [label, mutate, error] of [
    ["weather call", x => x.manifest.sourceCalls.maps_weather = 1, /manifest.json:1.*sourceCalls/],
    ["extra device tool", x => x.effects[0].sourceCalls.maps_weather = 1, /effects.jsonl:1.*sourceCalls/],
    ["navigate injection", x => x.frames[0].payload.intent = {intent: "navigate"}, /frames.jsonl:1.*intent/],
    ["extra start", x => x.effects[0].sdkStarts++, /effects.jsonl:1.*sdkStarts/],
    ["missing frame", x => x.frames.pop(), /frames.jsonl:1/],
    ["wrong commit", x => x.manifest.commit = "0".repeat(40), /manifest.json:1.*commit/],
    ["older device", x => x.effects[0].commit = "0".repeat(40), /effects.jsonl:1.*commit/],
    ["wrong payload", x => x.effects[0].framesSha256 = "a".repeat(64), /effects.jsonl:1.*framesSha256/],
    ["missing device", x => x.effects.pop(), /effects.jsonl:1/],
    ["duplicate device", x => x.effects.push(x.effects[0]), /effects.jsonl:2/],
    ["duplicate frame", x => x.frames.push(x.frames[0]), /frames.jsonl:2/],
    ["self-approved start", x => { x.expected.sdkStarts++; x.effects[0].sdkStarts++; }, /expected.json:1/],
    ["wrong revision", x => x.effects[0].revision = 0, /effects.jsonl:1.*revision/],
    ["skipped device", x => x.effects[0].skipped = true, /effects.jsonl:1.*skipped/],
    ["skipped server", x => x.manifest.status = "SKIPPED", /manifest.json:1.*skipped/],
  ]) {
    emit(mutate);
    const result = smoke();
    assert.notEqual(result.status, 0, label);
    assert.match(result.stderr, error, label + " " + result.stderr);
  }
  emit();
  assert.equal(smoke().status, 0);
  let selection = key;
  function scopedCase(target, prepare, mutate, error) {
    dir = join(root, target);
    mkdirSync(dir, {recursive: true});
    selection += "," + target;
    const run = () => verify("--smoke", selection);
    emit(prepare);
    const good = run();
    assert.equal(good.status, 0, good.stderr);
    emit(x => { prepare(x); mutate(x); });
    const bad = run();
    assert.equal(bad.status, 1);
    assert.match(bad.stderr, error);
    emit(prepare);
  }
  scopedCase("classic/G05/voice", x => {
    for (const item of [x.expected, x.manifest, x.effects[0]]) {
      item.caseId = "G05";
      item.sourceCalls.maps_text_search = 3;
    }
    const p = x.frames[0].payload.navigationProposal;
    x.expected.stops = 3;
    x.expected.requirements = p.requirements = ["AVOID_HIGHWAYS"];
    p.stops = ["上海虹桥站", "静安寺", "外滩"].map((name, i) =>
      ({stopId: "s" + i, candidates: [{...p.stops[0].candidates[0], name, id: "c" + i}]}));
    x.effects[0].subjectId = null;
  }, x => x.frames[0].payload.navigationProposal.stops.reverse(), /frames.jsonl:1.*stop order/);
  scopedCase("omni/A07/voice", x => {
    Object.assign(x.manifest, {caseId: "A07", backend: "omni", protocol: "legacy"});
    Object.assign(x.expected, {caseId: "A07", backend: "omni", purpose: null, stops: 0, receipt: "UNSUPPORTED"});
    Object.assign(x.effects[0], {caseId: "A07", event: "DEGRADED", receipt: "UNSUPPORTED",
      taskId: null, subjectId: null, revision: 0});
    x.frames[0].payload = {text: "请手动确认"};
  }, x => x.frames[0].payload.navigationProposal = fixture().frames[0].payload.navigationProposal,
  /frames.jsonl:1.*navigationProposal/);
});
