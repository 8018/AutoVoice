import { execFileSync } from "node:child_process";
import fs from "node:fs";
import path from "node:path";

export const requiresRatchet = args => args.has("--full") || args.has("--check-ratchet");

const lists = [
  "allowedConcreteContractClasses",
  "allowedServerSplitPackages",
  "allowedAndroidSplitPackages",
  "allowedAndroidUiProtocolFiles",
];

function validate(size, freeze) {
  const limit = n => Number.isSafeInteger(n) && n > 0;
  if (!limit(size?.defaultMaxLines) || !size.exemptions || typeof size.exemptions !== "object"
      || Array.isArray(size.exemptions) || !Object.values(size.exemptions).every(limit)
      || !limit(freeze?.maxTotalContractsTypes) || !limit(freeze.maxNamedContractsTypes)
      || (Object.hasOwn(freeze, "maxContractClassFiles") && !limit(freeze.maxContractClassFiles))
      || !lists.every(k => Array.isArray(freeze[k]) && freeze[k].every(x => typeof x === "string"))) {
    throw new Error("invalid size or contract policy");
  }
}

const projectKeys = { android: "allowedCompileProjects", server: "allowedProjects" };
const optionalAllow = ["allowedExternalModules", "allowedExternalGroups"];
const switches = ["pureJdk", "rejectLocalLibraries"];

function validateGraph(graph) {
  const table = obj => obj && typeof obj === "object" && !Array.isArray(obj) &&
    Object.keys(obj).length > 0 && Object.keys(obj).every(key => key.startsWith(":"));
  const names = a => Array.isArray(a) && a.every(v => typeof v === "string" && v.trim() !== "");
  if (graph?.schemaVersion !== "1.0" || !table(graph.sharedConsumers)) throw new Error("invalid module graph");
  for (const [platform, projects] of Object.entries(projectKeys)) {
    const modules = graph[platform]?.modules;
    if (!table(modules)) throw new Error("invalid " + platform + " module table");
    for (const [id, spec] of Object.entries(modules)) {
      if (!names(spec?.[projects]) ||
          [...optionalAllow, "directConsumers", "forbiddenGroups"].some(k => Object.hasOwn(spec, k) && !names(spec[k])) ||
          switches.some(k => Object.hasOwn(spec, k) && typeof spec[k] !== "boolean")) {
        throw new Error("invalid module policy for " + platform + id);
      }
    }
    for (const [id, consumers] of Object.entries(graph.sharedConsumers)) {
      if (!names(consumers?.[platform])) throw new Error("invalid shared consumers for " + platform + id);
    }
  }
}

function compareModuleGraph(base, current, fail) {
  const violations = [];
  function rejectAdditions(label, before, after) {
    const allowed = new Set(before);
    for (const value of after) if (!allowed.has(value)) violations.push(label + " " + value);
  }
  for (const [platform, projects] of Object.entries(projectKeys)) {
    const modules = current[platform].modules;
    const checkRefs = (label, refs) => {
      for (const ref of refs) if (!Object.hasOwn(modules, ref)) violations.push(label + " missing module " + ref);
    };
    for (const [id, next] of Object.entries(modules)) {
      const label = platform + id;
      const prior = base[platform].modules[id];
      if (!prior) {
        violations.push("new module " + label);
        continue;
      }
      checkRefs(label, [...next[projects], ...(next.directConsumers ?? [])]);
      // S17 takes export grants from this list (none when absent), while removing
      // an existing list would also remove S26's declaration constraint.
      rejectAdditions(label + " added directConsumers", prior.directConsumers ?? [], next.directConsumers ?? []);
      if (Object.hasOwn(prior, "directConsumers") && !Object.hasOwn(next, "directConsumers")) {
        violations.push(label + " removed directConsumers");
      }
      for (const key of [projects, ...optionalAllow]) {
        // An absent optional allowlist is unrestricted. Removing it opens the boundary.
        if (!Object.hasOwn(prior, key)) continue;
        if (!Object.hasOwn(next, key)) violations.push(label + " removed " + key);
        else rejectAdditions(label + " added " + key, prior[key], next[key]);
      }
      rejectAdditions(label + " removed forbiddenGroups", next.forbiddenGroups ?? [], prior.forbiddenGroups ?? []);
      for (const key of switches) {
        if (prior[key] && !next[key]) violations.push(label + " disabled " + key);
      }
    }
    for (const [id, consumers] of Object.entries(current.sharedConsumers)) {
      const prior = base.sharedConsumers[id];
      checkRefs("shared" + id, consumers[platform]);
      if (!prior) violations.push("new shared module " + id);
      else rejectAdditions("shared" + id + " added " + platform + " consumer", prior[platform], consumers[platform]);
    }
  }
  if (violations.length) {
    fail("ARCH-GUARD-R15", [...new Set(violations)].join("; "),
      "Keep module permissions within the target branch policy. Use existing ports or review the architecture change separately.");
  }
}

