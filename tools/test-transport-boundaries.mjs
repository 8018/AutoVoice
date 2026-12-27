// Compile real Kotlin in a disposable build. Never execute the network probe or change checkout outputs.
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { cpSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { basename, join } from "node:path";
import { fileURLToPath } from "node:url";

const root = fileURLToPath(new URL("../", import.meta.url));
const temp = mkdtempSync(join(tmpdir(), "autovoice-transport-"));
const cwd = join(temp, "AutoVoice");
const suite = "com.autovoice.dm.TransportBoundaryTest";
const report = join(cwd, "dm/build/test-results/test", `TEST-${suite}.xml`);
const win = process.platform === "win32";

function run(negative) {
  rmSync(report, { force: true });
  const result = spawnSync(win ? "gradlew.bat" : "./gradlew",
    [":dm:test", "--tests", suite, "-PuseIflytekStub=true", "--rerun", "--console=plain"],
    { cwd, shell: win, encoding: "utf8" });
  const output = result.stdout + result.stderr;
  try {
    if (result.error) throw result.error;
    assert.equal(result.status, negative ? 1 : 0);
    const xml = readFileSync(report, "utf8");
    assert.match(xml, /<testcase name="rejectsJdkIoAndMethodReferences\(/);
    assert.match(xml, /<testcase name="productionUsesPorts\(/);
    assert.match(xml, /skipped="0"/);
    assert.match(xml, /errors="0"/);
    if (negative) {
      assert.match(xml, /failures="1"/);
      assert.match(xml, /<failure message="org\.opentest4j\.AssertionFailedError: \[ARCH-GUARD-A25\] :tts probe\.TransportProbeKt\.fetch\([^"]*java\/net\/URL\.openStream\(/);
      assert.doesNotMatch(xml, /\[ARCH-GUARD-A25\] :tts probe\.TransportProbeKt\.legal/);
      assert.match(output, /:dm:test FAILED/);
    } else {
      assert.match(xml, /failures="0"/);
    }
  } catch (error) {
    console.error(output);
    throw error;
  }
}

try {
  for (const name of ["AutoVoice", "shared"]) {
    cpSync(join(root, name), join(temp, name), {
      recursive: true,
      filter: path => !["build", ".gradle", ".kotlin", "local.properties", "libs"].includes(basename(path)),
    });
  }
  const probe = join(cwd, "tts/src/main/kotlin/TransportProbe.kt");
  const legal = `package probe
fun legal(g: com.autovoice.common.api.TtsGatewayPort, u: String) =
    g.sendPcmTtsRequest(java.net.URLEncoder.encode(java.net.URI(u).path, "UTF-8"), "id", null, g.requireEpoch())
`;
  writeFileSync(probe, legal, { flag: "wx" });
  run(false);
  console.log("A25 accepts URI parsing, URL encoding and TtsGatewayPort.");
  writeFileSync(probe, legal + "fun fetch(u: java.net.URL) = u.openStream().use { it.readBytes() }\n");
  run(true);
  console.log("A25 rejects :tts probe.TransportProbeKt.fetch -> java/net/URL.openStream.");
} finally {
  rmSync(temp, { recursive: true, force: true });
}
