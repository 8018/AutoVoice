import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import test from "node:test";
import { checkOneWayRatchet, requiresRatchet } from "./architecture-ratchet.mjs";

test("full always compares, even with the historical escape hatch", () => {
  process.env.ARCH_GUARD_ALLOW_LOOSEN = "1";
  assert.equal(requiresRatchet(new Set(["--full"])), true);
  assert.equal(requiresRatchet(new Set(["--quick", "--check-ratchet"])), true);
  assert.equal(requiresRatchet(new Set(["--quick"])), false);
});

test("missing refs, missing or malformed policies and every kind of loosening fail closed", t => {
  // A pre-commit hook exports its own worktree and index. Never use them for this fixture.
  const env = Object.fromEntries(Object.entries(process.env).filter(([k]) => !/^GIT_/i.test(k)));
  const root = fs.mkdtempSync(path.join(os.tmpdir(), "av-ratchet-"));
  t.after(() => fs.rmSync(root, { recursive: true, force: true }));
  const git = (...args) => execFileSync("git", args, { cwd: root, env, stdio: "pipe" });
  git("init", "-q");
  const dir = path.join(root, "shared/architecture");
  fs.mkdirSync(dir, { recursive: true });
  const size = { defaultMaxLines: 800, exemptions: { a: 801 } };
  const freeze = { maxContractClassFiles: 92, maxTotalContractsTypes: 33, maxNamedContractsTypes: 88,
    allowedConcreteContractClasses: [], allowedServerSplitPackages: [],
    allowedAndroidSplitPackages: [], allowedAndroidUiProtocolFiles: [] };
  const write = (policy, object) => fs.writeFileSync(path.join(dir, policy + ".json"), JSON.stringify(object));
  function save() {
    git("add", "shared");
    git("-c", "user.name=fixture", "-c", "user.email=test@example.invalid", "-c", "commit.gpgsign=false",
      "-c", "core.hooksPath=disabled", "commit", "-qm", "baseline");
  }
  function check(ref = "HEAD") {
    const errors = [];
    checkOneWayRatchet(root, ref, code => errors.push(code), env);
    return errors;
  }
  const graph = JSON.parse(fs.readFileSync(new URL("../shared/architecture/module-graph.json", import.meta.url)));
  // Freeze the pre-probe state inside the disposable fixture even when the candidate adds this grant.
  delete graph.server.modules[":climate-domain"].directConsumers;
  write("module-graph", graph);
  write("size-ratchet", size);
  save();
  write("contracts-freeze", freeze);
  assert.deepEqual(check(), ["ARCH-GUARD-R09"]);
  fs.writeFileSync(path.join(dir, "contracts-freeze.json"), "{");
  save();
  write("contracts-freeze", freeze);
  assert.deepEqual(check(), ["ARCH-GUARD-R09"]);
  save();
  assert.deepEqual(check("no-such-branch"), ["ARCH-GUARD-R09"]);
  assert.deepEqual(check(), []);
  write("contracts-freeze", { ...freeze, maxNamedContractsTypes: null });
  assert.deepEqual(check(), ["ARCH-GUARD-R09"]);
  write("contracts-freeze", { ...freeze, maxNamedContractsTypes: 89,
    maxTotalContractsTypes: 34, allowedConcreteContractClasses: ["Anything"] });
  write("size-ratchet", { defaultMaxLines: 900, exemptions: { a: 802, b: 903 } });
  assert.deepEqual(check(), [10, 12, 11, 13, 13, 14].map(n => "ARCH-GUARD-R" + n));
  write("size-ratchet", { defaultMaxLines: 700, exemptions: {} });
  write("contracts-freeze", { ...freeze, maxContractClassFiles: 93 });
  assert.deepEqual(check(), ["ARCH-GUARD-R13"]);
  write("contracts-freeze", { ...freeze, maxContractClassFiles: undefined });
  assert.deepEqual(check(), ["ARCH-GUARD-R13"]);
  write("contracts-freeze", { ...freeze, maxNamedContractsTypes: 80 });
  assert.deepEqual(check(), []);

  const change = (edit, expected = ["ARCH-GUARD-R15"]) => {
    const next = structuredClone(graph);
    edit(next.android.modules, next.server.modules, next.sharedConsumers, next);
    write("module-graph", next);
    assert.deepEqual(check(), expected);
  };
  change(a => a[":dm"].allowedCompileProjects.push(":navigation-domain"));
  change(a => a[":business"].forbiddenGroups.shift());
  change((a, s) => s[":contracts-asr"].directConsumers.push(":gateway"));
  change((a, s) => delete s[":contracts-tools"].directConsumers);
  // :nlu-gateway already consumes :climate-domain internally. S17 must not gain an API export.
  change((a, s) => s[":climate-domain"].directConsumers = [":nlu-gateway"]);
  change((a, s) => s[":climate-domain"].directConsumers = [], []);
  change((a, s) => s[":contracts-asr"].directConsumers.pop(), []);
  change((a, s) => s[":contracts-tools"].directConsumers.reverse(), []);
  change((a, s) => s[":skill-mcp"].allowedExternalGroups.push("unreviewed.library"));
  change((a, s) => delete s[":skill-mcp"].allowedExternalGroups);
  change(a => delete a[":voice-core"]);
  change((a, s) => s[":navigation-domain"].pureJdk = false);
  change(a => delete a[":navigation-domain"].allowedExternalModules);
  change(a => a[":navigation-domain"].rejectLocalLibraries = false);
  change((a, s) => s[":session"].allowedProjects.push(":navigation-domain"));
  change((a, s, shared) => shared[":navigation-wire"].server.push(":app"));
  change(a => { a[":new"] = structuredClone(a[":dm"]); });
  change(a => { a[":new"] = a[":dm"]; delete a[":dm"]; });
  change(a => { a[":dm"].allowedCompileProjects.pop(); a[":business"].forbiddenGroups.pop(); });
  change(a => { a[":dm"].allowedCompileProjects.reverse(); a[":business"].forbiddenGroups.push("test"); }, []);
  change(a => a[":dm"].allowedCompileProjects.pop(), []);
  change((a, s, shared) => { shared[":navigation-wire"].server = []; }, []);
  change(a => a[":dm"].allowedCompileProjects = {}, ["ARCH-GUARD-R09"]);
  change((a, s, shared, g) => delete g.server.modules, ["ARCH-GUARD-R09"]);
  change((a, s, shared) => shared[":navigation-wire"].android = [1], ["ARCH-GUARD-R09"]);
  fs.unlinkSync(path.join(dir, "module-graph.json"));
  assert.deepEqual(check(), ["ARCH-GUARD-R09"]);
});

