import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import Ajv2020 from "ajv/dist/2020.js";
import addFormats from "ajv-formats";
import {
  readTranscripts,
  runTamperSelfTests,
  validateTranscriptSet,
} from "./protocol-conformance.mjs";

const root = path.dirname(fileURLToPath(import.meta.url));
const readJson = (file) => JSON.parse(fs.readFileSync(path.join(root, file), "utf8"));
const ajv = new Ajv2020({ allErrors: true, strict: false });
// JSON Schema uniqueItems compares whole objects. Navigation identity is a field.
function distinctNavigationIds(frame) {
  if (frame?.type === "navigation_query" && frame.payload?.action === "REVALIDATE") {
    const {stopIds, candidateIds, evidenceRefs} = frame.payload;
    return stopIds?.length === candidateIds?.length && stopIds?.length === evidenceRefs?.length;
  }
  const proposal = frame?.payload?.navigationProposal ?? frame?.payload?.resolution;
  if (!Array.isArray(proposal?.stops)) return true;
  const unique = (items, key) => new Set(items.map(item => item?.[key])).size === items.length;
  return unique(proposal.stops, "stopId") && proposal.stops.every(stop =>
    !Array.isArray(stop?.candidates) || unique(stop.candidates, "id"));
}
addFormats(ajv);
ajv.addSchema(readJson("contracts/intent.schema.json"));
ajv.addSchema(readJson("contracts/business-dialogue.schema.json"));
const validators = new Map();

function validate(schemaFile, dataFile, data = readJson(dataFile)) {
  let check = validators.get(schemaFile);
  if (!check) {
    const schema = readJson(schemaFile);
    check = ajv.getSchema(schema.$id) ?? ajv.compile(schema);
    validators.set(schemaFile, check);
  }
  if (!check(data)) {
    throw new Error(`${dataFile} does not match ${schemaFile}:\n${ajv.errorsText(check.errors, { separator: "\n" })}`);
  }
  if (!distinctNavigationIds(data)) throw new Error(`${dataFile} has invalid navigation identities`);
}

const climate = readJson("fixtures/climate-apply.json");
validate("contracts/intent.schema.json", "fixtures/climate-apply.json", climate);
validate("contracts/climate-actions.schema.json", "fixtures/climate-apply.json",
  JSON.parse(climate.slots.actions.value));

function reject(schemaFile, dataFile) {
  let check = validators.get(schemaFile);
  if (!check) {
    const schema = readJson(schemaFile);
    check = ajv.getSchema(schema.$id) ?? ajv.compile(schema);
    validators.set(schemaFile, check);
  }
  const data = readJson(dataFile);
  if (check(data) && distinctNavigationIds(data)) {
    throw new Error(`${dataFile} unexpectedly matches ${schemaFile}`);
  }
}

for (const name of fs.readdirSync(path.join(root, "fixtures")).filter((n) => n.startsWith("gateway-") && n.endsWith(".json"))) {
  validate("contracts/gateway-messages.schema.json", `fixtures/${name}`);
}

for (const name of fs.readdirSync(path.join(root, "fixtures/invalid")).filter((n) => n.endsWith(".json"))) {
  reject("contracts/gateway-messages.schema.json", `fixtures/invalid/${name}`);
}

for (const channel of ["iflytek", "open"]) {
  for (const asset of ["demo-dev.json", "demo-full.json", "demo-offline.json"]) {
    validate("contracts/config.schema.json", `../AutoVoice/app/src/${channel}/assets/${asset}`);
  }
}

for (const name of fs.readdirSync(path.join(root, "fixtures/config"))) {
  validate("contracts/config.schema.json", `fixtures/config/${name}`);
}
for (const name of fs.readdirSync(path.join(root, "fixtures/invalid-config"))) {
  reject("contracts/config.schema.json", `fixtures/invalid-config/${name}`);
}

const actionFixture = readJson("fixtures/gateway-reply-action.json");
validate("contracts/intent.schema.json", "fixtures/gateway-reply-action.json#payload.intent", actionFixture.payload.intent);

const actionWithoutSource = readJson("fixtures/gateway-reply-action-no-source.json");
validate("contracts/intent.schema.json", "fixtures/gateway-reply-action-no-source.json#payload.intent",
  actionWithoutSource.payload.intent);

const bdSchema = readJson("contracts/business-dialogue.schema.json");
const bdDefValidators = new Map();
function getBusinessDialogueValidator(kind) {
  let check = bdDefValidators.get(kind);
  if (!check) {
    check = ajv.getSchema(`${bdSchema.$id}#/$defs/${kind}`);
    if (!check) {
      throw new Error(`Unknown business-dialogue $defs kind: ${kind}`);
    }
    bdDefValidators.set(kind, check);
  }
  return check;
}

for (const bdFile of ["fixtures/business-dialogue-wire-v1.json", "fixtures/business-dialogue-ordered-trip-v1.json"]) {
  const cases = readJson(bdFile);
  for (const item of cases) {
    // valid=false cases include cross-field semantic invariants (e.g. nextRevision == baseRevision + 1)
    // enforced by Java/Kotlin domain validators beyond JSON Schema; validate all valid=true wire cases here.
    if (!item.valid) continue;
    const check = getBusinessDialogueValidator(item.kind);
    if (!check(item.value)) {
      throw new Error(`${bdFile}#${item.id} (${item.kind}) failed validation:\n${ajv.errorsText(check.errors, { separator: "\n" })}`);
    }
  }
}

const gatewaySchema = readJson("contracts/gateway-messages.schema.json");
const schemaTypes = new Set(gatewaySchema.properties.type.enum);
const protocolMd = fs.readFileSync(path.join(root, "protocol.md"), "utf8");
const tableSection = protocolMd.split("## 2. 消息总览")[1]?.split("### 2.1")[0] ?? "";
const docTypes = new Set(
  Array.from(tableSection.matchAll(/^\|\s*`([a-z0-9_]+)`\s*\|/gm), (m) => m[1]),
);
const missingInDoc = [...schemaTypes].filter((t) => !docTypes.has(t));
const extraInDoc = [...docTypes].filter((t) => !schemaTypes.has(t));
if (missingInDoc.length > 0 || extraInDoc.length > 0) {
  throw new Error(
    `shared/protocol.md §2 message table drifted from gateway-messages.schema.json: missing=${missingInDoc.join(",") || "none"}, extra=${extraInDoc.join(",") || "none"}`,
  );
}

// AC-TEST-2: real VoiceGatewayHandler recordings must obey both the gateway schema and the
// per-scenario semantic expectations. These checks run without Gradle; the dedicated CI job
// additionally regenerates the recordings through the handler and compares them with these files.
const protocolTranscripts = readTranscripts(path.join(root, "fixtures/protocol"));
const protocolErrors = validateTranscriptSet(protocolTranscripts, "fixtures/protocol");
if (protocolErrors.length > 0) throw new Error(protocolErrors.join("\n"));
for (const result of runTamperSelfTests(protocolTranscripts)) {
  if (!result.rejected || result.schemaRejected === result.schemaMustAccept) {
    throw new Error(`Protocol conformance tamper self-test unexpectedly passed: ${result.label}`);
  }
}

console.log("Schema validation passed for gateway fixtures, business-dialogue fixtures, protocol.md index, protocol conformance transcripts, demo configs, and canonical intent.");