export function checkOneWayRatchet(root, baseRef, fail, env = process.env) {
  let baseSize, baseFreeze, baseGraph, currSize, currFreeze, currGraph;
  try {
    const git = (...args) => execFileSync("git", args, {
      cwd: root, env, encoding: "utf8", stdio: ["ignore", "pipe", "pipe"],
    }).trim();
    // Resolve once. A moving branch cannot supply a different baseline for each file.
    const commit = git("rev-parse", "--verify", "--end-of-options", `${baseRef}^{commit}`);
    const files = ["size-ratchet", "contracts-freeze", "module-graph"].map(name => `shared/architecture/${name}.json`);
    [baseSize, baseFreeze, baseGraph] = files.map(file => JSON.parse(git("show", `${commit}:${file}`)));
    [currSize, currFreeze, currGraph] = files.map(file => JSON.parse(fs.readFileSync(path.join(root, file), "utf8")));
    validate(baseSize, baseFreeze);
    validate(currSize, currFreeze);
    validateGraph(baseGraph);
    validateGraph(currGraph);
  } catch (error) {
    fail("ARCH-GUARD-R09", `Cannot compare architecture policy with ${baseRef}: ${error.message}`,
      "Fetch the target branch and supply a readable baseline commit with all three valid architecture policies.");
    return;
  }

  compareModuleGraph(baseGraph, currGraph, fail);
  if (currSize.defaultMaxLines > baseSize.defaultMaxLines) {
    fail(
      "ARCH-GUARD-R10",
      `size-ratchet.json defaultMaxLines was loosened (${baseSize.defaultMaxLines} -> ${currSize.defaultMaxLines}).`,
      "Ratchet limits are one-way (may only decrease). Revert the threshold increase.",
    );
  }
  for (const [file, limit] of Object.entries(currSize.exemptions || {})) {
    const baseLimit = (baseSize.exemptions || {})[file];
    if (baseLimit === undefined) {
      fail(
        "ARCH-GUARD-R11",
        `New file size exemption added to size-ratchet.json: ${file} (${limit} lines).`,
        "Do not add new oversized-file exemptions; refactor the file below 800 lines.",
      );
    } else if (limit > baseLimit) {
      fail(
        "ARCH-GUARD-R12",
        `File size ceiling loosened for ${file} (${baseLimit} -> ${limit}).`,
        "Ratchet ceilings may only decrease.",
      );
    }
  }
  for (const key of ["maxTotalContractsTypes", "maxNamedContractsTypes", "maxContractClassFiles"]) {
    if (Object.hasOwn(baseFreeze, key) && (!Object.hasOwn(currFreeze, key) || currFreeze[key] > baseFreeze[key])) {
      fail(
        "ARCH-GUARD-R13",
        "contracts-freeze.json " + key + " was loosened (" + baseFreeze[key] + " -> " + currFreeze[key] + ").",
        "Do not remove or expand :contracts freeze limits.",
      );
    }
  }
  for (const listKey of lists) {
    const baseSet = new Set(baseFreeze[listKey] || []);
    const added = (currFreeze[listKey] || []).filter((item) => !baseSet.has(item));
    if (added.length > 0) {
      fail(
        "ARCH-GUARD-R14",
        `contracts-freeze.json ${listKey} added forbidden new exemption(s): ${added.join(", ")}.`,
        "Freeze lists are one-way and may only shrink. Fix the architecture violation in code.",
      );
    }
  }
}

// Separate entry point so the protected pre-A26 tests can still exercise the
// original three-policy ratchet without any candidate-only fixture files.
export function checkUsagePolicy(candidate, base) {
  for (const rows of [candidate, base]) {
    if (!Array.isArray(rows) || new Set(rows).size !== rows.length || rows.some(row =>
      typeof row !== "string" || !/^(android|server)\/(:[\w-]+)+\/com\.autovoice(\.\w+)+\/com\.autovoice\.(safety\.ContentRules|protocol\.navigation\.NavigationWire)$/.test(row))) {
      throw Error("invalid shared usage policy");
    }
  }
  for (const item of candidate) if (!base.includes(item)) throw Error("added shared use: " + item);
}

export function checkSharedUsage(root, commit) {
  const file = "shared/architecture/shared-usage.json";
  const candidate = JSON.parse(fs.readFileSync(path.join(root, file), "utf8"));
  if (commit === "a0165bb62573674a4ecd8d63f626e8a15e1ff02d") {
    // Only this revision predates the inventory. Pin its reviewed callers;
    // the first change can remove callers but cannot grant new ones.
    const content = "com.autovoice.safety.ContentRules";
    const wire = "com.autovoice.protocol.navigation.NavigationWire";
    checkUsagePolicy(candidate, [
      "android/:app/com.autovoice.app.navigation/" + wire,
      "android/:app/com.autovoice.app/" + wire,
      "android/:business/com.autovoice.business/" + content,
      "android/:common/com.autovoice.common/" + wire,
      "android/:common/com.autovoice.gatewayclient/" + wire,
      "android/:engine/com.autovoice.voiceengine.arbiter/" + content,
      "android/:engine/com.autovoice.voiceengine.local/" + content,
      "android/:tts/com.autovoice.tts/" + content,
      "server/:app/com.autovoice.server.app/" + wire,
      "server/:app/com.autovoice.server.evaluation/" + wire,
      "server/:content-safety/com.autovoice.server.safety/" + content,
      "server/:gateway/com.autovoice.server.gateway/" + wire,
    ]);
  } else {
    checkUsagePolicy(candidate, JSON.parse(execFileSync("git", ["show", commit + ":" + file], { cwd: root })));
  }
}

// The first promotion from the pinned pre-guard main predates both families
// of policy. Keep its original R09–R15 base, and pin A23/A26/S28 independently.
export function policyTargets(commit) {
  return commit === "87987096efa6db62af672a649bbbfb5968e50c0b"
    ? { original: "f7bc04b4fe8516b2db6eba5fc047d08604a41169", inventory: "a0165bb62573674a4ecd8d63f626e8a15e1ff02d" }
    : { original: commit, inventory: commit };
}
