import test from "node:test";
import assert from "node:assert/strict";
import { cyclicEdges, checkCycles, checkInputs, parseClasses, checkPolicy, loadBase } from "./android-package-graph.mjs";

const p = name => "com.autovoice." + name;
const edge = (from, to) => p(from) + " -> " + p(to);
const ring = [edge("a","b"), edge("b","c"), edge("c","a")];
const four = value => ({ iflytekDebug: value, iflytekRelease: value, openDebug: value, openRelease: value });

test("rejectsReplacementEdge", () => {
  assert.deepEqual(cyclicEdges([...ring, edge("c","d"), edge("d","d")]), new Set(ring));
  assert.equal(cyclicEdges([edge("a","b"), edge("b","c"), edge("c","c")]).size, 0);
  for (const edges of [
    [edge("a","c"), edge("c","b"), edge("b","a")],
    [...ring, edge("b","d"), edge("d","c")],
  ]) {
    assert.throws(() => checkCycles("openDebug", edges, ring, ring), /openDebug.* -> /);
    assert.throws(() => checkCycles("openDebug", edges, edges, ring), /openDebug.* -> /);
  }
});

test("rejectsOpenReleaseOnlyCycle", () => {
  const baseline = four([]);
  const actual = { ...four([]), openRelease: ring };
  for (const [variant, edges] of Object.entries(actual)) {
    const check = () => checkCycles(variant, edges, baseline[variant], baseline[variant]);
    if (variant === "openRelease") assert.throws(check, /openRelease.*a -> .*b -> .*c -> .*a/);
    else check();
  }
  assert.throws(() => checkCycles("openRelease", [], ring, ring), /stale/);
  checkCycles("openRelease", [], [], ring);
});

test("requiresFourFreshInputs", () => {
  const manifest = { commit: "current", buildId: "fresh", variants: {} };
  for (const sourceSet of Object.keys(four([]))) {
    manifest.variants[sourceSet] = [{
      module: ":app", task: ":app:compileJava", compiler: "java", sourceSet, directory: process.cwd(),
    }];
  }
  checkInputs(manifest, "current", "fresh");
  assert.throws(() => checkInputs(manifest, "other", "fresh"), /commit/);
  assert.throws(() => checkInputs(manifest, "current", "other"), /buildId/);
  manifest.variants.openRelease = manifest.variants.iflytekRelease;
  assert.throws(() => checkInputs(manifest, "current", "fresh"), /openRelease/);
  delete manifest.variants.openRelease;
  assert.throws(() => checkInputs(manifest, "current", "fresh"), /variant/);
});

test("missingOwnedClassesAreFatalEvenWithThirdPartyGaps", () => {
  const external = "   com.autovoice.a.A -> android.app.Activity not found";
  const owned = "   com.autovoice.a.A -> com.autovoice.b.B main";
  assert.throws(() => parseClasses(""), /empty/);
  assert.throws(() => parseClasses(external + "\n" + owned.replace("main", "not found")), /com.autovoice.b.B/);
  assert.equal(parseClasses(external + "\n" + owned).get(edge("a","b")), "com.autovoice.a.A");
});

test("onlyReviewedEdgesCanBootstrap", () => {
  const reviewed = loadBase("a0165bb62573674a4ecd8d63f626e8a15e1ff02d");
  checkPolicy(four([]), reviewed);
  assert.throws(() => checkPolicy(four(ring), reviewed), /added cycle permission/);
  assert.throws(() => checkPolicy(four([edge("a","b"), edge("a","b")]), reviewed), /invalid/);
  assert.throws(() => checkPolicy(four([]), { openDebug: [] }), /variant/);
  assert.throws(() => checkPolicy(reviewed, four([])), /added cycle permission/);
});
