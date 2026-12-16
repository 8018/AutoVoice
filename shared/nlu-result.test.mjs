import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import Ajv2020 from "ajv/dist/2020.js";

const read = file => JSON.parse(readFileSync(new URL(file, import.meta.url), "utf8"));
const fixture = name => read("./fixtures/" + name + ".json");
const ajv = new Ajv2020({ strict: false });
ajv.addSchema(read("./contracts/intent.schema.json"));
const climate = ajv.compile(read("./contracts/climate-actions.schema.json"));
const shape = ajv.compile(read("./contracts/nlu-result.schema.json"));
const golden = fixture("nlu-driver");
const wrap = (origin, result) => ({ version: "1.0", turnId: "turn-24", origin, result });
const action = intent => ({ kind: "action", intent });

// Reference profile only. Production also needs trusted turn and capability checks.
function accepts(candidate) {
  if (!shape(candidate)) return false;
  if (candidate.result.kind !== "action") return true;
  const { domain, intent, slots } = candidate.result.intent;
  if (domain === "navigation" && intent === "stop_navigation")
    return candidate.origin !== "cloud_llm" && !Object.keys(slots).length;
  if (domain === "conversation" && intent === "exit_dialogue") return !Object.keys(slots).length;
  if (domain === "window" && ["power_on", "power_off"].includes(intent))
    return !Object.keys(slots).length;
  if (domain !== "climate" || intent !== "apply" || candidate.origin !== "cloud_nlu") return false;
  try { return climate(JSON.parse(slots.actions.value)); }
  catch { return false; }
}

test("navigation stop uses empty slots and registered producers", () => {
  const stop = {schemaVersion:"1.0",domain:"navigation",intent:"stop_navigation",slots:{},confidence:1};
  for (const origin of ["device_command","cloud_nlu"]) {
    assert.ok(accepts(wrap(origin,action(stop))));
    assert.ok(!shape(wrap(origin,action({...stop,slots:{id:{type:"string",value:"other"}}}))));
  }
  assert.ok(!accepts(wrap("cloud_llm",action(stop))));
});

test("three constructed final intents have the same exit semantics", () => {
  const expected = { domain: "conversation", intent: "exit_dialogue", slots: {} };
  for (const [origin, source] of [
    ["device_command", "rule.nlu"], ["cloud_nlu", "cloud.nlu.dialogue-control"],
    ["cloud_llm", "llm.exit-dialogue"]
  ]) {
    const candidate = wrap(origin, action({ schemaVersion: "1.0", ...expected, confidence: 1, source }));
    assert.ok(accepts(candidate));
    const { domain, intent, slots } = candidate.result.intent;
    assert.deepEqual({ domain, intent, slots }, expected);
  }
});

test("legacy gateway driver example normalizes to the shared business fixture", () => {
  const old = fixture("gateway-reply-action").payload.intent;
  assert.ok(!accepts(wrap("cloud_nlu", action(old))));
  assert.equal(old.slots.temperature.unit, "celsius");
  const step = { op: "temperature", value: old.slots.temperature.value, zone: old.slots.zone.value };
  const normalized = { ...old, intent: "apply", slots: { actions: { type: "string", value: JSON.stringify([step]) } } };
  assert.deepEqual(wrap("cloud_nlu", action(normalized)), golden);
  assert.ok(accepts(golden));
  const slots = fixture("iflytek-semantic-ac").data.result.intent.slots;
  assert.equal(slots.find(s => s.name === "对象").value, "主驾");
  assert.equal(Number(slots.find(s => s.name === "温度").normValue), step.value);
  assert.equal(step.zone, "driver");
});

test("embedded climate JSON needs a second validation pass", () => {
  assert.ok(accepts(wrap("cloud_nlu", action(fixture("climate-apply")))));
  for (const value of ["{", "[]", '[{"op":"temperature","value":33}]',
    '[{"op":"power","value":"on"},{"op":"temperature","value":"24"}]']) {
    const bad = structuredClone(golden);
    bad.result.intent.slots.actions.value = value;
    assert.ok(shape(bad));
    assert.ok(!accepts(bad));
  }
});

test("LLM text stays text and an unsupported tool cannot borrow cloud NLU capability", () => {
  const text = fixture("deepseek-llm-reply").choices[0].message.content;
  assert.ok(accepts(wrap("cloud_llm", { kind: "answer", text })));
  const call = fixture("deepseek-llm-tool-call").choices[0].message.tool_calls[0].function;
  assert.equal(call.name, "car_control");
  assert.equal(JSON.parse(call.arguments).zone, undefined);
  assert.ok(!accepts(wrap("cloud_llm", golden.result)));
  assert.ok(!accepts(wrap("device_command", golden.result)));
});

test("non-actions cannot smuggle an intent or become an action by wording", () => {
  for (const result of [{ kind: "answer", text: "已打开车窗" }, { kind: "clarify", text: "哪一侧？" },
    { kind: "miss" }, { kind: "error", code: "timeout" }]) {
    assert.ok(accepts(wrap("cloud_nlu", result)));
    assert.ok(!shape(wrap("cloud_nlu", { ...result, intent: golden.result.intent })));
  }
});

test("reject incomplete, unbound and unregistered candidates", () => {
  for (const patch of [{ turnId: " " }, { origin: "unknown" }, { version: "2.0" },
    { result: { kind: "pending" } }, { result: { kind: "answer", text: "" } },
    { result: action({ ...golden.result.intent, intent: "unknown" }) },
    { result: action({ ...golden.result.intent, confidence: 1.1 }) }])
    assert.ok(!accepts({ ...golden, ...patch }));
});
