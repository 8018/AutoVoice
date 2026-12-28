import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";
import {
  OperationsConsistencyError,
  SOURCES,
  verifyOperationsConsistency,
} from "./verify-operations-consistency.mjs";

const REPO_ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const sorted = (values) => [...values].sort();

/** Copies just the AC-ARCH-5 sources into a temporary repository and applies a mutation. */
function copyRepo(t, mutate = () => {}) {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), "operations-consistency-"));
  t.after(() => fs.rmSync(root, { recursive: true, force: true }));
  for (const relative of Object.values(SOURCES)) {
    const target = path.join(root, ...relative.split("/"));
    fs.mkdirSync(path.dirname(target), { recursive: true });
    fs.copyFileSync(path.join(REPO_ROOT, ...relative.split("/")), target);
  }
  const file = (relative) => path.join(root, ...relative.split("/"));
  const edit = (relative, transform) => {
    const target = file(relative);
    fs.writeFileSync(target, transform(fs.readFileSync(target, "utf8")));
  };
  mutate({ root, file, edit });
  return root;
}

function expectDrift(t, mutate, issuePattern) {
  const root = copyRepo(t, mutate);
  assert.throws(
    () => verifyOperationsConsistency(root),
    (error) => {
      assert.ok(error instanceof OperationsConsistencyError, `unexpected error: ${error}`);
      assert.ok(
        error.issues.some((issue) => issuePattern.test(issue)),
        `issues did not match ${issuePattern}:\n${error.issues.join("\n")}`,
      );
      return true;
    },
  );
}

test("current repository catalog matches every source", () => {
  const report = verifyOperationsConsistency(REPO_ROOT);
  assert.equal(report.operationCount, 13);
  assert.deepEqual(report.businessOperations, [
    "climate.apply",
    "climate.power_off",
    "climate.power_on",
    "climate.set_temperature",
    "conversation.enter_chat",
    "conversation.exit_chat",
    "conversation.exit_dialogue",
    "news.read_briefing",
    "travel.plan_guide",
    "window.power_off",
    "window.power_on",
  ]);
  assert.deepEqual(report.localRuleOperations, [
    "conversation.exit_dialogue",
    "navigation.stop_navigation",
    "window.power_off",
    "window.power_on",
  ]);
  assert.deepEqual(report.devicePriority, [
    "conversation.exit_dialogue",
    "navigation.stop_navigation",
    "window.power_off",
    "window.power_on",
  ]);
  assert.deepEqual(report.cloudPriority, [
    "climate.apply",
    "climate.power_off",
    "climate.power_on",
    "climate.set_temperature",
    "conversation.exit_dialogue",
    "navigation.stop_navigation",
  ]);
  assert.deepEqual(report.cloudAirConGate, [
    "climate.apply",
    "climate.power_off",
    "climate.power_on",
    "climate.set_temperature",
  ]);
  assert.deepEqual(report.cloudTools, ["car_control", "exit_dialogue", "plan_travel"]);
  assert.equal(report.speakTemplates.length, 13);
  assert.deepEqual(sorted(report.speakTemplates), sorted(report.operations));
});

test("catalog records catalog-only flags and non-OperationId navigation controls", () => {
  const catalog = JSON.parse(fs.readFileSync(path.join(REPO_ROOT, ...SOURCES.catalog.split("/")), "utf8"));
  const byId = new Map(catalog.operations.map((entry) => [entry.operationId, entry]));
  assert.equal(byId.get("navigation.stop_navigation").businessOperation, false);
  assert.equal(byId.get("navigation.stop_navigation").localRule, true);
  assert.equal(byId.get("navigation.navigate").businessOperation, false);
  assert.equal(byId.get("navigation.navigate").cloudTool, null);
  assert.equal(byId.get("window.power_on").cloudTool, "car_control");
  assert.equal(byId.get("travel.plan_guide").cloudTool, "plan_travel");
  assert.equal(byId.get("travel.plan_guide").priorityClass, "standard");
  assert.equal(byId.get("climate.apply").priorityClass, "cloud_priority");
  assert.equal(byId.get("window.power_on").priorityClass, "device_priority");
  assert.equal(byId.get("conversation.exit_dialogue").priorityClass, "device_and_cloud_priority");
  for (const entry of catalog.operations) {
    for (const field of ["operationId", "domain", "intent", "priorityClass", "slotsSchema", "speakTemplateKey"]) {
      assert.ok(entry[field] !== undefined, `${entry.operationId} is missing ${field}`);
    }
  }
  assert.deepEqual(byId.get("travel.plan_guide").slotsSchema.required, ["city", "days"]);
  assert.deepEqual(byId.get("climate.set_temperature").slotsSchema.oneOf.length, 2);
  assert.deepEqual(byId.get("navigation.stop_navigation").slotsSchema.required, undefined);
  assert.equal(byId.get("navigation.stop_navigation").slotsSchema.maxProperties, 0);
});

test("OperationId.kt drift is rejected", (t) => {
  expectDrift(
    t,
    ({ edit }) =>
      edit(SOURCES.operationId, (text) =>
        text.replace(
          'TRAVEL_PLAN_GUIDE("travel.plan_guide");',
          'TRAVEL_PLAN_GUIDE("travel.plan_guide"),\n    TEST_ONLY("test.only");',
        ),
      ),
    /OperationId\.kt.*source-only \[test\.only\]/,
  );
});

test("LocalCommandRules table drift is rejected", (t) => {
  expectDrift(
    t,
    ({ edit }) =>
      edit(SOURCES.localCommandRules, (text) =>
        text.replace('"车窗" to "window",', '"车窗" to "window",\n        "空调" to "climate",'),
      ),
    /LocalCommandRules\.kt.*source-only \[climate\.power_off, climate\.power_on\]/,
  );
});

