#!/usr/bin/env node
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

const HERE = path.dirname(fileURLToPath(import.meta.url));
export const DEFAULT_ROOT = path.resolve(HERE, "..");

/** Every source that participates in AC-ARCH-5, relative to the repository root. */
export const SOURCES = Object.freeze({
  catalog: "shared/contracts/operations.json",
  operationId: "AutoVoice/business/api/src/main/kotlin/com/autovoice/business/api/OperationId.kt",
  localCommandRules:
    "AutoVoice/engine/local-command-rules/src/main/kotlin/com/autovoice/localcommandrules/LocalCommandRules.kt",
  deviceCommands: "AutoVoice/voice-core/src/main/kotlin/com/autovoice/voicecore/DeviceCommand.kt",
  devicePriority: "AutoVoice/voice-core/src/main/kotlin/com/autovoice/voicecore/Messages.kt",
  deviceActionCatalog:
    "AutoVoiceServer/contracts-skill/src/main/java/com/autovoice/server/contracts/skill/DeviceActionCatalog.java",
  vehicleAgentTools:
    "AutoVoiceServer/business-catalog/src/main/java/com/autovoice/server/businesscatalog/VehicleAgentTools.java",
  speakTexts:
    "AutoVoiceServer/business-catalog/src/main/java/com/autovoice/server/businesscatalog/SpeakTexts.java",
  cloudPriority:
    "AutoVoiceServer/arbitration/src/main/java/com/autovoice/server/arbitration/CandidateRules.java",
  cloudAirConGate:
    "AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/SegmentPipeline.java",
});

/** priorityClass -> membership in the two arbitration admission whitelists. */
export const PRIORITY_CLASSES = Object.freeze({
  standard: Object.freeze({ device: false, cloud: false }),
  device_priority: Object.freeze({ device: true, cloud: false }),
  cloud_priority: Object.freeze({ device: false, cloud: true }),
  device_and_cloud_priority: Object.freeze({ device: true, cloud: true }),
});

export class OperationsConsistencyError extends Error {
  constructor(issues) {
    super(issues.join("\n"));
    this.name = "OperationsConsistencyError";
    this.issues = issues;
  }
}

function sourcePath(rootDir, key) {
  return path.join(rootDir, ...SOURCES[key].split("/"));
}

function readSource(rootDir, key) {
  const file = sourcePath(rootDir, key);
  if (!fs.existsSync(file)) throw new Error(`missing source ${SOURCES[key]}`);
  return fs.readFileSync(file, "utf8");
}

function readJson(rootDir, key) {
  try {
    return JSON.parse(readSource(rootDir, key));
  } catch (error) {
    throw new Error(`cannot parse ${SOURCES[key]}: ${error.message}`);
  }
}

function sorted(values) {
  return [...new Set(values)].sort();
}

function reportSetDiff(issues, label, actual, expected) {
  const actualSet = new Set(actual);
  const expectedSet = new Set(expected);
  const missing = sorted([...expectedSet].filter((value) => !actualSet.has(value)));
  const unexpected = sorted([...actualSet].filter((value) => !expectedSet.has(value)));
  if (missing.length || unexpected.length) {
    issues.push(
      `${label}: catalog-only [${missing.join(", ")}]; source-only [${unexpected.join(", ")}]`,
    );
  }
}

/**
 * Reads the braces starting at the `{` at or after `from`. Strings, character literals and
 * comments are skipped so braces inside them cannot end a Java/Kotlin body early.
 */
function braceBlock(source, from, what) {
  const open = source.indexOf("{", from);
  if (open < 0) throw new Error(`cannot find body for ${what}`);
  let depth = 0;
  for (let index = open; index < source.length; index += 1) {
    const char = source[index];
    const next = source[index + 1];
    if (char === "/" && next === "/") {
      index = source.indexOf("\n", index + 2);
      if (index < 0) break;
      continue;
    }
    if (char === "/" && next === "*") {
      index = source.indexOf("*/", index + 2);
      if (index < 0) throw new Error(`unterminated block comment in ${what}`);
      index += 1;
      continue;
    }
    if (char === '"' || char === "'") {
      const quote = char;
      index += 1;
      while (index < source.length && source[index] !== quote) {
        if (source[index] === "\\") index += 1;
        index += 1;
      }
      if (index >= source.length) throw new Error(`unterminated literal in ${what}`);
      continue;
    }
    if (char === "{") depth += 1;
    if (char === "}") {
      depth -= 1;
      if (depth === 0) return source.slice(open + 1, index);
    }
  }
  throw new Error(`unterminated body for ${what}`);
}

