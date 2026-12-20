import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { isDeepStrictEqual } from "node:util";
import {
  REQUIRED_SCENARIOS,
  readTranscripts,
  runTamperSelfTests,
  validateTranscriptSet,
} from "./protocol-conformance.mjs";

const root = path.dirname(fileURLToPath(import.meta.url));
const goldenDir = path.join(root, "fixtures", "protocol");
const freshDir = process.argv[2] ? path.resolve(process.argv[2]) : null;
const failures = [];

function short(value) {
  const text = JSON.stringify(value);
  return text && text.length > 240 ? `${text.slice(0, 237)}...` : String(text);
}

function firstDifference(left, right, at = "") {
  if (isDeepStrictEqual(left, right)) return null;
  if (left && right && typeof left === "object" && typeof right === "object") {
    const keys = new Set([...Object.keys(left), ...Object.keys(right)]);
    for (const key of [...keys].sort()) {
      const difference = firstDifference(left[key], right[key], `${at}/${key}`);
      if (difference) return difference;
    }
  }
  if (Array.isArray(left) && Array.isArray(right) && left.length !== right.length) {
    return `${at || "/"} length: golden=${left.length} fresh=${right.length}`;
  }
  return `${at || "/"}: golden=${short(left)} fresh=${short(right)}`;
}

function printErrors(label, errors) {
  if (errors.length === 0) return;
  failures.push(label);
  console.error(`FAIL ${label} (${errors.length} error${errors.length === 1 ? "" : "s"})`);
  for (const error of errors.slice(0, 6)) console.error(`  - ${error}`);
  if (errors.length > 6) console.error(`  ... and ${errors.length - 6} more`);
}

// 1. The committed recordings must be schema-valid and semantically correct on their own.
const golden = readTranscripts(goldenDir);
for (const scenario of REQUIRED_SCENARIOS) {
  if (!golden[scenario]) {
    failures.push(`golden-missing:${scenario}`);
    console.error(`FAIL golden recording missing: ${scenario}.json`);
  }
}
printErrors("committed recordings", validateTranscriptSet(golden, "golden"));

// 2. In CI, compare the freshly recorded handler output with the committed recording. This is
// what catches a handler-side field rename even when the schema still accepts the new shape.
let fresh = null;
if (freshDir) {
  if (!fs.existsSync(freshDir)) {
    failures.push("fresh-missing");
    console.error(`FAIL freshly recorded transcript directory does not exist: ${freshDir}`);
  } else {
    fresh = readTranscripts(freshDir);
    printErrors("fresh recordings", validateTranscriptSet(fresh, "fresh"));
    for (const scenario of REQUIRED_SCENARIOS) {
      if (!fresh[scenario]) {
        failures.push(`fresh-missing:${scenario}`);
        console.error(`FAIL fresh recording missing: ${scenario}.json`);
      }
    }
    for (const scenario of Object.keys(fresh)) {
      if (!golden[scenario]) {
        failures.push(`fresh-extra:${scenario}`);
        console.error(`FAIL fresh recording has unexpected scenario: ${scenario}.json`);
      }
    }
    for (const scenario of REQUIRED_SCENARIOS) {
      if (!fresh[scenario] || !golden[scenario]) continue;
      if (!isDeepStrictEqual(fresh[scenario], golden[scenario])) {
        failures.push(`drift:${scenario}`);
        console.error(`FAIL live gateway output drifted from shared/fixtures/protocol/${scenario}.json`);
        const difference = firstDifference(golden[scenario], fresh[scenario]);
        if (difference) console.error(`  first difference ${difference}`);
      }
    }
  }
}

// 3. Negative self-tests: each mutation must be rejected. Some are schema-valid
// (for example error.payload.code is a free-form string in the schema) and rely on semantic
// expectations, so a self-test that stops failing is itself a CI failure.
const tamperResults = runTamperSelfTests(golden);
for (const result of tamperResults) {
  const schemaBehaviourMatches = result.schemaRejected !== result.schemaMustAccept;
  if (!result.rejected || !schemaBehaviourMatches) {
    failures.push(`tamper-accepted:${result.label}`);
    console.error(`FAIL negative self-test did not reject as expected: ${result.label}`);
    console.error(`  rejected=${result.rejected} schemaRejected=${result.schemaRejected} schemaMustAccept=${result.schemaMustAccept}`);
  } else {
    console.log(`negative self-test rejected (${result.schemaRejected ? "schema" : "semantic"}): ${result.label} — ${result.firstError.slice(0, 240)}`);
  }
}

if (failures.length > 0) {
  console.error(`Protocol conformance validation FAILED (${failures.length} group${failures.length === 1 ? "" : "s"}).`);
  process.exitCode = 1;
} else {
  console.log(
    `Protocol conformance validation passed: ${REQUIRED_SCENARIOS.length} scenarios` +
      (freshDir ? " (fresh vs committed, schema + semantics)" : " (committed, schema + semantics)") +
      `, ${tamperResults.length}/${tamperResults.length} tamper self-tests rejected.`,
  );
}
