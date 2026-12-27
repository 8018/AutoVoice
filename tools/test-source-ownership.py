"""Exercise the real Gradle model without changing tracked build scripts."""
import os
from pathlib import Path
import subprocess
import tempfile
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parents[1]


def check_resource_mounts():
    server = ROOT / "AutoVoiceServer"
    wrapper = server / ("gradlew.bat" if os.name == "nt" else "gradlew")
    subprocess.run([str(wrapper), ":climate-domain:jar", ":gateway:processTestResources"], cwd=server, check=True)
    schema = "climate-actions.schema.json"
    with ZipFile(server / "climate-domain/build/libs/climate-domain.jar") as jar:
        if ([name for name in jar.namelist() if name.endswith(".json")] != [schema]
                or jar.read(schema) != (ROOT / "shared/contracts" / schema).read_bytes()):
            raise AssertionError("Only the original climate schema belongs in the production JAR")
    for bundle in ("fixtures", "contracts"):
        source = ROOT / "shared" / bundle
        for resource in source.rglob("*"):
            if resource.is_file() and resource.suffix in {".json", ".md"}:
                output = server / "gateway/build/resources/test" / resource.relative_to(source)
                if output.read_bytes() != resource.read_bytes():
                    raise AssertionError(f"Gateway resource drift: {resource}")

    for build, module, sets in [
        ("AutoVoiceServer", "climate-domain", "target.sourceSets.main"),
        ("AutoVoice", "app", "target.android.sourceSets.test"),
    ]:
        (ROOT / build / module / "build/generated").mkdir(parents=True, exist_ok=True)
        check(build, module,
              f"{sets}.resources.srcDir(target.provider {{ target.rootProject.file('../shared/fixtures') }})",
              "ARCH-GUARD-B06")

    # Neither a direct copy nor a provider changing after the initial scan may bypass ownership.
    check("AutoVoiceServer", "climate-domain",
          "target.tasks.processTestResources.from(target.rootProject.file('../shared/contracts'))",
          "ARCH-GUARD-B06")
    check("AutoVoiceServer", "climate-domain", """
        def dir = duplicate
        target.sourceSets.test.resources.srcDir(target.provider { dir })
        target.rootProject.tasks.named('verifySourceOwnership').configure {
            doLast { dir = target.rootProject.file('../shared/fixtures') }
        }
    """, "ARCH-GUARD-B06")