/** Device enum OperationId.kt -> the enum's wire ids (not enum member names). */
export function parseOperationIds(source) {
  const ids = [
    ...source.matchAll(/\b[A-Z][A-Z0-9_]*\("([a-z][a-z0-9_]*\.[a-z][a-z0-9_]*)"\)/g),
  ].map((match) => match[1]);
  if (ids.length === 0) throw new Error("no OperationId enum entries found");
  return sorted(ids);
}

/**
 * LocalCommandRules -> every (domain, intent) pair its tables and literal returns can emit.
 * Domain aliases are crossed with IntentRule intents; literal Intent(...) calls cover the
 * exit-dialogue and navigation-stop grammar. This is deliberately checked against actual
 * tables rather than a hand-maintained allow-list inside the verifier.
 */
export function parseLocalRuleOperations(source) {
  const result = new Set();

  const aliasStart = source.indexOf("val DOMAIN_ALIASES");
  const intentStart = source.indexOf("val INTENT_RULES");
  const intentEnd = source.indexOf("data class IntentRule");
  if (aliasStart < 0 || intentStart < 0 || intentEnd < 0 || !(aliasStart < intentStart && intentStart < intentEnd)) {
    throw new Error("cannot locate DOMAIN_ALIASES / INTENT_RULES tables");
  }
  const aliasBlock = source.slice(aliasStart, intentStart);
  const ruleBlock = source.slice(intentStart, intentEnd);
  const domains = [...aliasBlock.matchAll(/"([^"]+)"\s+to\s+"([^"]+)"/g)].map((match) => match[2]);
  const intents = [...ruleBlock.matchAll(/IntentRule\(\s*(?:intent\s*=\s*)?"([^"]+)"/g)].map(
    (match) => match[1],
  );
  if (domains.length === 0) throw new Error("DOMAIN_ALIASES produced no target domains");
  if (intents.length === 0) throw new Error("INTENT_RULES produced no intent rules");
  for (const domain of domains) {
    for (const intent of intents) result.add(`${domain}.${intent}`);
  }

  for (const match of source.matchAll(
    /\bIntent\(\s*(?:schemaVersion\s*=\s*)?"[^"]*"\s*,\s*"([^"]+)"\s*,\s*"([^"]+)"/g,
  )) {
    result.add(`${match[1]}.${match[2]}`);
  }
  for (const match of source.matchAll(
    /\bIntent\(\s*schemaVersion\s*=\s*"[^"]*"\s*,\s*domain\s*=\s*"([^"]+)"\s*,\s*intent\s*=\s*"([^"]+)"/g,
  )) {
    result.add(`${match[1]}.${match[2]}`);
  }
  return sorted(result);
}

// Read the entire expression up to the next declaration, including continuation lines.
function kotlinBooleanExpression(source, name) {
  const match = source.match(
    new RegExp(String.raw`\bfun\s+${name}\(\):\s*Boolean\s*=\s*([\s\S]*?)(?=\s*(?:fun\b|companion\b|\}|$))`),
  );
  if (!match) throw new Error(`cannot locate Kotlin boolean helper ${name}`);
  return match[1].trim().replace(/\s+/g, " ");
}

export function parseDevicePriority(source) {
  const code = source.replace(/\/\*[\s\S]*?\*\/|\/\/[^\n]*/g, " ");
  const legacy = code.match(/\bfun\s+(isWindowPower|isNavigationStop|isDialogueExit)\b/);
  if (legacy) throw new Error("obsolete Intent predicate " + legacy[1]);
  const expression = kotlinBooleanExpression(code, "isImmediateLocalCommand");
  if (expression === "false") return [];
  return sorted(expression.split(" || ").map(term => {
    const pair = /^\(domain == "(\w+)" && intent == "(\w+)"\)$/.exec(term);
    if (!pair) throw new Error("unknown priority expression: " + term);
    return pair[1] + "." + pair[2];
  }));
}

