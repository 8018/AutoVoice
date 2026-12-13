"""Dev-only quality maintenance. Run via the protected dev deployment job."""
import ctypes as ct
import io
import json
import os
import shutil
import sqlite3
import subprocess
import sys
import tempfile
import time
import zipfile
from contextlib import closing
from pathlib import Path
from urllib.error import HTTPError
from urllib.parse import quote, urlencode
from urllib.request import build_opener, ProxyHandler, Request

UNIT = "autovoice-dev-gateway.service"
ROOT = Path("/opt/autovoice-dev")
CONF = Path("/etc/systemd/system") / (UNIT + ".d") / "80-voice-quality.conf"
API = "http://127.0.0.1:8090"
OPENER = build_opener(ProxyHandler({}))


def require(ok, message):
    if not ok:
        raise RuntimeError(message)


def service(*args):
    return subprocess.check_output(["systemctl", *args], timeout=120).decode().strip()


def check_artifact(jar):
    with zipfile.ZipFile(jar) as app:
        libs = [n for n in app.namelist() if n.startswith("BOOT-INF/lib/telemetry") and n.endswith(".jar")]
        require(len(libs) == 1, "Missing or ambiguous telemetry module")
        with zipfile.ZipFile(io.BytesIO(app.read(libs[0]))) as module:
            require("com/autovoice/server/telemetry/QualityClientGuard.class" in module.namelist(),
                    "Deploy the restricted management build before enabling")


def database():
    # Spring's relaxed binding also accepts the original dev DB_PATH spelling.
    values = {}
    for line in Path("/etc/autovoice-dev/.env").read_text().splitlines():
        key, _, value = line.partition("=")
        if key.strip() in ("AUTOVOICE_TELEMETRY_DB", "AUTOVOICE_TELEMETRY_DB_PATH"):
            values[key.strip()] = value.strip().strip("'\"")
    candidates = [ROOT / "telemetry.db", Path("/tmp/autovoice-telemetry/telemetry.db")]
    candidates += [Path(v) for v in values.values() if v]
    found = {p.resolve() for p in candidates if p.is_file()}
    require(len(found) == 1, "Cannot unambiguously locate the dev telemetry database")
    path = found.pop()
    require(ROOT in path.parents or path == candidates[1], "Unexpected database location")
    fs = subprocess.check_output(["findmnt","-T",str(path),"-n","-o","FSTYPE"]).decode().strip()
    require(fs in ("ext4","xfs","btrfs","ext3","tmpfs"), "Local SQLite storage required")
    return path


def legacy_backup(path, target):
    """Python 3.6 does not expose SQLite's online backup API. Use the same native library."""
    import _sqlite3
    lib = ct.CDLL(_sqlite3.__file__)
    handle = ct.c_void_p
    string = ct.c_char_p
    integer = ct.c_int

    def bind(name, result, *types):
        fn = getattr(lib,"sqlite3_"+name)
        fn.argtypes, fn.restype = types, result
        return fn

    open_db = bind("open_v2", integer, string, ct.POINTER(handle), integer, string)
    close = bind("close", integer, handle)
    begin = bind("backup_init", handle, handle, string, handle, string)
    step = bind("backup_step", integer, handle, integer)
    finish = bind("backup_finish", integer, handle)
    src, dst = handle(), handle()
    try:
        require(open_db(os.fsencode(path),ct.byref(src),1,None) == 0, "Cannot open backup source")
        require(open_db(os.fsencode(target),ct.byref(dst),6,None) == 0, "Cannot create backup")
        snapshot = begin(dst,b"main",src,b"main")
        require(snapshot, "Cannot start online backup")
        try:
            deadline = time.monotonic()+120
            while True:
                code = step(snapshot,512)
                if code == 101:  # SQLITE_DONE
                    break
                require(code in (0,5,6) and time.monotonic()<deadline, "Online backup failed or busy")
                if code:
                    time.sleep(.1)
        finally:
            require(finish(snapshot) == 0, "SQLite backup did not finish")
    finally:
        close(src)
        close(dst)


def backup(path):
    folder = ROOT / "quality-backup"
    folder.mkdir(mode=0o700, exist_ok=True)
    require(shutil.disk_usage(folder).free > path.stat().st_size * 2 + 512 * 1024**2,
            "Insufficient space for SQLite backup")
    with tempfile.TemporaryDirectory(dir=str(folder)) as tmp:
        target = Path(tmp) / "snapshot.db"
        if hasattr(sqlite3.Connection,"backup"):
            with closing(sqlite3.connect(path.as_uri()+"?mode=ro", uri=True)) as src, closing(sqlite3.connect(str(target))) as dst:
                src.backup(dst, pages=512)
        else:
            legacy_backup(path, target)
        with closing(sqlite3.connect(str(target))) as dst:
            require(dst.execute("pragma quick_check").fetchone() == ("ok",), "Backup failed quick_check")
            dst.execute("SELECT utterance_id FROM rounds LIMIT 1")
            dst.execute("SELECT stage FROM events LIMIT 1")
        # Keep only the last verified snapshot. Never copy a live WAL database file.
        os.chmod(target, 0o600)
        os.replace(target, folder/"telemetry.db")
    print("Verified SQLite backup on local storage", flush=True)


