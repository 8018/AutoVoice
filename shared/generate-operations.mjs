#!/usr/bin/env node
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { DEFAULT_ROOT, PRIORITY_CLASSES, SOURCES, validateCatalog } from "./verify-operations-consistency.mjs";

// Reuse existing predicates only when their entire domain/intent group is selected.
function devicePredicate(entries) {
  const remaining = new Set(entries.map(e => e.operationId));
  const terms = [];
  for (const [helper, ...ids] of [
    ["isWindowPower", "window.power_on", "window.power_off"],
    ["isDialogueExit", "conversation.exit_dialogue"],
    ["isNavigationStop", "navigation.stop_navigation"],
  ]) {
    if (!ids.every(id => remaining.has(id))) continue;
    terms.push(helper + "()");
    ids.forEach(id => remaining.delete(id));
  }
  for (const { domain, intent, operationId } of entries) {
    if (remaining.has(operationId)) terms.push(`(domain == "${domain}" && intent == "${intent}")`);
  }
  return "    fun isImmediateLocalCommand(): Boolean = " + (terms.join(" || ") || "false");
}

function render(catalog) {
  const issues = [];
  const entries = validateCatalog(catalog, issues);
  if (issues.length) throw new Error(issues.join("\n"));
  const business = entries.filter(e => e.businessOperation);
  const names = business.map(e => e.operationId.replace(".", "_").toUpperCase());
  if (!names.length || new Set(names).size !== names.length) throw new Error("missing or duplicate enum names");
  const device = entries.filter(e => PRIORITY_CLASSES[e.priorityClass].device);
  const cloud = entries.filter(e => PRIORITY_CLASSES[e.priorityClass].cloud);
  const climate = cloud.filter(e => e.domain === "climate");
  const pairs = cloud.filter(e => e.domain !== "climate").map(e => {
    const result = e.operationId === "navigation.stop_navigation" ? "hasEmptySlots(intent)" : "true";
    return `        if ("${e.domain}".equals(intent.domain()) && "${e.intent}".equals(intent.intent())) return ${result};`;
  });
  if (!climate.length) throw new Error("missing cloud climate operations");
  const climateTerms = climate.map(e => `"${e.intent}".equals(intent.intent())`).join(" || ");
  return {
    operationId: business.map((e, i) => `    ${names[i]}("${e.operationId}")`).join(",\n") + ";",
    devicePriority: devicePredicate(device),
    cloudPriority: [
      ...pairs,
      '        if (!"climate".equals(intent.domain())) return false;',
      `        return ${climateTerms};`,
    ].join("\n"),
    cloudAirConGate: [
      '            if (intent == null || !"climate".equals(intent.domain())) return false;',
      `            return ${climateTerms};`,
    ].join("\n"),
  };
}

export function generateOperations(root = DEFAULT_ROOT, write = false) {
  const read = key => fs.readFileSync(path.join(root, SOURCES[key]), "utf8");
  const changes = new Map();
  for (const [key, content] of Object.entries(render(JSON.parse(read("catalog"))))) {
    const source = read(key);
    const markers = [...source.matchAll(/^ *(\/\/ (BEGIN|END) generated operations)\r?$/gm)];
    if (markers.length !== 2 || markers[0][2] !== "BEGIN" || markers[1][2] !== "END") {
      throw new Error(`invalid generation markers in ${SOURCES[key]}`);
    }
    const start = source.indexOf("\n", markers[0].index) + 1;
    const eol = source[start - 2] === "\r" ? "\r\n" : "\n";
    const next = source.slice(0, start) + content.replaceAll("\n", eol) + eol + source.slice(markers[1].index);
    if (next !== source) changes.set(SOURCES[key], next);
  }
  if (!write && changes.size) throw new Error(`generated operations drift: ${[...changes.keys()].join(", ")}. Run node shared/generate-operations.mjs --write`);
  for (const [file, next] of changes) fs.writeFileSync(path.join(root, file), next);
  return changes.size;
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const mode = process.argv[2];
  if (process.argv.length !== 3 || !["--check", "--write"].includes(mode)) {
    throw new Error("usage: node shared/generate-operations.mjs --check|--write");
  }
  console.log("Generated operation files changed:", generateOperations(DEFAULT_ROOT, mode === "--write"));
}