def check(build, module, script, expected, header="package com.autovoice.safety;", compile_task=False,
          task="verifySourceOwnership"):
    base = ROOT / build
    with tempfile.TemporaryDirectory(dir=base / module / "build" / "generated") as td:
        fixture = Path(td)
        (fixture / "Sibling.java").write_text(header + " class Sibling {}\n", encoding="utf8")
        if compile_task and "generateOwnershipProbe" in script:
            # Start cold. The provider output does not exist during the first ownership scan.
            (fixture / "Sibling.java").unlink()
        init = fixture / "probe.gradle"
        init.write_text("""
gradle.projectsEvaluated {
    def target = gradle.rootProject.findProject(':%s')
    if (target != null) {
        def externalSources = target.rootProject.file('../shared/content-safety/src/main/java')
        def duplicate = new File('%s')
        %s
    }
}
""" % (module, fixture.as_posix().replace("'", "\\'"), script), encoding="utf8")
        wrapper = base / ("gradlew.bat" if os.name == "nt" else "gradlew")
        result = subprocess.run([str(wrapper), "-I", str(init), task,
                                 *([f":{module}:compileJava", "--rerun-tasks"] if compile_task else []),
                                 "-PuseIflytekStub=true", "--console=plain"], cwd=base,
                                stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
        if result.returncode == 0 or expected.encode() not in result.stdout:
            raise AssertionError(result.stdout.decode("utf8", errors="replace"))
        print(build, expected, "rejected")


def check_test_packages():
    for build, module in [("AutoVoiceServer", "navigation-domain"), ("AutoVoice", "voice-core")]:
        (ROOT / build / module / "build/generated").mkdir(parents=True, exist_ok=True)
        # Test code has the same package owner as production. Include task-only inputs.
        check(build, module, "target.sourceSets.test.java.srcDir(duplicate)", "ARCH-GUARD-B05")
        check(build, module, "target.tasks.named('compileTestJava').get().source(duplicate)", "ARCH-GUARD-B05")
    for build, module in [("AutoVoiceServer", "gateway"), ("AutoVoice", "app")]:
        (ROOT / build / module / "build/generated").mkdir(parents=True, exist_ok=True)
    # This package exists only in :contracts test fixtures.
    check("AutoVoiceServer", "gateway", "target.sourceSets.test.java.srcDir(duplicate)",
          "ARCH-GUARD-B05", header="package com.autovoice.server.contracts.testing;")
    check("AutoVoiceServer", "gateway", "target.sourceSets.testFixtures.java.srcDir(duplicate)",
          "ARCH-GUARD-B05", header=r"package com.autovoice.server.\u0074elemetry;")
    check("AutoVoice", "app", """
        new File(duplicate, 'Probe.kt').text = '/* comment */ package com.autovoice.`safety`'
        target.android.sourceSets.getByName('androidTestOpen').java.srcDir(duplicate)
    """, "ARCH-GUARD-B05", header="package internal.probe;")


if __name__ == "__main__":
    check_resource_mounts()
    for module, scope, dep in [
        ("session", "api", "target.project(':business-catalog')"),
        ("tts-gateway", "api", "'com.squareup.okhttp3:okhttp:4.12.0'"),
        ("business-catalog", "api", "'com.fasterxml.jackson.core:jackson-databind:2.17.2'"),
        ("contracts-invite", "api", "target.project(':business-catalog')"),
        ("llm", "compileOnlyApi", "'com.squareup.okhttp3:okhttp:4.12.0'"),
    ]:
        (ROOT / "AutoVoiceServer" / module / "build/generated").mkdir(parents=True, exist_ok=True)
        check("AutoVoiceServer", module, f"target.dependencies.add('{scope}', {dep})", "ARCH-GUARD-S17",
              task="verifyServerModuleBoundaries")

    for module, unexpected in [("gateway", "contracts-tools"), ("session", "contracts-dialogue"),
                               ("business-dialogue", "contracts-asr")]:
        (ROOT / "AutoVoiceServer" / module / "build/generated").mkdir(parents=True, exist_ok=True)
        check("AutoVoiceServer", module,
              f"target.dependencies.add('implementation', target.project(':{unexpected}'))",
              "ARCH-GUARD-S26", task="verifyServerModuleBoundaries")

    for build, module in [("AutoVoiceServer", "navigation-domain"), ("AutoVoice", "voice-core")]:
        (ROOT / build / module / "build/generated").mkdir(parents=True, exist_ok=True)
        check(build, module, "target.sourceSets.main.java.srcDir(target.provider { externalSources })", "ARCH-GUARD-B04")
        check(build, module, "target.sourceSets.main.java.srcDir(duplicate)", "ARCH-GUARD-B05")
        check(build, module, "target.tasks.named('compileJava').get().source(externalSources)", "ARCH-GUARD-B04")
        check(build, module, "target.sourceSets.main.java.srcDir(duplicate)", "ARCH-GUARD-B05",
              "/* header */ package com.autovoice. /* split */ safety;")
        check(build, module, "target.tasks.named('compileJava').get().source(duplicate)", "ARCH-GUARD-B05",
              r"package com.autovoice.\u0073afety;")
        # Model an annotation processor emitting a class outside the declared source packages.
        check(build, module, """
            def compile = target.tasks.named('compileJava').get()
            compile.destinationDirectory.set(new File(duplicate, 'classes'))
            compile.source(new File(duplicate, "Sibling.java"))
            compile.doLast {
                def hidden = new File(duplicate, 'Hidden.java')
                hidden.text = 'package com.autovoice.safety; class Hidden {}'
                assert javax.tools.ToolProvider.systemJavaCompiler.run(null, null, null,
                    '-d', compile.destinationDirectory.get().asFile.path, hidden.path) == 0
            }
        """, "ARCH-GUARD-B05", header="package internal.probe;", compile_task=True)
        late = """
            def out = new File(duplicate, 'late')
            def gen = target.tasks.register('generateOwnershipProbe') {
                outputs.dir(out)
                mustRunAfter(target.rootProject.tasks.named('verifySourceOwnership'))
                doLast {
                    out.mkdirs()
                    new File(out, 'Late.java').text = 'package com.autovoice.safety; class Late {}'
                }
            }
            def compile = target.tasks.named('compileJava').get()
            compile.destinationDirectory.set(new File(duplicate, 'classes'))
            compile.source(gen)
        """
        check(build, module, late, "ARCH-GUARD-B05", compile_task=True)
        with tempfile.TemporaryDirectory() as outside:
            external = Path(outside).as_posix().replace("'", "\\'")
            check(build, module, late.replace("new File(duplicate,", f"new File('{external}',"),
                  "ARCH-GUARD-B04", compile_task=True)
        if build == "AutoVoice":
            check(build, module, "target.tasks.named('compileKotlin').get().source(externalSources)", "ARCH-GUARD-B04")

    check_test_packages()

    # The preceding probes remove the final temporary Java source from the
    # Kotlin-only voice-core module. Verify the next incremental manifest too.
    android = ROOT / "AutoVoice"
    wrapper = android / ("gradlew.bat" if os.name == "nt" else "gradlew")
    subprocess.run([str(wrapper), "writeAndroidClassInputs", "-PuseIflytekStub=true"],
                   cwd=android, check=True)