test("rejectsNewTransitiveUse without widening the project graph", async () => {
  const { checkUsagePolicy } = await import("./architecture-ratchet.mjs");
  const existing = "android/:engine/com.autovoice.voiceengine.local/com.autovoice.safety.ContentRules";
  for (const added of ["android/:dm/com.autovoice.dm/com.autovoice.safety.ContentRules",
    "server/:business-dialogue/com.autovoice.server.dialogue/com.autovoice.protocol.navigation.NavigationWire"]) {
    assert.throws(() => checkUsagePolicy([existing, added], [existing]), /added shared/);
  }
  assert.throws(() => checkUsagePolicy([existing, existing], [existing]), /invalid/);
  assert.throws(() => checkUsagePolicy([existing], null), /invalid/);
  checkUsagePolicy([existing], [existing]);
});

test('only the pinned pre-guard main gets distinct reviewed bootstrap policies', async () => {
  const { policyTargets } = await import('./architecture-ratchet.mjs');
  assert.deepEqual(policyTargets('87987096efa6db62af672a649bbbfb5968e50c0b'), {
    original: 'f7bc04b4fe8516b2db6eba5fc047d08604a41169',
    inventory: 'a0165bb62573674a4ecd8d63f626e8a15e1ff02d',
  });
  for (const sha of ['f7bc04b4fe8516b2db6eba5fc047d08604a41169', 'other']) {
    assert.deepEqual(policyTargets(sha), { original: sha, inventory: sha });
  }
});