/** CandidateRules.isPriorityNluCommand(Intent) -> cloud NLU priority operation ids. */
export function parseCloudPriority(source) {
  const signature = /(?:private|public|protected)?\s*static\s+boolean\s+isPriorityNluCommand\s*\(\s*Intent\s+intent\s*\)\s*\{/g;
  const match = signature.exec(source);
  if (!match) throw new Error("cannot locate CandidateRules.isPriorityNluCommand(Intent)");
  let body = braceBlock(source, match.index + match[0].length - 1, "isPriorityNluCommand");
  body = body.replace(/^ *\/\/ (?:BEGIN|END) generated operations\r?$/gm, "");
  const operations = new Set();

  const pairPattern = /if\s*\(\s*"([^"]+)"\.equals\(intent\.domain\(\)\)\s*&&\s*"([^"]+)"\.equals\(intent\.intent\(\)\)\s*\)\s*return\s+([^;]+);/g;
  let consumed = body;
  for (const pair of body.matchAll(pairPattern)) {
    const [, domain, intent, expression] = pair;
    const trimmed = expression.trim();
    if (trimmed === "true" && !(domain === "navigation" && intent === "stop_navigation")) {
      operations.add(`${domain}.${intent}`);
    } else if (
      domain === "navigation" &&
      intent === "stop_navigation" &&
      trimmed === "hasEmptySlots(intent)" &&
      /private static boolean hasEmptySlots\(Intent intent\) \{\s*return intent\.slots\(\) != null && intent\.slots\(\)\.isEmpty\(\);\s*\}/.test(source)
    ) {
      operations.add(`${domain}.${intent}`);
    } else {
      throw new Error(`unrecognised priority branch for ${domain}.${intent}: ${trimmed}`);
    }
    consumed = consumed.replace(pair[0], "");
  }

  const domainDefault = consumed.match(
    /if\s*\(\s*!"([^"]+)"\.equals\(intent\.domain\(\)\)\s*\)\s*return\s+false\s*;\s*return\s+([^;]+);/,
  );
  if (!domainDefault) {
    throw new Error("cannot locate CandidateRules priority domain-default branch");
  }
  const [, domain, intentExpression] = domainDefault;
  const intents = [...intentExpression.matchAll(/"([^"]+)"\.equals\(intent\.intent\(\)\)/g)].map(
    (match) => match[1],
  );
  if (intents.length === 0) throw new Error("priority domain-default branch has no intent literals");
  for (const intent of intents) operations.add(`${domain}.${intent}`);
  consumed = consumed.replace(domainDefault[0], "");
  if (consumed.replace(/[\s;{}]/g, "") !== "") {
    throw new Error(`unrecognised code left in isPriorityNluCommand: ${consumed.trim()}`);
  }
  return sorted(operations);
}

/**
 * SegmentPipeline.CloudAudioGate.isAirConControl(Intent) -> the second cloud whitelist:
 * NLU air-condition commands that suppress the streaming S2S audio candidate.
 */
export function parseAirConGate(source) {
  const signature = /(?:private|public|protected)?\s*static\s+boolean\s+isAirConControl\s*\(\s*Intent\s+intent\s*\)\s*\{/;
  const match = signature.exec(source);
  if (!match) throw new Error("cannot locate SegmentPipeline.isAirConControl(Intent)");
  const body = braceBlock(source, match.index + match[0].length - 1, "isAirConControl");
  const domainMatch = body.match(/!"([^"]+)"\.equals\(intent\.domain\(\)\)/);
  if (!domainMatch) throw new Error("cannot find air-condition gate domain literal");
  const intents = [...body.matchAll(/"([^"]+)"\.equals\(intent\.intent\(\)\)/g)].map(
    (match) => match[1],
  );
  if (intents.length === 0) throw new Error("air-condition gate has no intent literals");
  return sorted(intents.map((intent) => `${domainMatch[1]}.${intent}`));
}

function javaStringLiteral(literal) {
  try {
    return JSON.parse(`"${literal}"`);
  } catch (error) {
    throw new Error(`cannot decode Java string literal: ${error.message}`);
  }
}

/**
 * VehicleAgentTools.java -> exposed FunctionTool names plus the operations its closed
 * car_control schema/validator and plan_travel argument schema accept.
 */
