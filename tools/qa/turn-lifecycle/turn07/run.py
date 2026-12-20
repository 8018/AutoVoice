"""Run from any directory with Python 3.12+ and JDK 21 on Windows."""
import os
from pathlib import Path
import subprocess
import sys
import tarfile
import tempfile
import zipfile
import xml.etree.ElementTree as ET

SHA = "7bf6d4e17f734e00fe63d209b4230eadcdc9063d"
HERE = Path(__file__).resolve().parent
OUT = Path(tempfile.gettempdir()) / "av-supplement-o"
OUT.mkdir(exist_ok=True)
env = os.environ.copy()
env.setdefault("JAVA_HOME", str(Path.home() / ".jdks/openjdk-21.0.2"))
env["PATH"] = env["JAVA_HOME"] + "/bin;" + env["PATH"]


negative = sys.argv[1:] == ["--negative"]
env["TURN07_WRONG_TARGET"] = str(int(negative))


def run(backend):
    with tempfile.TemporaryDirectory(prefix="av-o-", delete=True) as tmp:
        root = Path(tmp)
        server = root / "AutoVoiceServer"
        output = root / "report"
        output.mkdir()
        env["TURN07_BACKEND"] = backend
        with (output / "run.log").open("wb") as log:
            def command(cwd, *args):
                line = f"{cwd}> {subprocess.list2cmdline(args)}\n"
                log.write(line.encode())
                log.flush()
                subprocess.run(args, cwd=cwd, env=env, stdout=log,
                               stderr=subprocess.STDOUT, check=True)

            log.write(f"TURN-07 TURN07_WRONG_TARGET={int(negative)} TURN07_BACKEND={backend}\n".encode())
            command(HERE, "git", "-C", str(HERE.parents[3]), "archive",
                    "--format=tar", "--output=" + str(root / "src.tar"),
                    SHA, "--", "AutoVoiceServer", "shared")
            with tarfile.open(root / "src.tar") as archive:
                archive.extractall(root, filter="data")
            test = server / "gateway/src/test/java/com/autovoice/server/gateway/Turn07Test.java"
            with test.open("xb") as target:
                target.write((HERE / test.name).read_bytes())
            log.write(f"overlay {test}\n".encode())
            command(server, env["JAVA_HOME"] + "/bin/java.exe", "-version")
            name = "com.autovoice.server.gateway.Turn07Test"
            try:
                command(server, str(server / "gradlew.bat"), "--offline", "--no-build-cache",
                        "--max-workers=2", "-PvoiceBackend=" + backend, ":gateway:test",
                        "--tests", name + (".independentDevices" if negative else ""))
            except subprocess.CalledProcessError:
                if not negative:
                    raise
            else:
                if negative:
                    raise RuntimeError("Wrong socket was not detected")
        xml = server / "gateway/build/test-results/test/TEST-com.autovoice.server.gateway.Turn07Test.xml"
        suite = ET.parse(xml).getroot()
        if negative:
            failure = suite.find("testcase/failure")
            if failure is None or "live stream cancelled" not in failure.get("message", ""):
                raise RuntimeError("Unexpected negative control failure")
        elif any(int(suite.get(k)) for k in ("errors", "failures", "skipped")) or int(suite.get("tests")) != 5:
            raise RuntimeError(suite.attrib)
        with zipfile.ZipFile(OUT / (backend + ("-negative.zip" if negative else ".zip")), "w", zipfile.ZIP_DEFLATED) as z:
            for path in (xml, output / "run.log", HERE / test.name, Path(__file__)):
                z.write(path, path.name)
        print(backend, suite.attrib)


for name in ("classic", "omni"):
    run(name)