test("Messages.kt device priority drift is rejected", (t) => {
  expectDrift(
    t,
    ({ edit }) =>
      edit(SOURCES.devicePriority, (text) =>
        text.replace(/\s*\|\|\s*\(domain == "navigation" && intent == "stop_navigation"\)/, ""),
      ),
    /Messages\.kt isImmediateLocalCommand.*catalog-only \[navigation\.stop_navigation\]/,
  );
});

test("CandidateRules cloud priority drift is rejected", (t) => {
  expectDrift(
    t,
    ({ edit }) =>
      edit(SOURCES.cloudPriority, (text) =>
        text.replace(
          'if ("conversation".equals(intent.domain()) && "exit_dialogue".equals(intent.intent())) return true;',
          'if ("conversation".equals(intent.domain()) && "exit_dialogue".equals(intent.intent())) return true;\n        if ("window".equals(intent.domain()) && "power_on".equals(intent.intent())) return true;',
        ),
      ),
    /CandidateRules\.isPriorityNluCommand.*source-only \[window\.power_on\]/,
  );
});

test("SegmentPipeline air-condition gate drift is rejected", (t) => {
  expectDrift(
    t,
    ({ edit }) =>
      edit(SOURCES.cloudAirConGate, (text) =>
        text.replace(
          'return "apply".equals(intent.intent()) || "power_on".equals(intent.intent())',
          'return "apply".equals(intent.intent()) || "navigate".equals(intent.intent()) || "power_on".equals(intent.intent())',
        ),
      ),
    /SegmentPipeline\.isAirConControl.*source-only \[climate\.navigate\]/,
  );
});

test("VehicleAgentTools tool definition drift is rejected", (t) => {
  expectDrift(
    t,
    ({ edit }) =>
      edit(SOURCES.vehicleAgentTools, (text) =>
        text.replace("new FunctionTool(EXIT_DIALOGUE,", 'new FunctionTool("exit_dialogue_test",'),
      ),
    /VehicleAgentTools\.definitions\(\).*source-only \[exit_dialogue_test\]/,
  );
});

test("VehicleAgentTools car_control schema drift is rejected", (t) => {
  expectDrift(
    t,
    ({ edit }) =>
      edit(SOURCES.vehicleAgentTools, (text) =>
        text.replace('"enum":["power_on","power_off"]', '"enum":["power_on","power_off","set_temperature"]'),
      ),
    /VehicleAgentTools\.java: CAR_SCHEMA action enum and validWindowCommand actions disagree/,
  );
});

test("typed vehicle arguments cannot hide additional fields", (t) => {
  expectDrift(
    t,
    ({ edit }) => edit(SOURCES.vehicleAgentTools, (text) => text.replace("args.size());", "2);")),
    /must preserve domain, action and actual argument count/,
  );
});

test("SpeakTexts template drift is rejected", (t) => {
  expectDrift(
    t,
    ({ edit }) =>
      edit(SOURCES.speakTexts, (text) =>
        text.replace(/^[ \t]*case "climate\.power_on" -> "好的，空调已打开";[ \t]*\r?\n/m, ""),
      ),
    /SpeakTexts\.speak operationId cases.*catalog-only \[climate\.power_on\]/,
  );
});

test("catalog entry removal is rejected even when the JSON is valid", (t) => {
  expectDrift(
    t,
    ({ edit }) =>
      edit(SOURCES.catalog, (text) => {
        const catalog = JSON.parse(text);
        catalog.operations = catalog.operations.filter((entry) => entry.operationId !== "climate.power_on");
        return JSON.stringify(catalog);
      }),
    /(OperationId\.kt.*source-only \[climate\.power_on\]|CandidateRules\.isPriorityNluCommand.*source-only \[climate\.power_on\])/,
  );
});

test("catalog priorityClass is authoritative for whitelist checks", (t) => {
  expectDrift(
    t,
    ({ edit }) =>
      edit(SOURCES.catalog, (text) => {
        const catalog = JSON.parse(text);
        catalog.operations.find((entry) => entry.operationId === "climate.power_on").priorityClass = "standard";
        return JSON.stringify(catalog);
      }),
    /(CandidateRules\.isPriorityNluCommand.*source-only \[climate\.power_on\]|SegmentPipeline\.isAirConControl.*source-only \[climate\.power_on\])/,
  );
});

for (const helper of ["isNavigationStop", "isWindowPower", "isDialogueExit"]) {
  test(`reject reintroduced ${helper} independently of generated priority`, t => {
    expectDrift(t, ({ edit }) => edit(SOURCES.devicePriority,
      source => source + `\nfun ${helper}(): Boolean = true`), new RegExp(helper));
  });
}

for (const [before, after] of [
  ["input.domain == domain &&", "input.domain == domain ||"],
  ["退出导航", "不要退出导航"],
  ["WINDOW_POWER_ON", "WINDOW_POWER_OFF"],
  ["stop_navigation", "navigate"],
  ["exit_dialogue", "enter_chat"],
]) {
  test(`reject generated local command drift in ${before}`, t => {
    expectDrift(t, ({ edit }) => edit(SOURCES.deviceCommands,
      source => source.replace(before, after)), /DeviceCommand/);
  });
}

test("travel days must retain integer values inside number slots", (t) => {
  expectDrift(t, ({ edit }) => edit(SOURCES.catalog, (text) => {
    const catalog = JSON.parse(text);
    const travel = catalog.operations.find((entry) => entry.operationId === "travel.plan_guide");
    travel.slotsSchema.properties.days.properties.value.type = "number";
    return JSON.stringify(catalog);
  }), /plan_travel days/);
});
