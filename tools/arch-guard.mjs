#!/usr/bin/env node
/**
 * Unified cross-Agent architecture guard runner for AutoVoice.
 * Works identically on Windows and Linux for Claude Code, Codex, DeepSeek Harness, and Antigravity.
 *
 * Usage:
 *   node tools/arch-guard.mjs --quick [--check-ratchet]
 *   node tools/arch-guard.mjs --full  (always compares against the Git baseline)
 */
import { execFileSync } from "node:child_process";
import { randomUUID } from "node:crypto";
import fs from "node:fs";
import { checkSizeRatchet } from "./source-size.mjs";
import { checkOneWayRatchet, requiresRatchet, checkSharedUsage, policyTargets } from "./architecture-ratchet.mjs";
import os from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const IS_WIN = process.platform === "win32";

const args = new Set(process.argv.slice(2));
const mode = args.has("--full") ? "full" : "quick";
const checkRatchet = requiresRatchet(args);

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

function checkNoCrossDirSourceMounts() {
  const roots = [path.join(ROOT, "AutoVoice"), path.join(ROOT, "AutoVoiceServer"), path.join(ROOT, "shared")];
  const skip = new Set(["build", "node_modules", ".gradle", ".kotlin", ".idea"]);
  // Literal mounts fail fast. The Gradle model also catches aliases and lazy providers.
  const forbidden = /\b(?:srcDirs?|setSrcDirs)\s*(?:\(|\+?=)\s*[^);]*?["']\.\.[\\/]/;
  function scan(dir) {
    if (!fs.existsSync(dir)) return;
    for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
      if (skip.has(entry.name)) continue;
      const full = path.join(dir, entry.name);
      if (entry.isDirectory()) scan(full);
      else if (/\.gradle(?:\.kts)?$/.test(entry.name)) {
        const text = fs.readFileSync(full, "utf8");
        if (forbidden.test(text)) {
          const rel = path.relative(ROOT, full).replaceAll("\\", "/");
          fail(
            "ARCH-GUARD-B01",
            `Cross-directory source mount detected in ${rel}.`,
            "Consume shared JVM libraries or resource bundles through the included build.",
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
checkSizeRatchet(ROOT, fail);
runCmd("node", ["--test", "tools/android-package-graph.test.mjs", "tools/source-size.test.mjs", "tools/architecture-ratchet.test.mjs",
  "tools/ci-architecture-gate.test.mjs", "tools/guard-governance.test.mjs",
  "tools/run-navigation-replay.test.mjs", "shared/verify-jacoco-coverage.test.mjs"], { silent: true });
try {
  const hooks = execFileSync("git", ["config", "--get", "core.hooksPath"], { cwd: ROOT, encoding: "utf8" }).trim();
  if (path.resolve(ROOT, hooks) !== path.join(ROOT, ".githooks")) throw Error("unexpected hooksPath");
  fs.accessSync(path.join(ROOT, ".githooks/pre-commit"), fs.constants.X_OK);
} catch {
  console.warn("[ARCH-GUARD] Repository pre-commit not enabled. Maintainers: node tools/install-git-hooks.mjs");
}
try {
  const ref = process.env.ARCH_GUARD_BASE_REF ?? "origin/dev";
  const base = execFileSync("git", ["rev-parse", "--verify", "--end-of-options", ref + "^{commit}"],
    { cwd: ROOT, encoding: "utf8" }).trim();
  const { original, inventory } = policyTargets(base);
  process.env.ARCH_GUARD_BASE_REF = inventory;
  if (checkRatchet) checkOneWayRatchet(ROOT, original, fail);
  checkSharedUsage(ROOT, inventory);
  runCmd("node", ["tools/android-package-graph.mjs", "--policy"]);
  if (python) runCmd(python, ["-B", "tools/test-guard-evidence.py", "-v"]);
} catch (error) {
  fail("ARCH-GUARD-R16", error.message, "Fetch the target revision and keep cycle and shared usage baselines within its limits.");
}

if (mode === "full" && failures.length === 0) {
  // Stale XML must never satisfy a missing task. --rerun applies only to
  // these test tasks, keeping compiler outputs eligible for incremental reuse.
  for (const [dir, suite] of [
    ["AutoVoice/dm", "com.autovoice.dm.DmArchitectureTest"],
    ["AutoVoice/dm", "com.autovoice.dm.TransportBoundaryTest"],
    ["AutoVoiceServer/app", "com.autovoice.server.app.ServerArchitectureGuardTest"],
  ]) fs.rmSync(path.join(ROOT, dir, "build/test-results/test/TEST-" + suite + ".xml"), { force: true });
  const javaHome = detectJavaHome();
  const javaEnv = javaHome ? { JAVA_HOME: javaHome, PATH: `${path.join(javaHome, "bin")}${path.delimiter}${process.env.PATH}` } : {};
  const gradlew = IS_WIN ? "gradlew.bat" : "./gradlew";

  try {
    runCmd(gradlew, ["verifyServerModuleBoundaries", ":app:test", "--rerun", "--tests", "com.autovoice.server.app.ServerArchitectureGuardTest",
      "--tests", "com.autovoice.server.app.AutoVoiceServerApplicationTest",
      "--tests", "com.autovoice.server.app.BusinessDialogueProviderTest",
      "--tests", "com.autovoice.server.app.ServerPublicApiTest",
      "--tests", "com.autovoice.server.app.ManagerReadBoundaryTest",
      "--tests", "com.autovoice.server.app.gateway.InviteJointWssTest.travelReplay*",
      "--tests", "com.autovoice.server.app.ReadDispatchTest",
      "--tests", "com.autovoice.server.app.SkillRuntimeControllerTest",
      "--tests", "com.autovoice.server.app.TravelGuideServiceTest",
      "--tests", "com.autovoice.server.app.SkillRuntimePlatformControllerTest",
      "--tests", "com.autovoice.server.app.NavigationInjectionBoundaryTest",
      "--tests", "com.autovoice.server.app.NavigationModelRequestTest",
      ":skill-mcp:test", "--tests", "com.autovoice.server.skillmcp.RegistryLifecycleTest",
      "--tests", "com.autovoice.server.skillmcp.PlatformReleaseIdentityTest",
      "--tests", "com.autovoice.server.skillmcp.CredentialRevocationTest",
      "--tests", "com.autovoice.server.skillmcp.GatewayCheckpointTest",
      "--tests", "com.autovoice.server.skillmcp.McpToolSessionCredentialTest",
      "--tests", "com.autovoice.server.skillmcp.SkillPlatformClientTest",
      ":agent-loop:test", "--tests", "com.autovoice.server.agentloop.RequestToolExecutorTest",
      ":contracts-invite:test", "--tests", "com.autovoice.server.contracts.invite.ProviderPricingTest",
      "--tests", "com.autovoice.server.contracts.cost.CostLedgerTest",
      ":contracts-skill:test", "--tests", "com.autovoice.server.contracts.skill.EvaluationContractTest",
      ":gateway:test", "--tests", "com.autovoice.server.gateway.ChatBudgetTest",
      "--tests", "com.autovoice.server.gateway.NewsStreamEndpointTest",
      "--tests", "com.autovoice.server.gateway.GatewayProtocolConformanceTest",
      ":skill-manager:test", "--tests", "com.autovoice.server.skillmanager.PlatformArchitectureTest",
      "--tests", "com.autovoice.server.skillmanager.ReleaseTransitionsTest",
      "--tests", "com.autovoice.server.skillmanager.ReleaseEvidenceIntegrityTest",
      "--tests", "com.autovoice.server.skillmanager.ReleaseReplacementTest",
      "--tests", "com.autovoice.server.skillmanager.SkillControllerTest",
      "--tests", "com.autovoice.server.skillmanager.ConfigControllerTest",
      "--tests", "com.autovoice.server.skillmanager.ReleaseAuthorizationTest",
      "--tests", "com.autovoice.server.skillmanager.ReleaseReadIsolationTest",
      "--tests", "com.autovoice.server.skillmanager.ReadOnlyConnectionTest",
      "--tests", "com.autovoice.server.skillmanager.AdminAuthTest",
      "--tests", "com.autovoice.server.skillmanager.PublishedConnectionsTest",
      "--tests", "com.autovoice.server.skillmanager.SkillPlatformV1Test",
      "--tests", "com.autovoice.server.skillmanager.SkillPlatformReleaseTest",
      "--tests", "com.autovoice.server.skillmanager.StudioReleaseEvaluationTest",
      ":llm:test", "--tests", "com.autovoice.server.llm.BillingReceiptTest",
      "--tests", "com.autovoice.server.llm.DeepSeekLlmProviderTest.*Travel*",
      ":business-catalog:test", "--tests", "com.autovoice.server.businesscatalog.TravelPlanTest",
      ":speech-qwen-omni:test", "--tests", "com.autovoice.server.speechqwenomni.HybridBusinessChatSpeechProviderTest",
      ":telemetry:test", "--tests", "com.autovoice.server.telemetry.TelemetryV2QueryServiceTest",
      ":contracts:test", "--tests", "com.autovoice.server.contracts.telemetry.TelemetryEventFieldsTest",
      ":contracts-asr:test", "--tests", "com.autovoice.server.contracts.asr.StreamingAsrLifecycleTest",
      ":contracts-tools:test", "--tests", "com.autovoice.server.contracts.tools.FunctionToolTest",
      ":contracts-dialogue:test", "--tests", "com.autovoice.server.contracts.dialogue.TtsProviderMeterTest",
      "--tests", "com.autovoice.server.contracts.dialogue.ReplyCompatibilityTest", "--console=plain"], {
      cwd: path.join(ROOT, "AutoVoiceServer"),
      env: javaEnv,
      shell: IS_WIN,
    });
    runCmd("node", ["tools/test-server-boundaries.mjs"], { env: javaEnv });
  } catch (err) {
    fail("ARCH-GUARD-S99", `Server architecture guard failed: ${err.message}`, "Inspect the Gradle/ArchUnit error above and fix the violating dependency or class.");
  }

  try {
    const buildId = randomUUID();
    runCmd(gradlew, ["writeAndroidClassInputs", "-ParchitectureBuildId=" + buildId, "verifyArchitecture", ":app:testIflytekDebugUnitTest", "--tests", "com.autovoice.app.ClientArchitectureGuardTest",
      "--tests", "com.autovoice.app.navigation.NavigationEvidenceAdapterTest",
      "--tests", "com.autovoice.app.VoicePlatformTest",
      "--tests", "com.autovoice.app.ui.NavigationPanelTest",
      "--tests", "com.autovoice.app.navigation.NavigationRuntimeTest",
      "--tests", "com.autovoice.app.navigation.InTripEditingTest",
      "--tests", "com.autovoice.app.navigation.AmapExitPolicyTest",
      "--tests", "com.autovoice.app.navigation.AmapStartPolicyTest",
      "--tests", "com.autovoice.app.navigation.NavigationDispatchTest",
      "--tests", "com.autovoice.app.NavigationInputParityTest",
      "--tests", "com.autovoice.app.gateway.ContentEpochTest",
      "--tests", "com.autovoice.app.gateway.GatewayTtsAdapterTest",
      ":dm:test", "--rerun", "--tests", "com.autovoice.dm.DmArchitectureTest",
      "--tests", "com.autovoice.dm.TransportBoundaryTest",
      ":business:test", "--tests", "com.autovoice.business.BusinessGatewayBindingsTest",
      "--tests", "com.autovoice.business.navigation.NavigationEditCoordinatorTest",
      "--tests", "com.autovoice.business.navigation.InTripEditingTest",
      "--tests", "com.autovoice.business.navigation.NavigationInputSessionTest",
      "--tests", "com.autovoice.business.navigation.NavigationMapPortContractTest",
      "--tests", "com.autovoice.business.navigation.NavigationMapCoordinatorTest",
      "--tests", "com.autovoice.business.navigation.CurrentNavigationAddressTest",
      "--tests", "com.autovoice.business.navigation.NavigationTimingTest",
      "--tests", "com.autovoice.business.navigation.NavigationMapLifecycleTest",
      "--tests", "com.autovoice.business.navigation.NavigationRouteVoiceCommandTest",
      "--tests", "com.autovoice.business.navigation.RoutePreparationTest",
      ":common:test", "--tests", "com.autovoice.common.GatewayStreamDecoderTest",
      ":tts:test", "--tests", "com.autovoice.tts.PcmReceptionTest",
      "--tests", "com.autovoice.tts.GatewayTtsSynthesizerTest", "-PuseIflytekStub=true", "--console=plain"], {
      cwd: path.join(ROOT, "AutoVoice"),
      env: javaEnv,
      shell: IS_WIN,
    });
    runCmd("node", ["tools/android-package-graph.mjs"], { env: { ...javaEnv, ARCHITECTURE_BUILD_ID: buildId } });
    runCmd("node", ["tools/test-transport-boundaries.mjs"], { env: javaEnv });
    runCmd(python, ["-B", "tools/guard_evidence.py"], { env: { ...javaEnv, ARCHITECTURE_BUILD_ID: buildId } });
    runCmd("node", ["tools/test-android-boundaries.mjs"], { env: javaEnv });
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