def get(path):
    with OPENER.open(Request(API+path), timeout=12) as r:
        require(r.status == 200, "Unexpected HTTP response")
        return r.read()


def restart():
    service("daemon-reload")
    service("restart", UNIT)
    for _ in range(90):
        try:
            get("/health/ready")
            return
        except OSError:
            time.sleep(1)
    raise RuntimeError("Gateway did not become ready")


def verify():
    get("/telemetry/index.html")
    for attempt in range(3):
        end = int(time.time()*1000)
        bounds = {"from":end-604800000,"to":end}
        summary = json.loads(get("/api/telemetry/quality/summary?"+urlencode(bounds)))
        require(summary["metricVersion"] == "v1", "Unexpected quality version")
        require(sum(summary["primary"].values()) == summary["total"], "Primary count mismatch")
        require(summary["total"]-summary["primary"]["none"] == summary["abnormal"], "Union mismatch")
        for group in ("execution","arbiter","playback"):
            require(sum(summary[group].values()) == summary["total"], "Stage count mismatch")
        params = urlencode(dict(bounds, snapshot=summary["snapshot"]))
        try:
            base = "/api/telemetry/quality/rounds"
            page = json.loads(get(base+"?"+params))
            failed = json.loads(get(base+"?"+params+"&abnormal=true"))
            require(page["total"] == summary["total"] and failed["total"] == summary["abnormal"],
                    "Drilldown count mismatch")
            if page["items"]:
                uid = page["items"][0]["utteranceId"]
                detail = json.loads(get(base+"/"+quote(uid,safe="")+"?"+params))
                require(detail["fact"]["utteranceId"] == uid, "Detail ID mismatch")
            get("/api/telemetry/navigation/stats?"+urlencode(dict(bounds,to=end-1)))
            print("Summary, stage counts, lists and navigation OK. Detail:",
                  "OK" if page["items"] else "skipped (empty window)", flush=True)
            return
        except HTTPError as exc:
            if exc.code != 409 or attempt == 2:
                raise


def write_conf(content):
    if content is None:
        CONF.unlink()
        return
    CONF.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile(dir=str(CONF.parent), delete=False) as target:
        target.write(content)
    os.replace(target.name, CONF)


def main(action):
    require(action in ("verify","enable","disable"), "Unknown operation")
    require(service("show",UNIT,"-p","WorkingDirectory","--value") == str(ROOT), "Unexpected gateway")
    check_artifact(ROOT/"app.jar")
    get("/health/ready")
    if action == "verify":
        verify()
        return
    previous = CONF.read_bytes() if CONF.exists() else None
    require(previous is None or previous.startswith(b"# AutoVoice managed quality\n"), "Unknown drop-in")
    enabled = action == "enable"
    if enabled:
        path = database()
        if previous is None or b"QUALITY_ENABLED=true" not in previous:
            backup(path)
    desired = ("# AutoVoice managed quality\n[Service]\nEnvironment=SERVER_FORWARD_HEADERS_STRATEGY=none\n"
               "Environment=AUTOVOICE_TELEMETRY_QUALITY_RESTRICTED=true\n"
               "Environment=AUTOVOICE_TELEMETRY_QUALITY_ENABLED="+str(enabled).lower()+"\n").encode()
    if desired != previous:
        write_conf(desired)
    try:
        if desired != previous:
            restart()
        if enabled:
            verify()
            with sqlite3.connect(path.as_uri()+"?mode=ro", uri=True) as db:
                require(db.execute("PRAGMA journal_mode").fetchone()[0] == "wal", "WAL not active")
        else:
            try:
                get("/api/telemetry/quality/summary?from=1&to=2")
            except HTTPError as e:
                require(e.code == 404,"Unexpected disabled response")
            else:
                raise RuntimeError("Quality still enabled")
    except Exception:
        if desired != previous:
            write_conf(previous)
            restart()
        raise
    print("Dev gateway ready, requested state verified", flush=True)


if __name__ == "__main__":
    try:
        main(sys.argv[1])
    except Exception as exc:
        # Do not print request paths, round IDs, device names or raw event data.
        print(str(exc) if isinstance(exc, RuntimeError) else type(exc).__name__, file=sys.stderr)
        sys.exit(1)
