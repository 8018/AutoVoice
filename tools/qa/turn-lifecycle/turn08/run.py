"""Run from a Windows checkout with JDK 21 and the Android SDK configured."""
import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import tarfile
import tempfile
import xml.etree.ElementTree as ET

SHA = "7bf6d4e17f734e00fe63d209b4230eadcdc9063d"
HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[3]
OUT = Path(os.environ["TEMP"]) / "av-supplement-p"
OUT.mkdir(exist_ok=True)
work = Path(tempfile.mkdtemp(prefix="p", dir=OUT))
src = work / "src"
archive = work / "source.tar"
commands = []
env = dict(os.environ)
java = Path(env.get("JAVA_HOME") or Path.home() / ".jdks/openjdk-21.0.2")
if java.exists():
    env["JAVA_HOME"] = str(java)
    env["PATH"] = str(java / "bin") + os.pathsep + env["PATH"]
sdk = env.get("ANDROID_HOME") or env.get("ANDROID_SDK_ROOT")
if not sdk:
    raise SystemExit("Set ANDROID_HOME or ANDROID_SDK_ROOT to the Android SDK directory.")
env["ANDROID_HOME"] = sdk
env["ANDROID_SDK_ROOT"] = env["ANDROID_HOME"]
version = subprocess.check_output([str(Path(env["JAVA_HOME"]) / "bin/java.exe"), "-version"], env=env, stderr=subprocess.STDOUT, text=True)
assert 'version "21' in version
print(work, flush=True)
cmd = ["git", "archive", "-o", str(archive), SHA]
commands.append(subprocess.list2cmdline(cmd))
subprocess.run(cmd, cwd=ROOT, check=True)
with tarfile.open(archive) as tar:
    tar.extractall(src, filter="data")
archive.unlink()
server = src / "AutoVoiceServer"
client = src / "AutoVoice"
flags = ["--offline", "--max-workers=2", "--no-build-cache", "--console=plain"]


def start(folder, log, args):
    cmd = [str(folder / "gradlew.bat"), *flags, *args]
    line = str(folder) + " > " + subprocess.list2cmdline(cmd)
    print(line, flush=True)
    commands.append(line)
    with log.open("wb") as stream:
        return subprocess.Popen(cmd, cwd=folder, env=env, stdout=stream, stderr=subprocess.STDOUT)


def totals(folder, module):
    files = list((folder / module / "build/test-results/test").glob("TEST-*.xml"))
    assert files
    return {k: sum(int(ET.parse(f).getroot().get(k)) for f in files)
            for k in ("tests", "skipped", "failures", "errors")}


def run(backend):
    report = work / backend
    report.mkdir()
    port = report / "port"
    env.update(AUTOVOICE_SPEECH_BACKEND=backend, P_PORT=str(port))
    n = len(commands)
    cloud = start(server, report / "server.log", [":gateway:test", "--tests", "*Turn08ServerTest", "--rerun"])
    device = start(client, report / "client.log", ["--configure-on-demand", "-I", str(HERE / "overlay.gradle"),
                                                  ":dm:test", "--tests", "*Turn08ClientTest", "--rerun"])
    codes = [cloud.wait(), device.wait()]
    if codes != [0, 0]:
        raise RuntimeError(f"{report} exits {codes}")
    for folder, module, name in [(server, "gateway", "Server"), (client, "dm", "Client")]:
        xml, = (folder / module / "build/test-results/test").glob(f"TEST-*Turn08{name}Test.xml")
        assert totals(folder, module) == dict(tests=1, skipped=0, failures=0, errors=0)
        shutil.copy(xml, report)
    port.unlink()
    logs = [f.read_text(encoding="utf8", errors="replace") for f in report.iterdir()]
    if any(key in log for key in ('resumeToken', 'authToken', 'Authorization:', 'dataBase64') for log in logs):
        raise ValueError("unexpected sensitive field")
    for file in HERE.iterdir():
        if file.is_file():
            shutil.copy(file, report)
    (report / "commands.txt").write_text("\n".join([SHA, version, "AUTOVOICE_SPEECH_BACKEND=" + backend,
        "P_PORT=" + str(port), *baseline, *commands[n:], "exit=" + str(codes)]), encoding="utf8")
    for file in work.glob("*.log"):
        shutil.copy(file, report)
    (report / "sha256.txt").write_text("".join(
        hashlib.sha256(f.read_bytes()).hexdigest() + "  " + f.name + "\n" for f in sorted(report.iterdir())))
    path = shutil.make_archive(str(OUT / backend), "zip", report)
    print(path, hashlib.sha256(Path(path).read_bytes()).hexdigest(), flush=True)


for folder, args, modules in [
    (server, [":gateway:test"], ["gateway"]),
    (client, ["--configure-on-demand", ":common:test", ":engine:test", ":dm:test",
              "-x", ":engine:jacocoTestReport", "-x", ":common:jacocoTestReport"], ["common","engine","dm"])
]:
    code = start(folder, work / (folder.name + ".log"), args).wait()
    if code:
        raise RuntimeError(f"{folder} baseline exit {code}")
    for module in modules:
        commands.append(module + " " + str(totals(folder, module)))
baseline = commands.copy()
shutil.copy(HERE / "Turn08ServerTest.java", server / "gateway/src/test/java")
shutil.copy(HERE / "Turn08ClientTest.kt", client / "dm/src/test/kotlin")
for name in ("classic", "omni"):
    run(name)
