"""Run frozen IO-01 with additive probes in a private copy of the lab."""
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tarfile
import tempfile

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[3]
LAB = Path("tools/qa/turn-lifecycle")
TARGET = "7bf6d4e17f734e00fe63d209b4230eadcdc9063d"
OLD = "ea83ea0cfebedd1e3af518d1e9904a66980bd1cd"


def insert(source, anchor, addition):
    if source.count(anchor) != 1:
        raise ValueError(anchor)
    return source.replace(anchor, anchor + addition)


def prepare(work, log):
    archive = ["git", "archive", "-o", str(work / "lab.tar"), TARGET, "--", str(LAB)]
    print(subprocess.list2cmdline(archive), file=log, flush=True)
    subprocess.run(archive, cwd=ROOT, check=True)
    with tarfile.open(work / "lab.tar") as tar:
        tar.extractall(work, filter="data")
    lab = work / LAB
    runner = lab / "run.ps1"
    script = insert(runner.read_text(encoding="utf-8"), '$repo = Resolve-Path "$PSScriptRoot/../../.."',
                    '\n$repo = $env:IO01_REPO')
    script = insert(script, "$child.Dispose()", '\n            Copy-Item "$name.log","$name.err" $dest')
    runner.write_text(script, encoding="utf-8")
    test = lab / "TurnLifecycleIT.kt"
    code = test.read_text(encoding="utf-8")
    code = insert(code, "variant = mode", "\n    prefixQ = path")
    code = insert(code, 'msg.payload.contains("\\"pending\\"")) {',
                  "\n                    check(heldQ.putIfAbsent(s.id, Thread.currentThread()) == null)\n                    try {")
    code = insert(code, "check(unstall.await(8, TimeUnit.SECONDS))",
                  "\n                    } finally { heldQ.remove(s.id) }")
    code = insert(code, "check(stalls.await(5, TimeUnit.SECONDS))", '\n        captureQ("before")')
    code = insert(code, 'val measurement = async(start=CoroutineStart.UNDISPATCHED) { latency("underload") }',
                  '\n        val startQ = System.nanoTime()')
    code = insert(code, "val done = withTimeoutOrNull(700) { measurement.await() } != null",
                  """
        println("OBS Q done=$done elapsedNs=${System.nanoTime()-startQ} control=$control")
        captureQ("after")
        println("OBS Q release ns=${System.nanoTime()}")""")
    test.write_text(code + "\n" + (HERE / "Capture.kt").read_text(), encoding="utf-8")
    return runner


def run(backend, dest):
    dest.mkdir(parents=True)
    env = dict(os.environ, IO01_REPO=str(ROOT), AUTOVOICE_SPEECH_BACKEND=backend,
               JAVA_HOME=os.environ.get("JAVA_HOME") or str(Path.home() / ".jdks/openjdk-21.0.2"))
    sdk = env.get("ANDROID_HOME") or env.get("ANDROID_SDK_ROOT")
    if not sdk:
        raise SystemExit("Set ANDROID_HOME or ANDROID_SDK_ROOT to the Android SDK directory.")
    env.update(ANDROID_HOME=sdk, ANDROID_SDK_ROOT=sdk)
    with tempfile.TemporaryDirectory() as tmp, (dest / "commands.log").open("w", encoding="utf8") as log:
        runner = prepare(Path(tmp), log)
        for label, sha in [("old", OLD), ("target", TARGET)]:
            folder = dest / label
            cmd = ["pwsh", "-NoProfile", "-File", str(runner), "-ServerRef", sha,
                   "-ClientRef", sha, "-Backend", backend, "-Suite", "smoke",
                   "-Cases", "IO-01", "-Out", str(folder)]
            print(subprocess.list2cmdline(cmd), file=log, flush=True)
            result = subprocess.run(cmd, cwd=ROOT, env=env, stdout=log, stderr=subprocess.STDOUT)
            print(label, result.returncode, flush=True)
            if result.returncode != int(label == "old"):
                raise RuntimeError(folder)


def package(output):
    for name in ("verify.py", "run.py", "Capture.kt", "README.md"):
        shutil.copyfile(HERE / name, output / name)
    subprocess.run([sys.executable, HERE / "verify.py", output], check=True)
    shutil.make_archive(str(output), "zip", output)


if __name__ == "__main__":
    for name in sys.argv[2:] or ["classic", "omni"]:
        output = Path(sys.argv[1]).resolve() / name
        run(name, output)
        package(output)