export function parseVehicleAgentTools(source) {
  const constants = new Map(
    [...source.matchAll(/public\s+static\s+final\s+String\s+(\w+)\s*=\s*"([^"]+)";/g)].map(
      (match) => [match[1], match[2]],
    ),
  );
  const definitionsSignature = /public\s+static\s+List<FunctionTool>\s+definitions\s*\(\s*\)\s*\{/;
  const definitionsMatch = definitionsSignature.exec(source);
  if (!definitionsMatch) throw new Error("cannot locate VehicleAgentTools.definitions()");
  const definitions = braceBlock(
    source,
    definitionsMatch.index + definitionsMatch[0].length - 1,
    "VehicleAgentTools.definitions",
  );
  const toolNames = [];
  for (const match of definitions.matchAll(/new\s+FunctionTool\(\s*([A-Za-z_]\w*|"[^"]+")/g)) {
    const token = match[1];
    if (token.startsWith('"')) toolNames.push(javaStringLiteral(token.slice(1, -1)));
    else if (constants.has(token)) toolNames.push(constants.get(token));
    else throw new Error(`unknown FunctionTool name token ${token}`);
  }
  if (toolNames.length === 0) throw new Error("VehicleAgentTools.definitions() exposed no tools");
  if (new Set(toolNames).size !== toolNames.length) throw new Error("duplicate FunctionTool definitions");

  const carSchemaMatch = source.match(
    /private\s+static\s+final\s+String\s+CAR_SCHEMA\s*=\s*"""\s*([\s\S]*?)"""\s*;/,
  );
  if (!carSchemaMatch) throw new Error("cannot locate CAR_SCHEMA text block");
  let carSchema;
  try {
    carSchema = JSON.parse(carSchemaMatch[1].trim());
  } catch (error) {
    throw new Error(`CAR_SCHEMA is not valid JSON: ${error.message}`);
  }
  const schemaDomains = carSchema?.properties?.domain?.enum;
  const schemaActions = carSchema?.properties?.action?.enum;
  if (!Array.isArray(schemaDomains) || !Array.isArray(schemaActions)) {
    throw new Error("CAR_SCHEMA must enumerate domain and action");
  }

  const validatorSignature = /public\s+static\s+boolean\s+validWindowCommand\s*\(\s*Arguments\s+args\s*\)\s*\{/;
  const validatorMatch = validatorSignature.exec(source);
  if (!validatorMatch) throw new Error("cannot locate VehicleAgentTools.validWindowCommand(Arguments)");
  const validator = braceBlock(
    source,
    validatorMatch.index + validatorMatch[0].length - 1,
    "VehicleAgentTools.validWindowCommand",
  );
  const validatorDomains = [
    ...validator.matchAll(/"([^"]+)"\.equals\(args\.domain\(\)\)/g),
  ].map((match) => match[1]);
  const validatorActions = [...validator.matchAll(/"([^"]+)"\.equals\(action\)/g)].map(
    (match) => match[1],
  );
  const projection = /return\s+new\s+Arguments\(\s*args\.path\("domain"\)\.asText\(""\),\s*args\.path\("action"\)\.asText\(""\),\s*args\.size\(\)\s*\);/;
  if (!projection.test(source) || !validator.includes("String action = args.action();")) {
    throw new Error("car_control must preserve domain, action and actual argument count");
  }
  if (!validator.includes("args.size() == 2")) {
    throw new Error("validWindowCommand no longer enforces its closed two-field arguments");
  }
  if (sorted(schemaDomains).join(",") !== sorted(validatorDomains).join(",")) {
    throw new Error("CAR_SCHEMA domain enum and validWindowCommand domain disagree");
  }
  if (sorted(schemaActions).join(",") !== sorted(validatorActions).join(",")) {
    throw new Error("CAR_SCHEMA action enum and validWindowCommand actions disagree");
  }
  const carOperations = [];
  for (const domain of schemaDomains) {
    for (const action of schemaActions) carOperations.push(`${domain}.${action}`);
  }

  const planMatch = definitions.match(
    /new\s+FunctionTool\(\s*PLAN_TRAVEL[\s\S]*?,\s*"((?:\\.|[^"\\])*)"\s*,\s*ToolExecutionTraits\.APPROVED_COMMIT\s*\)/,
  );
  let planTravelSchema = null;
  if (planMatch) {
    planTravelSchema = JSON.parse(javaStringLiteral(planMatch[1]));
  }

  return {
    constants: Object.fromEntries(constants),
    toolNames: sorted(toolNames),
    carOperations: sorted(carOperations),
    planTravelSchema,
  };
}

