// Exercise the real dependency model in isolation. No edits to the checkout or its compiled outputs.
import { spawnSync } from "node:child_process";
import { cpSync, existsSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, rmSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { fileURLToPath } from "node:url";

const root = fileURLToPath(new URL("../", import.meta.url));
mkdirSync(join(root, "build"), { recursive: true });
const dir = mkdtempSync(join(root, "build", "server-guard-"));
const cwd = join(dir, "AutoVoiceServer");
const win = process.platform === "win32";
function check(probe, task, code, detail) {
  const args = [task, "-I", "probe.gradle", "--console=plain", "--max-workers=2"];
  if (process.argv.includes("--offline")) args.push("--offline");
  const result = spawnSync(win ? "cmd.exe" : "./gradlew", win ? ["/d", "/c", "gradlew.bat", ...args] : args,
    { cwd, encoding: "utf8", env: { ...process.env, SERVER_PROBE: probe } });
  if (result.error) throw result.error;
  const output = result.stdout + result.stderr;
  if (result.status !== 1 || !output.includes(`[ARCH-GUARD-${code}] ${detail}`)) {
    throw new Error(probe + " failed to trigger " + code + "\n" + output);
  }
  console.log(probe + " rejected by " + code);
}

try {
  // Only the build definitions and the two Java production trees are needed.
  for (const build of ["AutoVoiceServer", "shared"]) {
    const source = join(root, build);
    const copy = name => cpSync(join(source, name), join(dir, build, name), { recursive: true });
    for (const item of readdirSync(source, { withFileTypes: true })) {
      if (item.isFile() && /\.gradle(?:\.kts)?$/.test(item.name)) copy(item.name);
      if (item.isDirectory() && existsSync(join(source, item.name, "build.gradle.kts"))) {
        copy(join(item.name, "build.gradle.kts"));
      }
    }
    const paths = build === "shared" ? ["architecture"] :
      ["gradle", "gradle.properties", "gradlew", "gradlew.bat", "contracts/src/main", "navigation-domain/src/main"];
    paths.forEach(copy);
  }
  writeFileSync(join(cwd, "probe.gradle"), `
gradle.projectsEvaluated {
    def root = gradle.rootProject
    if (root.name != 'AutoVoiceServer') return
    def probe = System.getenv('SERVER_PROBE')
    if (probe == 'export') {
        def target = root.project(':nlu-gateway')
        target.dependencies.add('api', root.project(':climate-domain'))
        return
    }
    def domain = root.project(':navigation-domain')
    def compile = domain.tasks.named('compileJava').get()
    def jar = domain.files(root.project(':contracts').tasks.named('jar'))
    switch (probe) {
        case 'classpath': compile.classpath += jar; break
        case 'processor': compile.options.annotationProcessorPath = jar; break
        case 'provider': compile.classpath += domain.files(domain.provider { jar.files }); break
        case 'args': compile.options.compilerArgs += ['--module-path=' + jar.asPath]; break
        case 'custom':
            domain.tasks.register('compileExtraJava', JavaCompile) {
                source(compile.source)
                classpath = jar
                destinationDirectory.set(domain.layout.buildDirectory.dir('classes/extra'))
            }
            break
        case 'late':
            compile.dependsOn(jar)
            compile.doFirst { compile.classpath += jar }
            break
    }
}
`);
  const graph = join(dir, "shared", "architecture", "module-graph.json");
  const baseline = readFileSync(graph, "utf8");
  const policy = JSON.parse(baseline);
  policy.server.modules[":climate-domain"].directConsumers = [":nlu-gateway"];
  writeFileSync(graph, JSON.stringify(policy));
  check("export", "verifyServerModuleBoundaries", "S17", ":nlu-gateway exports");
  writeFileSync(graph, baseline);

  writeFileSync(join(cwd, "navigation-domain/src/main/java/SessionLookup.java"), `
package com.autovoice.server.navigation;
final class SessionLookup {
    static String language(Object request) {
        return ((com.autovoice.server.contracts.SessionContext) request).language();
    }
}
`);
  for (const probe of ["classpath", "processor", "provider", "args", "late"]) {
    check(probe, probe === "late" ? ":navigation-domain:compileJava" : "verifyServerModuleBoundaries",
      "S05", ":navigation-domain:compileJava");
  }
  check("custom", "verifyServerModuleBoundaries", "S05", ":navigation-domain:compileExtraJava");
} finally {
  rmSync(dir, { recursive: true, force: true });
}
