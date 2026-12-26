"""Exercise the real Gradle model without changing tracked build scripts."""
import os
from pathlib import Path
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[1]


def check(build, module, script, expected, header="package com.autovoice.safety;"):
    base = ROOT / build
    with tempfile.TemporaryDirectory(dir=base / module / "build" / "generated") as td:
        fixture = Path(td)
        (fixture / "Sibling.java").write_text(header + " class Sibling {}\n", encoding="utf8")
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
        result = subprocess.run([str(wrapper), "-I", str(init), "verifySourceOwnership",
                                 "-PuseIflytekStub=true", "--console=plain"], cwd=base,
                                stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
        if result.returncode == 0 or expected.encode() not in result.stdout:
            raise AssertionError(result.stdout.decode("utf8", errors="replace"))
        print(build, expected, "rejected")


if __name__ == "__main__":
    for build, module in [("AutoVoiceServer", "navigation-domain"), ("AutoVoice", "voice-core")]:
        (ROOT / build / module / "build/generated").mkdir(parents=True, exist_ok=True)
        check(build, module, "target.sourceSets.main.java.srcDir(target.provider { externalSources })", "ARCH-GUARD-B04")
        check(build, module, "target.sourceSets.main.java.srcDir(duplicate)", "ARCH-GUARD-B05")
        check(build, module, "target.tasks.named('compileJava').get().source(externalSources)", "ARCH-GUARD-B04")
        check(build, module, "target.sourceSets.main.java.srcDir(duplicate)", "ARCH-GUARD-B05",
              "/* header */ package com.autovoice. /* split */ safety;")
        if build == "AutoVoice":
            check(build, module, "target.tasks.named('compileKotlin').get().source(externalSources)", "ARCH-GUARD-B04")
