"""Build local example Debug APKs using cached Gradle only. No installation."""
import hashlib
import os
from pathlib import Path
import re
import subprocess
import zipfile


ROOT = Path(__file__).resolve().parents[1]
ORIGIN = "https://voice.example.invalid"
CHANNELS = ("open", "iflytek")


def verify_fields(module, channel, expected):
    directory = ROOT / module / "build/generated/source/buildConfig" / channel / "debug"
    source, = directory.rglob("BuildConfig.java")
    config = source.read_text(encoding="utf-8")
    for key, value in expected.items():
        if not re.search(rf'\bString\s+{key}\s*=\s*"{re.escape(value)}";', config):
            raise SystemExit(f"{channel}: unexpected or missing {key}")


def verify_config(origin):
    for channel in CHANNELS:
        verify_fields("app", channel, {
            "INVITE_ORIGIN": origin, "SELF_HOSTED_GATEWAY": "",
            "GATEWAY_AUTH_TOKEN": "", "TELEMETRY_ACCESS_TOKEN": "", "AMAP_ANDROID_KEY": "",
        })
        verify_fields("engine/channels", channel, {
            "XFYUN_APPID": "", "XFYUN_API_KEY": "", "XFYUN_API_SECRET": "",
        })
        print(channel, "invite" if origin else "offline", "BuildConfig OK", flush=True)


def main():
    if (ROOT / "local.properties").exists():
        raise SystemExit("Use a clean worktree without local.properties and set ANDROID_HOME")
    home = Path(os.environ.get("GRADLE_USER_HOME", Path.home() / ".gradle"))
    executable = "gradle.bat" if os.name == "nt" else "gradle"
    gradle = next(home.glob("wrapper/dists/gradle-8.9-bin/*/gradle-8.9/bin/" + executable), None)
    if not gradle:
        raise SystemExit("Gradle 8.9 missing from local wrapper cache")
    command = [str(gradle), "--offline", "--max-workers=2", "-PuseIflytekStub=true",
               "-PprivateSdkCredentials=false", "-PselfHostedGateway="]
    tasks = [f":{module}:generate{channel.title()}DebugBuildConfig"
             for channel in CHANNELS for module in ("app", "engine:channels")]
    subprocess.run(command + tasks + ["verifyCommunicationBoundary"], check=True, cwd=ROOT)
    verify_config("")
    subprocess.run(command + ["-PinviteOrigin=" + ORIGIN,
                   ":common:test", "--tests", "*GatewayInviteTest", "--tests", "*InviteClientTest",
                   ":app:testOpenDebugUnitTest", "--tests", "*CloudAccessTest",
                   ":app:testIflytekDebugUnitTest", "--tests", "*CloudAccessTest",
                   ":app:assembleOpenDebug", ":app:assembleIflytekDebug"], check=True, cwd=ROOT)
    verify_config(ORIGIN)
    for channel in CHANNELS:
        apk, = (ROOT / "app/build/outputs/apk" / channel / "debug").glob("*.apk")
        with zipfile.ZipFile(apk) as archive:
            if not any(ORIGIN.encode() in archive.read(name) for name in archive.namelist()
                       if re.fullmatch(r"classes\d*\.dex", name)):
                raise SystemExit(f"{channel}: invite origin missing from DEX")
        with apk.open("rb") as file:
            print(apk.name, "SHA256", hashlib.file_digest(file, "sha256").hexdigest())


if __name__ == "__main__":
    main()