/**
 * SpeakTexts.java -> branch labels of the operationId switch in speak(Intent). The selector
 * must be `intent.domain() + "." + intent.intent()`, so each case label is a catalog key.
 */
export function parseSpeakTemplateKeys(source) {
  const signature = /public\s+static\s+String\s+speak\s*\(\s*Intent\s+intent\s*\)\s*\{/;
  const match = signature.exec(source);
  if (!match) throw new Error("cannot locate SpeakTexts.speak(Intent)");
  const body = braceBlock(source, match.index + match[0].length - 1, "SpeakTexts.speak");
  if (
    !/String\s+operationId\s*=\s*intent\.domain\(\)\s*\+\s*"\."\s*\+\s*intent\.intent\(\)\s*;/.test(
      body,
    )
  ) {
    throw new Error("SpeakTexts.speak must select templates with operationId = domain + '.' + intent");
  }
  const switchMatch = /switch\s*\(\s*operationId\s*\)\s*\{/.exec(body);
  if (!switchMatch) throw new Error("cannot locate SpeakTexts operationId switch");
  const switchBlock = braceBlock(body, switchMatch.index + switchMatch[0].length - 1, "SpeakTexts switch");
  const keys = [...switchBlock.matchAll(/case\s+"([^"]+)"\s*->/g)].map((match) => match[1]);
  if (keys.length === 0) throw new Error("SpeakTexts operationId switch has no string cases");
  if (new Set(keys).size !== keys.length) throw new Error("SpeakTexts has duplicate case labels");
  return sorted(keys);
}

export function validateCatalog(catalog, issues) {
  if (!catalog || typeof catalog !== "object" || Array.isArray(catalog)) {
    throw new Error("operations.json must be an object with an operations array");
  }
  if (catalog.schemaVersion !== "1.0") {
    issues.push(`operations.json schemaVersion must be "1.0"`);
  }
  if (!Array.isArray(catalog.operations) || catalog.operations.length === 0) {
    throw new Error("operations.json operations must be a non-empty array");
  }
  const tool = catalog.deviceTool;
  const schema = tool?.parameters;
  if (tool?.name !== "car_control" || tool.executionTraits !== "APPROVED_COMMIT" ||
      typeof tool.description !== "string" || !tool.description.trim() || schema?.type !== "object" ||
      !["domain", "action"].every(key => {
        const field = schema.properties?.[key];
        return field?.type === "string" && Array.isArray(field.enum) && field.enum.length &&
          field.enum.every(value => typeof value === "string" && /^[a-z][a-z0-9_]*$/.test(value));
      }) ||
      JSON.stringify(schema.required) !== '["domain","action"]') {
    issues.push("invalid device tool metadata");
  }
  const requiredStrings = [
    "operationId",
    "domain",
    "intent",
    "priorityClass",
    "speakTemplateKey",
  ];
  const seen = new Set();
  const valid = [];
  for (const [index, entry] of catalog.operations.entries()) {
    const where = `operations[${index}]`;
    if (!entry || typeof entry !== "object" || Array.isArray(entry)) {
      issues.push(`${where} must be an object`);
      continue;
    }
    let ok = true;
    for (const field of requiredStrings) {
      if (typeof entry[field] !== "string" || entry[field].trim() === "") {
        issues.push(`${where}.${field} must be a non-empty string`);
        ok = false;
      }
    }
    if (!ok) continue;
    const id = entry.operationId;
    if (!/^[a-z][a-z0-9_]*$/.test(entry.domain) || !/^[a-z][a-z0-9_]*$/.test(entry.intent)) {
      issues.push(where + ": invalid operation identifier");
    }
    if (id !== `${entry.domain}.${entry.intent}`) {
      issues.push(`${where}.operationId (${id}) must equal ${entry.domain}.${entry.intent}`);
    }
    if (seen.has(id)) issues.push(`duplicate operationId ${id}`);
    seen.add(id);
    if (!Object.hasOwn(PRIORITY_CLASSES, entry.priorityClass)) {
      issues.push(
        `${id}: priorityClass ${entry.priorityClass} is not one of ${Object.keys(PRIORITY_CLASSES).join(", ")}`,
      );
    }
    if (typeof entry.businessOperation !== "boolean") {
      issues.push(`${id}: businessOperation must be boolean`);
    }
    if (id === "navigation.stop_navigation") {
      const phrases = entry.localPhrases;
      if (!entry.localRule || !Array.isArray(phrases) || !phrases.length ||
          phrases.some(p => typeof p !== "string" || !/^\p{Script=Han}+$/u.test(p)) ||
          new Set(phrases).size !== phrases.length) {
        issues.push(`${id}: invalid localPhrases`);
      }
    } else if (Object.hasOwn(entry, "localPhrases")) {
      issues.push(`${id}: unexpected localPhrases`);
    }
    if (typeof entry.localRule !== "boolean") {
      issues.push(`${id}: localRule must be boolean`);
    }
    if (!(entry.cloudTool === null || typeof entry.cloudTool === "string")) {
      issues.push(`${id}: cloudTool must be a string or null`);
    }
    if (!entry.slotsSchema || typeof entry.slotsSchema !== "object" || Array.isArray(entry.slotsSchema)) {
      issues.push(`${id}: slotsSchema must be a JSON Schema object`);
    } else {
      if (entry.slotsSchema.type !== "object") {
        issues.push(`${id}: slotsSchema.type must be "object" (canonical Intent.slots map)`);
      }
      const properties = entry.slotsSchema.properties;
      if (properties !== undefined && (typeof properties !== "object" || Array.isArray(properties))) {
        issues.push(`${id}: slotsSchema.properties must be an object`);
      }
      if (entry.slotsSchema.required !== undefined) {
        if (!Array.isArray(entry.slotsSchema.required)) {
          issues.push(`${id}: slotsSchema.required must be an array`);
        } else if (properties) {
          for (const slot of entry.slotsSchema.required) {
            if (!Object.hasOwn(properties, slot)) {
              issues.push(`${id}: required slot ${slot} is missing from properties`);
            }
          }
        }
      }
    }
    if (entry.speakTemplateKey !== id) {
      issues.push(`${id}: speakTemplateKey must equal operationId because SpeakTexts switches on operationId`);
    }
    valid.push(entry);
  }
  return valid;
}

/**
 * Verifies every AC-ARCH-5 source against the catalog. Throws OperationsConsistencyError with
 * every mismatch (and no process exit/child process) when drift is found.
 */
export function verifyOperationsConsistency(rootDir = DEFAULT_ROOT) {
  const root = path.resolve(rootDir);
  let catalog;
  try {
    catalog = readJson(root, "catalog");
  } catch (error) {
    throw new OperationsConsistencyError([error.message]);
  }
  const issues = [];
  const entries = validateCatalog(catalog, issues);
  if (entries.length === 0) throw new OperationsConsistencyError(issues);

  const ids = (predicate) => entries.filter(predicate).map((entry) => entry.operationId);
  const expectedBusiness = ids((entry) => entry.businessOperation === true);
  const expectedLocalRules = ids((entry) => entry.localRule === true);
  const expectedDevicePriority = ids((entry) => PRIORITY_CLASSES[entry.priorityClass]?.device === true);
  const expectedCloudPriority = ids((entry) => PRIORITY_CLASSES[entry.priorityClass]?.cloud === true);
  const expectedAirConGate = ids(
    (entry) => PRIORITY_CLASSES[entry.priorityClass]?.cloud === true && entry.domain === "climate",
  );
  const expectedSpeakKeys = entries.map((entry) => entry.speakTemplateKey);
  const expectedToolNames = ids((entry) => entry.cloudTool !== null).map(
    (id) => entries.find((entry) => entry.operationId === id).cloudTool,
  );
  const expectedCarOperations = ids((entry) => entry.cloudTool === "car_control");

  const check = (label, run) => {
    try {
      run();
    } catch (error) {
      issues.push(`${label}: ${error.message}`);
    }
  };

  check("OperationId.kt", () => {
    reportSetDiff(
      issues,
      "OperationId.kt ids vs catalog.businessOperation=true",
      parseOperationIds(readSource(root, "operationId")),
      expectedBusiness,
    );
  });
  check("LocalCommandRules.kt", () => {
    reportSetDiff(
      issues,
      "LocalCommandRules.kt emitted pairs vs catalog.localRule=true",
      parseLocalRuleOperations(readSource(root, "localCommandRules")),
      expectedLocalRules,
    );
  });
  check("DeviceCommand.kt", () => {
    const source = readSource(root, "deviceCommands").replace(/\/\*[\s\S]*?\*\/|\/\/[^\n]*/g, " ");
    const matcher = source.match(/\bfun\s+matches\(input: Intent\): Boolean =\s*([^}]+)\}/);
    if (matcher?.[1].trim() !== "input.domain == domain && input.intent == action") {
      throw new Error("unexpected DeviceCommand.matches predicate");
    }
    const pairs = [...source.matchAll(/^\s*([A-Z0-9_]+)\("(\w+)", "(\w+)"\)[,;]\s*$/gm)];
    const ids = pairs.map(([, name, domain, intent]) => {
      if (name !== (domain + "_" + intent).toUpperCase()) throw new Error("incorrect command " + name);
      return domain + "." + intent;
    });
    reportSetDiff(issues, "DeviceCommand vs localRule", ids, expectedLocalRules);
    const phrases = source.match(/^\s*val STOP_NAVIGATION_COMMANDS = setOf\((.*)\)\s*$/m);
    const expected = entries.find(e => e.operationId === "navigation.stop_navigation")?.localPhrases;
    if (!phrases || JSON.stringify(JSON.parse("[" + phrases[1] + "]")) !== JSON.stringify(expected)) {
      throw new Error("STOP_NAVIGATION_COMMANDS differs from localPhrases");
    }
  });
  check("Messages.kt device priority", () => {
    reportSetDiff(
      issues,
      "Messages.kt isImmediateLocalCommand vs catalog device priority classes",
      parseDevicePriority(readSource(root, "devicePriority")),
      expectedDevicePriority,
    );
  });
  check("CandidateRules.java cloud priority", () => {
    reportSetDiff(
      issues,
      "CandidateRules.isPriorityNluCommand vs catalog cloud priority classes",
      parseCloudPriority(readSource(root, "cloudPriority")),
      expectedCloudPriority,
    );
  });
  check("SegmentPipeline.java cloud air-condition gate", () => {
    reportSetDiff(
      issues,
      "SegmentPipeline.isAirConControl vs catalog cloud-priority climate operations",
      parseAirConGate(readSource(root, "cloudAirConGate")),
      expectedAirConGate,
    );
  });
  for (const key of ["vehicleAgentTools", "deviceActionCatalog"]) {
    check(key + " device tool metadata", () => {
      const source = readSource(root, key);
      const name = source.match(/String CAR_CONTROL = "([^"]+)";/)?.[1];
      const description = source.match(/String CAR_DESCRIPTION = "((?:\\.|[^"\\])*)";/)?.[1];
      const traits = source.match(/CAR_TRAITS = ToolExecutionTraits\.(\w+);/)?.[1];
      const schema = source.match(/String CAR_SCHEMA = """([\s\S]*?)"""/)?.[1];
      const expected = catalog.deviceTool;
      if (!source.includes("new FunctionTool(CAR_CONTROL, CAR_DESCRIPTION, CAR_SCHEMA, CAR_TRAITS)") ||
          name !== expected.name || javaStringLiteral(description) !== expected.description || traits !== expected.executionTraits ||
          JSON.stringify(JSON.parse(schema)) !== JSON.stringify(expected.parameters)) {
        throw new Error("device tool metadata differs from operations.json");
      }
    });
  }
  check("VehicleAgentTools.java", () => {
    const tools = parseVehicleAgentTools(readSource(root, "vehicleAgentTools"));
    reportSetDiff(
      issues,
      "VehicleAgentTools.definitions() tool names vs catalog.cloudTool",
      tools.toolNames,
      expectedToolNames,
    );
    reportSetDiff(
      issues,
      "VehicleAgentTools car_control domain/action schema vs catalog.cloudTool=car_control",
      tools.carOperations,
      expectedCarOperations,
    );
    const travel = entries.find((entry) => entry.operationId === "travel.plan_guide");
    if (travel?.cloudTool === "plan_travel") {
      if (!tools.planTravelSchema) {
        issues.push("VehicleAgentTools plan_travel tool schema could not be located");
        return;
      }
      const tool = tools.planTravelSchema;
      const schema = travel.slotsSchema;
      reportSetDiff(
        issues,
        "VehicleAgentTools plan_travel argument names vs catalog travel slot properties",
        Object.keys(tool?.properties ?? {}),
        Object.keys(schema?.properties ?? {}),
      );
      reportSetDiff(
        issues,
        "VehicleAgentTools plan_travel required arguments vs catalog travel required slots",
        tool?.required ?? [],
        schema?.required ?? [],
      );
      const city = tool?.properties?.city;
      const days = tool?.properties?.days;
      const slot = (name) => schema?.properties?.[name];
      reportSetDiff(issues, "plan_travel required arguments", tool?.required ?? [], ["city", "days"]);
      for (const name of ["city", "days"]) {
        reportSetDiff(issues, `plan_travel ${name} required fields`, slot(name)?.required ?? [], ["type", "value"]);
      }
      const cityValue = slot("city")?.properties?.value;
      if (city?.type !== "string" || city.type !== slot("city")?.properties?.type?.const
          || city.type !== cityValue?.type || city.minLength !== 1 || city.maxLength !== 30
          || city.minLength !== cityValue?.minLength || city.maxLength !== cityValue?.maxLength) {
        issues.push("VehicleAgentTools plan_travel city type/length disagrees with catalog city slot schema");
      }
      const daysValue = slot("days")?.properties?.value;
      if (slot("days")?.properties?.type?.const !== "number"
          || days?.type !== "integer" || days.type !== daysValue?.type
          || days.minimum !== 1 || days.maximum !== 3
          || days.minimum !== daysValue?.minimum || days.maximum !== daysValue?.maximum) {
        issues.push("VehicleAgentTools plan_travel days type or bounds disagree with catalog days slot schema");
      }
    }
  });
  check("SpeakTexts.java", () => {
    reportSetDiff(
      issues,
      "SpeakTexts.speak operationId cases vs catalog.speakTemplateKey",
      parseSpeakTemplateKeys(readSource(root, "speakTexts")),
      expectedSpeakKeys,
    );
  });

  if (issues.length > 0) throw new OperationsConsistencyError(issues);
  return {
    catalog: SOURCES.catalog,
    operationCount: entries.length,
    operations: entries.map((entry) => entry.operationId),
    businessOperations: sorted(expectedBusiness),
    localRuleOperations: sorted(expectedLocalRules),
    devicePriority: sorted(expectedDevicePriority),
    cloudPriority: sorted(expectedCloudPriority),
    cloudAirConGate: sorted(expectedAirConGate),
    cloudTools: sorted(expectedToolNames),
    speakTemplates: sorted(expectedSpeakKeys),
  };
}

