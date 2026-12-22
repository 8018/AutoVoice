"""Read-only validation of a sanitized four-file candidate. No runtime probes."""
import argparse
import hashlib
from pathlib import Path, PurePosixPath
import re
import sys

TEMPLATES = Path(__file__).parent / "templates"
# Reviewed, LF-normalized baselines. Never use the candidate as a policy source.
PINS = {
    "gateway.properties": "14586ac63df87d5bf1889a0ab06191afd0419a4a7f1f9260ab2d815142582617",
    "skill-manager.properties": "bdeede21ec33472a4f25a15248c265719d7583f63d1f436289316c4c6409d314",
    "tts-server.properties": "4fca8869fdbc1b093d9086ea03ad0ee047f607da3d659dde5cb62e1c957bc7bf",
    "boundary.properties": "1f392f97ba6683d298ea77e5d93d85f5089334a354ec683ed884181bf32b9df0",
}


class Rejected(Exception):
    pass


def require(ok, reason):
    if not ok:
        raise Rejected(reason)


def read(path, pin=None):
    require(path.is_file() and not path.is_symlink(), "expected regular files")
    with path.open("rb") as stream:
        raw = stream.read(32769)
    require(len(raw) <= 32768, "oversize file")
    raw = raw.replace(b"\r\n", b"\n")
    if pin:
        require(hashlib.sha256(raw).hexdigest() == pin, "reviewed policy changed")
    fields = {}
    for line in raw.decode("ascii").removesuffix("\n").split("\n"):
        key, sep, value = line.partition("=")
        require(sep and re.fullmatch(r"[a-z][a-z0-9.-]*", key) and key not in fields
                and re.fullmatch(r"[!-~]*", value) and "\\" not in value,
                "invalid syntax or duplicate key")
        fields[key] = value
    return fields


def host(origin, template):
    require(origin.startswith("https://"), "HTTPS required")
    name = origin.removeprefix("https://")
    labels = name.split(".")
    require(len(name) <= 253 and len(labels) >= 2 and re.fullmatch("[a-z]{2,63}", labels[-1])
            and all(re.fullmatch("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?", s) for s in labels)
            and labels[-1] not in ("localhost", "local"), "invalid DNS origin")
    if not template:
        require(labels[-1] != "invalid", "replace sample origins")
    return name


def check(folder, template=False):
    require(not folder.is_symlink() and {p.name for p in folder.iterdir()} == set(PINS),
            "expected only four configuration files")
    policy = {name: read(TEMPLATES / name, pin) for name, pin in PINS.items()}
    data = {name: read(folder / name) for name in PINS}
    boundary = data["boundary.properties"]
    public = host(boundary.get("proxy.origin", ""), template)
    admin = host(boundary.get("admin.origin", ""), template)
    require(admin != public, "admin must be isolated")
    old = boundary.get("storage.legacy", "")
    require(re.fullmatch(r"/(?:[a-zA-Z0-9_-]+/)*[a-zA-Z0-9_-]+", old),
            "expected absolute legacy data root")
    legacy = PurePosixPath(old)
    new = PurePosixPath("/var/lib/av-invite")
    require(not new.is_relative_to(legacy) and not legacy.is_relative_to(new),
            "legacy data overlaps new storage")
    policy["boundary.properties"]["storage.legacy"] = old
    for name, required in policy.items():
        require(data[name].keys() == required.keys(), name + " missing or extra fields")
        for key, pattern in required.items():
            expected = pattern.replace("voice.example.invalid", public).replace("admin.example.invalid", admin)
            require(data[name][key] == expected, name + " rejected field " + key)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--templates", action="store_true")
    mode.add_argument("--candidate", type=Path)
    args = parser.parse_args()
    try:
        check(TEMPLATES if args.templates else args.candidate, args.templates)
    except Rejected as exc:
        print("DENY", exc, file=sys.stderr)
        return 1
    except (OSError, UnicodeError, ValueError):
        print("DENY unreadable configuration", file=sys.stderr)
        return 1
    print("PASS offline", "templates" if args.templates else "candidate", "only")
    return 0


if __name__ == "__main__":
    sys.exit(main())
