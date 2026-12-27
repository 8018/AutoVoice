// Real consumer compilation and negative Gradle probes. No edits to production sources or the module graph.
import { spawnSync } from "node:child_process";
import { mkdirSync, mkdtempSync, writeFileSync, rmSync } from "node:fs";
import { fileURLToPath } from "node:url";

const cwd = fileURLToPath(new URL("../AutoVoice/", import.meta.url));
mkdirSync(cwd + "build", { recursive: true });
const dir = mkdtempSync(cwd + "build/probe-");
const win = process.platform === "win32";
try {
  writeFileSync(dir + "/negative.gradle", `
import org.gradle.api.attributes.*
gradle.beforeProject { p ->
    if (p.path != ':app' || p.rootProject.name != 'AutoVoice') return
    p.pluginManager.withPlugin('com.android.application') {
        def outside = p.rootProject.file('../shared/fixtures/navigation')
        p.androidComponents.onVariants(p.androidComponents.selector().all()) { variant ->
            if (variant.name == 'openDebug' && System.getenv('ANDROID_PROBE') == 'assets-variant') {
                variant.sources.assets.addStaticSourceDirectory(outside.absolutePath)
            }
        }
        if (System.getenv('ANDROID_PROBE') == 'res-variant') {
            p.android.applicationVariants.all { variant ->
                if (variant.name == 'openDebug') variant.registerGeneratedResFolders(p.files(p.provider { outside }))
            }
        }
        p.androidComponents.finalizeDsl { android ->
            switch (System.getenv('ANDROID_PROBE')) {
                case 'assets-variable': android.sourceSets.debug.assets.srcDir(outside); break
                case 'res-provider': android.sourceSets.androidTestOpen.res.srcDir(p.provider { outside }); break
            }
        }
    }
}
gradle.projectsEvaluated {
    def root = gradle.rootProject
    if (root.name != 'AutoVoice') return
    if (System.getenv('ANDROID_PROBE') == 'ports') {
        root.tasks.register('verifyPortConsumers') {
            def classpaths = [:]
            [':business', ':tts', ':common:api'].each { name ->
                def cp = root.configurations.detachedConfiguration(root.dependencies.project(path: name))
                cp.attributes.attribute(Usage.USAGE_ATTRIBUTE, root.objects.named(Usage, Usage.JAVA_API))
                cp.attributes.attribute(Category.CATEGORY_ATTRIBUTE, root.objects.named(Category, Category.LIBRARY))
                cp.attributes.attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE,
                        root.objects.named(LibraryElements, LibraryElements.JAR))
                classpaths[name] = cp
                dependsOn cp
            }
            doLast {
                def dir = new File(System.getenv('CONSUMER_OUT'))
                def compiler = javax.tools.ToolProvider.systemJavaCompiler
                [':business': ['com.autovoice.business.BusinessGatewayBindings(null,null,null)', 'ContentStreamGatewayPort'],
                 ':tts': ['com.autovoice.tts.GatewayTtsSynthesizer(null)', 'TtsGatewayPort']].each { name, spec ->
                    def src = new File(dir, 'Consumer.java')
                    src.text = 'class Consumer { Object build() { return new ' + spec[0] + '; } }'
                    def errors = new ByteArrayOutputStream()
                    def cp = classpaths[name].asPath
                    assert compiler.run(null, null, errors, '-proc:none', '-cp', cp, src.path) != 0
                    assert errors.toString().contains(spec[1])
                    def rootCp = cp + File.pathSeparator + classpaths[':common:api'].asPath
                    assert compiler.run(null, null, null, '-proc:none', '-cp', rootCp, src.path) == 0
                }
            }
        }
        return
    }
    def probe = System.getenv('ANDROID_PROBE')
    def target = root.project(System.getenv('ANDROID_MODULE'))
    def outside = root.file('../shared/fixtures/navigation')
    if (target.path == ':app') {
        if (probe == 'java-res-task') {
            target.tasks.processOpenDebugJavaRes.from(target.provider { outside })
        }
        return
    }
    if (probe == 'test-compile' || probe == 'test-runtime') {
        target.dependencies.add(probe == 'test-compile' ? 'testCompileOnly' : 'testRuntimeOnly',
            target.project(':common'))
        return
    }
    if (probe == 'test-transitive') {
        // Only the test variant re-exports :common. Its direct dependency is an allowed API.
        def api = root.project(':common:api')
        api.configurations.create('probeRuntime') { canBeResolved = false }
        api.dependencies.add('probeRuntime', root.project(':common'))
        target.dependencies.add('testRuntimeOnly', target.dependencies.project(
            path: api.path, configuration: 'probeRuntime'))
        return
    }
    if (probe == 'test-network') {
        target.dependencies.add('testRuntimeOnly', 'com.squareup.okhttp3:mockwebserver:4.12.0')
        return
    }
    def lib = target.dependencies.create('com.squareup.okhttp3:okhttp:4.12.0')
    if (probe.startsWith('worker-')) {
        def fixture = target.configurations.detachedConfiguration(lib)
        def worker = target.tasks.test
        if (probe == 'worker-detached') worker.classpath += fixture
        if (probe == 'worker-provider') worker.classpath += target.files(target.provider { fixture.files })
        if (probe == 'worker-late') {
            worker.outputs.upToDateWhen { false }
            worker.doFirst { worker.classpath += fixture }
        }
        if (probe == 'worker-custom') target.tasks.register('anotherTest', Test) {
            classpath = worker.classpath + target.files(root.file('common/build/classes/kotlin/main'))
        }
        return
    }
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
  for (const [probe, expected, target = ":business", configuration = "", task = "verifyModuleGraph"] of [
    ["worker-detached", "A04", ":business", "test"],
    ["worker-provider", "A04", ":tts", "test"],
    ["worker-custom", "A04", ":business", "anotherTest"],
    ["worker-late", "A04", ":business", "test", ":business:test"],
    ["assets-variable", "B06", ":app"], ["res-provider", "B06", ":app"],
    // Warm the real merge first. An extra AGP asset set can leave tracked inputs unchanged.
    ["assets-owned", null, ":app", "", ":app:mergeOpenDebugAssets"],
    ["assets-variant", "B06", ":app", "", ":app:mergeOpenDebugAssets"],
    ["res-variant", "B06", ":app", "", ":app:packageOpenDebugResources"],
    ["java-res-task", "B06", ":app", "", ":app:processOpenDebugJavaRes"],
    ["ports", null, ":business", "", "verifyPortConsumers"], ["coordinate", "A07"], ["file", "A04"],
    ["test-compile", "A06", ":business", "testCompileClasspath"],
    ["test-runtime", "A06", ":tts", "testRuntimeClasspath"],
    ["test-transitive", "A06", ":business", "testRuntimeClasspath"],
    ["test-network", "A07", ":business", "testRuntimeClasspath"],
  ]) {
    const args = [task, "-I", dir.slice(cwd.length) + "/negative.gradle", "-PuseIflytekStub=true",
      "--console=plain", "--max-workers=2"];
    if (process.argv.includes("--offline")) args.push("--offline");
    const result = spawnSync(win ? "cmd.exe" : "./gradlew", win ? ["/d", "/c", "gradlew.bat", ...args] : args,
      { cwd, encoding: "utf8", env: { ...process.env, ANDROID_PROBE: probe, ANDROID_MODULE: target, CONSUMER_OUT: dir } });
    const output = result.stdout + result.stderr;
    if (!expected) {
      if (result.status !== 0) throw new Error(output);
      console.log(probe === "ports" ? "Both composition roots compile with explicit :common:api" : "Owned assets merged before incremental probe");
      continue;
    }
    if (result.status !== 1 || !output.split("\n").some(
      line => line.includes("[ARCH-GUARD-" + expected + "]") && line.includes(expected === "B06" ? target + " mounts resource" : target + " (" + configuration))) {
      throw new Error(probe + " failed to trigger " + expected + "\n" + output);
    }
    console.log(probe + " rejected by " + expected);
  }
} finally {
  rmSync(dir, { recursive: true, force: true });
}
