// Negative Gradle probes. No edits to production sources or the module graph.
import { spawnSync } from "node:child_process";
import { mkdirSync, mkdtempSync, writeFileSync, rmSync } from "node:fs";
import { fileURLToPath } from "node:url";

const cwd = fileURLToPath(new URL("../AutoVoice/", import.meta.url));
mkdirSync(cwd + "build", { recursive: true });
const dir = mkdtempSync(cwd + "build/probe-");
const win = process.platform === "win32";
try {
  writeFileSync(dir + "/negative.gradle", `
gradle.projectsEvaluated {
    def root = gradle.rootProject
    if (root.name != 'AutoVoice') return
    def target = root.project(':business')
    def lib = target.dependencies.create('com.squareup.okhttp3:okhttp:4.12.0')
    if (System.getenv('ANDROID_PROBE') == 'coordinate') {
        target.dependencies.add('implementation', lib)
    } else {
        lib.transitive = false
        def jar = target.configurations.detachedConfiguration(lib).singleFile
        target.dependencies.add('implementation', target.files(jar))
        assert target.configurations.compileClasspath.files.contains(jar)
    }
}
`);
  for (const [probe, expected] of [["coordinate", "A07"], ["file", "A04"]]) {
    const args = ["verifyModuleGraph", "-I", dir.slice(cwd.length) + "/negative.gradle", "-PuseIflytekStub=true",
      "--console=plain", "--max-workers=2"];
    const result = spawnSync(win ? "cmd.exe" : "./gradlew", win ? ["/d", "/c", "gradlew.bat", ...args] : args,
      { cwd, encoding: "utf8", env: { ...process.env, ANDROID_PROBE: probe } });
    const output = result.stdout + result.stderr;
    if (result.status !== 1 || !output.split("\n").some(
      line => line.includes("[ARCH-GUARD-" + expected + "]") && line.includes(":business"))) {
      throw new Error(probe + " failed to trigger " + expected + "\n" + output);
    }
    console.log(probe + " rejected by " + expected);
  }
} finally {
  rmSync(dir, { recursive: true, force: true });
}
