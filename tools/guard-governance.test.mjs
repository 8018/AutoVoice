import assert from "node:assert/strict";
import { execFileSync, spawnSync } from "node:child_process";
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";

test("removing candidate tests cannot mask a broken guard, missing protected tests or missing base", t => {
  const cwd = mkdtempSync(join(tmpdir(), "guard-bootstrap-"));
  t.after(() => rmSync(cwd, {recursive: true, force: true}));
  const env = Object.fromEntries(Object.entries(process.env).filter(([k]) => !/^(GIT_|GITHUB_|NODE_TEST_)/i.test(k)));
  const git = (...args) => execFileSync("git", args, {cwd, env});
  const write = (name, data = "") => writeFileSync(join(cwd, name), data);
  const runner = fileURLToPath(new URL("./guard-baseline.py", import.meta.url));
  const check = ref => spawnSync(process.platform === "win32" ? "python" : "python3", ["-I", "-B", runner, ref],
    {cwd, env, encoding: "utf8"});
  git("init", "-q");
  mkdirSync(join(cwd, "tools"));
  mkdirSync(join(cwd, "shared/architecture"), {recursive: true});
  write("shared/architecture/module-graph.json", "{}");
  write("shared/navigation-replay-cases.json", "{}");
  write("shared/architecture/shared-usage.json", "[]");
  write("shared/architecture/android-package-cycles.json", "{}");
  write("tools/guard_evidence.py");
  write("tools/test-guard-evidence.py", "import guard_evidence");
  write("shared/verify-jacoco-coverage.py");
  for (const name of ["tools/android-package-graph", "tools/source-size", "tools/architecture-ratchet", "shared/verify-navigation-replay",
    "tools/ci-architecture-gate", "tools/run-navigation-replay", "shared/verify-jacoco-coverage"]) {
    write(name + ".mjs");
    write(name + ".test.mjs", 'import "./' + name.split("/")[1] + '.mjs";');
  }
  function commit() {
    git("add", ".");
    git("-c", "user.name=fixture", "-c", "user.email=test@example.invalid", "-c", "commit.gpgsign=false",
      "-c", "core.hooksPath=disabled", "commit", "-qm", "protected");
  }
  commit();
  rmSync(join(cwd, "tools/source-size.test.mjs"));
  const ok = check("HEAD");
  assert.equal(ok.status, 0, ok.stderr);
  write("tools/source-size.mjs", 'throw Error("defective candidate");');
  const broken = check("HEAD");
  assert.notEqual(broken.status, 0);
  assert.match(broken.stdout + broken.stderr, /defective candidate/);
  write("tools/source-size.mjs");
  commit();
  assert.notEqual(check("HEAD").status, 0);
  assert.notEqual(check("missing").status, 0);
});

test("both backends, four APK variants and protected tests remain mandatory in CI", () => {
  const ci = readFileSync(new URL("../.github/workflows/ci.yml", import.meta.url), "utf8");
  const job = name => ci.split("\n  " + name + ":\n")[1].split(/\n  [\w-]+:\n/)[0];
  const server = job("server-gradle");
  assert.deepEqual([...server.matchAll(/- backend: (\w+)/g)].map(m => m[1]), ["classic", "omni"]);
  assert.match(server, /run: \.\/gradlew verifyServerModuleBoundaries check :app:bootJar :skill-manager:bootJar :tts-server:bootJar/);
  assert.match(server, /verify-jacoco-coverage.mjs 75 \./);
  assert.match(job("android-navigation-replay"), /run: node tools\/run-navigation-replay.mjs /);
  const required = job("android-gradle");
  const workspace = job("workspace-regression");
  assert.match(workspace, /os: \[windows-latest, macos-latest\]/);
  assert.match(workspace, /runs-on: \$\{\{ matrix\.os \}\}/);
  assert.match(workspace, /run: python -B tools\/test-workspace\.py -v/);
  assert.doesNotMatch(workspace, /continue-on-error/);
  assert.match(required, /needs: \[.*\bworkspace-regression\b/);
  assert.match(required, /WORKSPACE_RESULT: \$\{\{ needs\.workspace-regression\.result \}\}/);
  assert.match(required, /run: test "\$WORKSPACE_RESULT" = success/);
  assert.match(required, /if: always\(\)/);
  assert.match(required, /git show .*:tools\/guard-baseline.py/);
  assert.match(required, /python3 -I -B .*guard-baseline.py/);
  const owners = readFileSync(new URL("../.github/CODEOWNERS", import.meta.url), "utf8");
  for (const path of ["**/ContractCollections.java", "**/NavigationBytecode.kt", "/shared/*.mjs",
    "/tools/guard-baseline.py", "/tools/test-server-boundaries.mjs"]) assert.ok(owners.includes(path + " @8018"));
});

test('reports require the actual guard tasks and named test cases', () => {
  const runner = readFileSync(new URL('./arch-guard.mjs', import.meta.url), 'utf8');
  const workflow = readFileSync(new URL('../.github/workflows/ci.yml', import.meta.url), 'utf8');
  for (const task of ['writeAndroidClassInputs', 'android-package-graph.mjs', 'com.autovoice.dm.DmArchitectureTest',
    'com.autovoice.dm.TransportBoundaryTest', 'test-transport-boundaries.mjs', 'guard_evidence.py']) {
    assert.ok(runner.includes(task), task);
  }
  for (const rule of ['A23', 'A24', 'A25', 'A26', 'S28']) {
    assert.ok(workflow.includes(rule + ': ${{ steps.boundaries.outputs.' + rule + ' }}'), rule);
  }
});
