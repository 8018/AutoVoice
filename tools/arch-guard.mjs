#!/usr/bin/env node
/**
 * Unified cross-Agent architecture guard runner for AutoVoice.
 * Works identically on Windows and Linux for Claude Code, Codex, DeepSeek Harness, and Antigravity.
 *
 * Usage:
 *   node tools/arch-guard.mjs --quick [--check-ratchet]
 *   node tools/arch-guard.mjs --full [--check-ratchet]
 */
import { execFileSync } from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const IS_WIN = process.platform === "win32";

const args = new Set(process.argv.slice(2));
const mode = args.has("--full") ? "full" : "quick";
const checkRatchet = args.has("--check-ratchet");
const allowLoosen = process.env.ARCH_GUARD_ALLOW_LOOSEN === "1";

const failures = [];

function fail(code, message, remediation) {
  failures.push(`[${code}] ${message}\n  Remediation: ${remediation}`);
}

function runCmd(cmd, cmdArgs, options = {}) {
  const env = { ...process.env, ...(options.env || {}) };
  execFileSync(cmd, cmdArgs, {
    cwd: options.cwd || ROOT,
    env,
    stdio: options.silent ? "pipe" : "inherit",
    shell: options.shell || false,
  });
}

function detectPython() {
  for (const candidate of IS_WIN ? ["python", "python3"] : ["python3", "python"]) {
    try {
      execFileSync(candidate, ["--version"], { stdio: "ignore" });
      return candidate;
    } catch {
      // try next
    }
  }
  return null;
}

function detectJavaHome() {
  if (process.env.JAVA_HOME && fs.existsSync(path.join(process.env.JAVA_HOME, "bin", IS_WIN ? "java.exe" : "java"))) {
    return process.env.JAVA_HOME;
  }
  if (IS_WIN) {
    const jdksDir = path.join(os.homedir(), ".jdks");
    if (fs.existsSync(jdksDir)) {
      const dirs = fs.readdirSync(jdksDir).filter((d) => d.includes("21")).sort().reverse();
      for (const d of dirs) {
        const candidate = path.join(jdksDir, d);
        if (fs.existsSync(path.join(candidate, "bin", "java.exe"))) return candidate;
      }
    }
    const studioJbr = "C:\\Program Files\\Android\\Android Studio\\jbr";
    if (fs.existsSync(path.join(studioJbr, "bin", "java.exe"))) return studioJbr;
  }
  return process.env.JAVA_HOME || "";
}

function walkSourceFiles(dir, out = []) {
  if (!fs.existsSync(dir)) return out;
  const skipDirs = new Set(["build", "node_modules", ".gradle", ".kotlin", ".idea", "coverage", "__pycache__"]);
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    if (skipDirs.has(entry.name)) continue;
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) {
      walkSourceFiles(full, out);
    } else if (entry.isFile()) {
      const rel = path.relative(ROOT, full).replaceAll("\\", "/");
      if (!/\.(kt|java|ts|tsx|py)$/.test(rel)) continue;
      if (/\/src\/(test|androidTest|testFixtures|testAmap)\//.test(rel)) continue;
      if (/(\.test\.|Test\.kt$|Test\.java$|Tests\.kt$|Tests\.java$)/.test(rel)) continue;
      out.push({ full, rel });
    }
  }
  return out;
}