function parseArgs(argv) {
  let root = DEFAULT_ROOT;
  for (let index = 0; index < argv.length; index += 1) {
    const arg = argv[index];
    if (arg === "--root") {
      if (!argv[index + 1]) throw new Error("--root requires a directory");
      root = path.resolve(argv[index + 1]);
      index += 1;
    } else if (arg.startsWith("--root=")) {
      root = path.resolve(arg.slice("--root=".length));
    } else {
      throw new Error(`unknown argument: ${arg}`);
    }
  }
  return root;
}

function main() {
  const result = verifyOperationsConsistency(parseArgs(process.argv.slice(2)));
  console.log(
    `operations consistency OK: ${result.operationCount} operations; ` +
      `business=${result.businessOperations.length}, localRules=${result.localRuleOperations.length}, ` +
      `devicePriority=${result.devicePriority.length}, cloudPriority=${result.cloudPriority.length}, ` +
      `cloudAirConGate=${result.cloudAirConGate.length}, cloudTools=${result.cloudTools.length}, ` +
      `speakTemplates=${result.speakTemplates.length}`,
  );
  console.log(`  operations: ${result.operations.join(", ")}`);
}

const invokedPath = process.argv[1] ? path.resolve(process.argv[1]) : "";
if (invokedPath && invokedPath.toLowerCase() === fileURLToPath(import.meta.url).toLowerCase()) {
  try {
    main();
  } catch (error) {
    if (error instanceof OperationsConsistencyError) {
      console.error(`operations consistency FAILED (${error.issues.length} issue(s)):`);
      for (const issue of error.issues) console.error(` - ${issue}`);
    } else {
      console.error(`operations consistency FAILED: ${error.stack ?? error}`);
    }
    process.exitCode = 1;
  }
}
