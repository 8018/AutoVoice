"""Disposable loopback test only. Invoked by QualityLoadTest."""
import argparse
import concurrent.futures
import json
import math
import os
from pathlib import Path
import sqlite3
import threading
import time
from urllib.parse import urlencode, urlsplit
from urllib.request import Request, build_opener, ProxyHandler, HTTPRedirectHandler
from audit import audit, recompute, differences


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, *args):
        return None


def now():
    return int(time.time() * 1000)


def run(args):
    base = urlsplit(args.base_url)
    if base.hostname != "127.0.0.1" or base.scheme != "http" or not args.db.name.startswith("quality-load-"):
        raise ValueError("Use QualityLoadTest with an isolated database")
    args.output.mkdir(parents=True, exist_ok=True)
    db = sqlite3.connect(args.db, timeout=10)
    if db.execute("select count(*) from rounds").fetchone()[0] != 0:
        raise ValueError("refusing to seed a populated database")
    end = now()
    bounds = {"from": end - 604800000, "to": end, "device": "fixture"}
    stages = ["device_arbiter", "execute", "tts_play_end"] + ["vad"] * (args.events-3)

    def request(path, data=None):
        token = os.environ["QUALITY_WRITE" if data else "QUALITY_ADMIN"]
        req = Request(args.base_url+"/api/telemetry/"+path,
                      data=json.dumps(data).encode() if data else None,
                      headers={"X-Telemetry-Token": token, "Content-Type": "application/json"})
        with build_opener(ProxyHandler({}), NoRedirect()).open(req, timeout=15) as r:
            return json.loads(r.read() or b"{}")

    def fields(i):
        return ({"route": "cloud"}, {"result": "failed" if i % 10 == 0 else "applied"},
                {"event": "completed"}) + ({},) * (args.events-3)

    # Exercise both ingestion paths and compare the resulting API to the independent reader.
    sample = json.loads(Path(__file__).with_name("g1.json").read_text())
    g1 = {"from": 1000, "to": 10000, "device": "A"}
    for row in sample["rounds"]:
        events = [{"stage": stage, "payload": payload, "tsMs": row["start"], "level": "info"}
                  for uid, stage, payload in sample["events"][:-1] if uid == row["id"]]
        request("round", {"utteranceId": row["id"], "source": "button", "deviceId": "A",
                          "startMs": row["start"], "endMs": row["end"], "events": events})

    def wait_for(expected):
        for _ in range(100):
            response = request("quality/summary?"+urlencode(g1))
            if response["total"] == 6 and response["abnormal"] == expected:
                return response
            time.sleep(.05)
        raise AssertionError(response)

    wait_for(2)
    uid, stage, payload = sample["events"][-1]
    request("events", {"utteranceId": uid, "events": [
        {"stage": stage, "payload": payload, "tsMs": 11000, "level": "error"}]})
    final = wait_for(3)
    pages = {}
    for key in ["all", "abnormal=true"] + [k+"="+v for k in ("primary", "arbiter", "execution", "playback")
                                           for v in final[k]] + ["spanState="+v for v in ("valid","missing","invalid")]:
        params = dict(g1, snapshot=final["snapshot"])
        result = request("quality/rounds?"+urlencode(params)+("" if key == "all" else "&"+key))
        pages[key] = [item["utteranceId"] for item in result["items"]]
    fixture = args.output / "g1"
    fixture.mkdir(exist_ok=True)
    (fixture / "summary.json").write_text(json.dumps(final))
    (fixture / "ids.json").write_text(json.dumps(pages))
    with sqlite3.connect(fixture / "backup.db") as backup:
        db.backup(backup)
    assert audit(fixture / "backup.db", fixture) == 0

    with db:
        for i in range(args.rounds):
            uid = f"q{i}"
            start = bounds["from"] + i * (604000000 // args.rounds)
            db.execute("insert into rounds(utterance_id,source,device_id,start_ms,end_ms,created_ms) "
                       "values(?,'button','fixture',?,?,?)", (uid, start, start+100+i%700, end))
            db.executemany("insert into events(utterance_id,stage,ts_ms,level,payload_json) values(?,?,?,'info',?)",
                           [(uid, st, start+j, json.dumps(p)) for j,(st,p) in enumerate(zip(stages, fields(i)))])
    query = "quality/summary?"+urlencode(bounds)
    print("seeded", args.rounds, args.events, flush=True)
    for _ in range(3):
        assert request(query)["total"] == args.rounds
    stop = threading.Event()
    sent = {}
    seen = {}
    times = []

    def writer():
        i = 0
        tick = time.monotonic()
        while not stop.is_set():
            uid = f"w{i}"
            sent[uid] = time.monotonic()
            request("round", {"utteranceId": uid, "source": "button", "deviceId": "fixture",
                              "startMs": end-1000, "endMs": end-500,
                              "events": [{"stage": st, "payload": payload, "level": "info", "tsMs": end-900+j}
                                         for j,(st,payload) in enumerate(zip(stages, fields(i)))]})
            i += 1
            tick += 1 / args.writes_per_second
            stop.wait(max(0, tick-time.monotonic()))

    def reader(i):
        start = time.monotonic()
        assert request(query)["total"] >= args.rounds
        times.append(round(1000*(time.monotonic()-start), 2))
        if i % 10 == 0:
            print(i, times[-1], flush=True)

    def observe():
        for uid in list(sent):
            if uid not in seen and db.execute("select count(*) from events where utterance_id=?", (uid,)).fetchone()[0] == args.events:
                seen[uid] = round(1000*(time.monotonic()-sent[uid]), 2)

    with concurrent.futures.ThreadPoolExecutor(args.readers+1) as pool:
        writing = pool.submit(writer)
        pending = [pool.submit(reader, i) for i in range(100)]
        try:
            while not all(f.done() for f in pending):
                observe()
                time.sleep(0.05)
            for f in pending:
                f.result()
        finally:
            stop.set()
            writing.result()
    for _ in range(200):
        observe()
        if len(seen) == len(sent):
            break
        time.sleep(0.05)

    def save(name, obj):
        (args.output / name).write_text(json.dumps(obj, indent=2), encoding="utf8")

    summary = request(query)
    save("summary.json", summary)
    save("timings.json", {"reads": times, "writes": seen})
    stats = {"sqlite": sqlite3.sqlite_version, "seed": args.rounds, "events": args.events,
             "readers": args.readers, "sent": len(sent), "missing": len(sent)-len(seen),
             "p95ReadMs": sorted(times)[94], "p95WriteMs": sorted(seen.values())[math.ceil(len(seen)*.95)-1]}
    print(stats, flush=True)
    save("metrics.json", stats)
    with sqlite3.connect(args.output / "backup.db") as backup:
        db.backup(backup)
        expected, _ = recompute(backup, summary)
        diff = differences(expected, summary)
        print("load summary differences", diff, flush=True)
        assert not diff
    db.close()
    assert len(seen) == len(sent) and summary["total"] == args.rounds+len(sent)
    assert stats["p95ReadMs"] <= 1000 and stats["p95WriteMs"] <= 2000


if __name__ == "__main__":
    cli = argparse.ArgumentParser()
    cli.add_argument("--base-url", required=True)
    cli.add_argument("--db", type=Path, required=True)
    cli.add_argument("--output", type=Path, required=True)
    cli.add_argument("--rounds", type=int, default=10000)
    cli.add_argument("--events", type=int, default=20)
    cli.add_argument("--readers", type=int, default=2)
    cli.add_argument("--writes-per-second", type=int, default=5)
    run(cli.parse_args())
