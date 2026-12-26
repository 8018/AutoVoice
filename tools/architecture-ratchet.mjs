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

export function checkOneWayRatchet(root, baseRef, fail, env = process.env) {
  let baseSize, baseFreeze, currSize, currFreeze;
  try {
    const git = (...args) => execFileSync("git", args, {
      cwd: root, env, encoding: "utf8", stdio: ["ignore", "pipe", "pipe"],
    }).trim();
    // Resolve once. A moving branch cannot supply a different baseline for each file.
    const commit = git("rev-parse", "--verify", "--end-of-options", `${baseRef}^{commit}`);
    const files = ["size-ratchet", "contracts-freeze"].map(name => `shared/architecture/${name}.json`);
    [baseSize, baseFreeze] = files.map(file => JSON.parse(git("show", `${commit}:${file}`)));
    [currSize, currFreeze] = files.map(file => JSON.parse(fs.readFileSync(path.join(root, file), "utf8")));
    validate(baseSize, baseFreeze);
    validate(currSize, currFreeze);
  } catch (error) {
    fail("ARCH-GUARD-R09", `Cannot compare architecture policy with ${baseRef}: ${error.message}`,
      "Fetch the target branch and supply a readable baseline commit with both valid architecture policies.");
    return;
  }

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