function checkSizeRatchet() {
  const ratchetPath = path.join(ROOT, "shared/architecture/size-ratchet.json");
  const ratchet = JSON.parse(fs.readFileSync(ratchetPath, "utf8"));
  const defaultMax = ratchet.defaultMaxLines;
  const d6Targets = new Set([
    "NavigationResolution.java", "NavigationToolPayloadMapper.java", "NavigationProposalAdapter.java",
    "NavigationCandidatePolicy.java", "RuntimePlatformFeed.java", "ReleaseTransitions.java", "ReleaseProjection.java",
    "GatewayTurnCoordinator.java", "McpSkillRegistry.java", "NavigationToolFacade.java",
    "TelemetryV2QueryService.java", "SkillPlatformService.java", "SkillPlatformStore.java",
    "SkillPlatformEvaluation.java", "SkillPlatformReleaseCoordinator.java",
    "ReleaseProjection.java", "ReleaseTransitions.java", "TelemetryV2TurnQueries.java",
    "McpSessionPool.java", "SkillPlatformSyncLoop.java",
  ]);
  const exemptions = ratchet.exemptions || {};
  const seen = new Set();

  const files = [
    ...walkSourceFiles(path.join(ROOT, "AutoVoice")),
    ...walkSourceFiles(path.join(ROOT, "AutoVoiceServer")),
  ];

  for (const { full, rel } of files) {
    const content = fs.readFileSync(full, "utf8");
    const lines = content.length === 0 ? 0 : content.split(/\r?\n/).length;
    const limit = Object.hasOwn(exemptions, rel) ? exemptions[rel] :
      d6Targets.has(path.basename(rel)) ? Math.min(600, defaultMax) : defaultMax;
    if (Object.hasOwn(exemptions, rel)) seen.add(rel);
    if (lines > limit) {
      fail(
        "ARCH-GUARD-R01",
        `${rel} has ${lines} lines (limit ${limit}).`,
        "Split responsibilities into smaller cohesive classes instead of growing large files or raising size-ratchet.json.",
      );
    }
  }

  for (const rel of Object.keys(exemptions)) {
    if (!seen.has(rel) && !fs.existsSync(path.join(ROOT, rel))) {
      fail(
        "ARCH-GUARD-R02",
        `Stale exemption in shared/architecture/size-ratchet.json: ${rel} no longer exists.`,
        "Remove the deleted file from shared/architecture/size-ratchet.json.",
      );
    }
  }
}

function checkNoCrossDirSourceMounts() {
  const roots = [path.join(ROOT, "AutoVoice"), path.join(ROOT, "AutoVoiceServer"), path.join(ROOT, "shared")];
  const skip = new Set(["build", "node_modules", ".gradle", ".kotlin", ".idea"]);
  // Resource roots may share fixtures. Java/Kotlin sources must be owned by a build.
  const forbidden = /\b(?:java|kotlin)\s*(?:\.|\{)\s*(?:srcDirs?|setSrcDirs)\s*\([^)]*?["']\.\.[\\/]/;
  function scan(dir) {
    if (!fs.existsSync(dir)) return;
    for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
      if (skip.has(entry.name)) continue;
      const full = path.join(dir, entry.name);
      if (entry.isDirectory()) scan(full);
      else if (entry.name === "build.gradle.kts") {
        const text = fs.readFileSync(full, "utf8");
        if (forbidden.test(text)) {
          const rel = path.relative(ROOT, full).replaceAll("\\", "/");
          fail(
            "ARCH-GUARD-B01",
            `Cross-directory source mount detected in ${rel}.`,
            "Share JVM code via Gradle composite build (includeBuild(\"../shared\")) instead of mounting ../../shared source directories.",
          );
        }
      }
    }
  }
  roots.forEach(scan);
}

function checkNoCommittedWebBundles() {
  const forbiddenDirs = [
    "AutoVoiceServer/telemetry/src/main/resources/static/telemetry",
    "AutoVoiceServer/skill-manager/src/main/resources/static/skill-manager",
  ];
  for (const relDir of forbiddenDirs) {
    const fullDir = path.join(ROOT, relDir);
    if (!fs.existsSync(fullDir)) continue;
    const files = fs.readdirSync(fullDir).filter((f) => !f.startsWith("."));
    if (files.length > 0) {
      fail(
        "ARCH-GUARD-W03",
        `Compiled web bundle files found in ${relDir}: ${files.join(", ")}.`,
        "Built frontend bundles must output to build/generated-web-resources/ at package time and never be committed under src/main/resources/static.",
      );
    }
  }
}

function readGitJson(ref, relPath) {
  try {
    const raw = execFileSync("git", ["show", `${ref}:${relPath}`], { cwd: ROOT, stdio: ["ignore", "pipe", "ignore"] }).toString("utf8");
    return JSON.parse(raw);
  } catch {
    return null;
  }
}

function checkOneWayRatchetAgainstBase() {
  if (allowLoosen) return;
  const baseRef = process.env.ARCH_GUARD_BASE_REF || "origin/dev";

  const baseSize = readGitJson(baseRef, "shared/architecture/size-ratchet.json");
  if (baseSize) {
    const currSize = JSON.parse(fs.readFileSync(path.join(ROOT, "shared/architecture/size-ratchet.json"), "utf8"));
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
  }

  const baseFreeze = readGitJson(baseRef, "shared/architecture/contracts-freeze.json");
  if (baseFreeze) {
    const currFreeze = JSON.parse(fs.readFileSync(path.join(ROOT, "shared/architecture/contracts-freeze.json"), "utf8"));
    if (currFreeze.maxTotalContractsTypes > baseFreeze.maxTotalContractsTypes) {
      fail(
        "ARCH-GUARD-R13",
        `contracts-freeze.json maxTotalContractsTypes was loosened (${baseFreeze.maxTotalContractsTypes} -> ${currFreeze.maxTotalContractsTypes}).`,
        "Do not expand :contracts freeze limits.",
      );
    }
    for (const listKey of [
      "allowedConcreteContractClasses",
      "allowedServerSplitPackages",
      "allowedAndroidSplitPackages",
      "allowedAndroidUiProtocolFiles",
    ]) {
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
}

console.log(`=== AutoVoice Architecture Guard (${mode}) ===`);

try {
  runCmd("node", ["shared/verify-operations-consistency.mjs"]);
  runCmd("node", ["shared/generate-operations.mjs", "--check"]);
} catch (err) {
  fail("ARCH-GUARD-C01", `Operations catalog consistency failed: ${err.message}`, "Run 'node shared/generate-operations.mjs --write' and align operations.json.");
}

const python = detectPython();
if (!python) {
  fail("ARCH-GUARD-C02", "Python 3 not found in PATH.", "Install Python 3 to verify telemetry-schema.yaml bindings.");
} else {
  try {
    runCmd(python, ["-B", "-c", "import external_corpus"], { cwd: path.join(ROOT, "AutoVoiceServer/content-safety/eval") });
  } catch (err) {
    fail("ARCH-GUARD-C04", 'Content safety corpus import failed: ' + err.message, "Check shared content-safety source paths.");
  }
  try {
    runCmd(python, ["-B", "tools/telemetry_schema/check_or_gen.py", "--check"]);
  } catch (err) {
    fail("ARCH-GUARD-C03", `Telemetry schema v2 binding drift: ${err.message}`, "Run 'python3 -B tools/telemetry_schema/check_or_gen.py --write'.");
  }
}

checkNoCrossDirSourceMounts();
checkNoCommittedWebBundles();
checkSizeRatchet();
if (checkRatchet) {
  checkOneWayRatchetAgainstBase();
}

if (mode === "full") {
  const javaHome = detectJavaHome();
  const javaEnv = javaHome ? { JAVA_HOME: javaHome, PATH: `${path.join(javaHome, "bin")}${path.delimiter}${process.env.PATH}` } : {};
  const gradlew = IS_WIN ? "gradlew.bat" : "./gradlew";

  try {
    runCmd(gradlew, ["verifyServerModuleBoundaries", ":app:test", "--tests", "com.autovoice.server.app.ServerArchitectureGuardTest",
      "--tests", "com.autovoice.server.app.ServerPublicApiTest",
      ":skill-mcp:test", "--tests", "com.autovoice.server.skillmcp.RegistryLifecycleTest",
      "--tests", "com.autovoice.server.skillmcp.PlatformReleaseIdentityTest",
      "--tests", "com.autovoice.server.skillmcp.SkillPlatformClientTest",
      ":contracts-invite:test", "--tests", "com.autovoice.server.contracts.invite.ProviderPricingTest",
      ":skill-manager:test", "--tests", "com.autovoice.server.skillmanager.PlatformArchitectureTest",
      "--tests", "com.autovoice.server.skillmanager.ReleaseTransitionsTest",
      "--tests", "com.autovoice.server.skillmanager.SkillPlatformV1Test.active*",
      "--tests", "com.autovoice.server.skillmanager.SkillPlatformV1Test.feedRead*",
      "--tests", "com.autovoice.server.skillmanager.SkillPlatformV1Test.freshRuntime*",
      "--tests", "com.autovoice.server.skillmanager.SkillPlatformV1Test.allReceiptEntrypoints*",
      "--tests", "com.autovoice.server.skillmanager.SkillPlatformV1Test.recovery*",
      "--tests", "com.autovoice.server.skillmanager.SkillPlatformReleaseTest.fullEvidenceGate*",
      "--tests", "com.autovoice.server.skillmanager.SkillPlatformV1Test.publishedVehicle*",
      "--tests", "com.autovoice.server.skillmanager.SkillPlatformReleaseTest.binaryUpgrade*",
      "--tests", "com.autovoice.server.skillmanager.SkillPlatformV1Test.activationRollsBackAndRetryRepairsLegacyPartialWrites",
      "--tests", "com.autovoice.server.skillmanager.SkillPlatformV1Test.retry*",
      "--tests", "com.autovoice.server.skillmanager.SkillPlatformV1Test.vehicleRollbackAndRecoveryUseCodeCatalogWithoutConnectionRows",
      ":contracts:test", "--tests", "com.autovoice.server.contracts.TtsProviderMeterTest", "--console=plain"], {
      cwd: path.join(ROOT, "AutoVoiceServer"),
      env: javaEnv,
      shell: IS_WIN,
    });
  } catch (err) {
    fail("ARCH-GUARD-S99", `Server architecture guard failed: ${err.message}`, "Inspect the Gradle/ArchUnit error above and fix the violating dependency or class.");
  }

  try {
    runCmd(gradlew, ["verifyArchitecture", ":app:testIflytekDebugUnitTest", "--tests", "com.autovoice.app.ClientArchitectureGuardTest",
      "--tests", "com.autovoice.app.navigation.NavigationEvidenceAdapterTest",
      ":business:test", "--tests", "com.autovoice.business.ContentEpochTest.retiredPortCannotUseAnotherLeasesEpoch",
      "--tests", "com.autovoice.business.ContentEpochTest.retiredTtsCannotSendOrLeaveWaitersOnSharedConnection",
      "--tests", "com.autovoice.business.navigation.NavigationEditCoordinatorTest",
      "--tests", "com.autovoice.business.navigation.NavigationTimingTest",
      "--tests", "com.autovoice.business.navigation.NavigationRouteVoiceCommandTest",
      "--tests", "com.autovoice.business.navigation.RoutePreparationTest",
      ":common:test", "--tests", "com.autovoice.common.GatewayStreamDecoderTest",
      ":tts:test", "--tests", "com.autovoice.tts.PcmReceptionTest", "-PuseIflytekStub=true", "--console=plain"], {
      cwd: path.join(ROOT, "AutoVoice"),
      env: javaEnv,
      shell: IS_WIN,
    });
  } catch (err) {
    fail("ARCH-GUARD-A99", `Android architecture guard failed: ${err.message}`, "Inspect the Gradle/ClientArchitectureGuardTest error above and fix the violating dependency or import.");
  }
}

if (failures.length > 0) {
  console.error(`\nArchitecture guard FAILED (${failures.length} issue(s)):`);
  for (const f of failures) console.error(` - ${f}`);
  process.exit(1);
}

console.log(`Architecture guard PASSED (${mode}).`);
