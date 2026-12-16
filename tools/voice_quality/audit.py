"""Read-only, independent recomputation of quality v1 using only the Python standard library."""
import argparse
from collections import Counter, defaultdict
import json
import math
from pathlib import Path
import sqlite3
import sys


def differences(expected, actual, prefix=""):
    errors = []
    for key, value in expected.items():
        name = prefix + key
        other = actual.get(key)
        if isinstance(value, dict) and isinstance(other, dict):
            errors.extend(differences(value, other, name+"."))
        elif key == "meanMs" and isinstance(other, (float, int)) and value is not None:
            if abs(other-value) > .01:
                errors.append(name)
        elif key not in actual or value != other:
            errors.append(name)
    return errors


def classify(events):
    arb, exe, play, cache, routes = set(), set(), set(), set(), set()
    bad = conflict = False
    for stage, raw in events:
        try:
            p = json.loads(raw)
            if not isinstance(p, dict):
                p = {}
        except (ValueError, TypeError):
            bad = True
            p = {}
        result, event = p.get("result"), p.get("event")
        if stage == "device_arbiter":
            if p.get("reason") == "both_failed":
                arb.add("failed")
            elif p.get("reason") == "cloud_timeout_use_local":
                arb.add("fallback")
            else:
                arb.add("routed" if p.get("route") in ("local", "cloud") else "unknown")
        elif stage == "execute":
            exe.add(result if result in ("failed", "rejected", "duplicate", "applied") else "unknown")
        elif stage == "tts_play_end":
            conflict |= event is not None and result is not None and event != result
            play.add("failed" if "failed" in (event, result) else
                     "completed" if "completed" in (event, result) else "unknown")
        elif stage == "tts_play_interrupted":
            play.add("interrupted")
        elif stage in ("tts_play_request", "tts_play_start"):
            play.add("pending")
        elif stage in ("tts_cache_hit", "tts_cache_miss"):
            cache.add(stage.split("_")[-1])
        elif stage == "cloud_arbiter" and str(p.get("route") or "").strip():
            routes.add(str(p["route"]))

    def select(values, order):
        return next((v for v in order.split() if v in values), "absent")

    route = next(iter(routes), None)
    outcome = {
        "arbiter": select(arb, "failed fallback routed unknown"),
        "execution": select(exe, "failed rejected applied duplicate unknown"),
        "playback": select(play, "failed interrupted completed unknown pending")
    }
    outcome["primary"] = next((k for k, v in outcome.items() if v == "failed"), "none")
    outcome["cache"] = "mixed" if len(cache) > 1 else next(iter(cache), "absent")
    outcome["route"] = ("multiple" if len(routes) > 1 else "absent" if not routes else
                        route if route in ("llm", "cloud", "nlu-traditional") else "other")
    return outcome, bad, conflict


def recompute(db, summary):
    groups = {
        "primary": "arbiter execution playback none", "arbiter": "failed routed fallback unknown absent",
        "execution": "failed rejected applied duplicate unknown absent",
        "playback": "failed interrupted completed pending unknown absent",
        "route": "cloud llm nlu-traditional multiple other absent", "cache": "hit miss mixed absent",
        "span": "missing invalid valid"
    }
    answer = {k: Counter(dict.fromkeys(v.split(), 0)) for k, v in groups.items()}
    samples = []
    ids = defaultdict(list)
    bad = conflicts = missing = 0
    lo, hi, device = summary["from"], summary["to"], summary.get("device")
    for uid, dev, start, end, created in db.execute(
            "SELECT utterance_id,device_id,start_ms,end_ms,created_ms FROM rounds WHERE source='button'"):
        if device and dev != device:
            continue
        if not start or start < 0:
            missing += int(created is not None and lo <= created < hi)
            continue
        if not lo <= start < hi:
            continue
        ids["all"].append(uid)
        outcome, malformed, conflict = classify(db.execute(
            "SELECT stage,payload_json FROM events WHERE utterance_id=?", (uid,)))
        bad += malformed
        conflicts += conflict
        if outcome["primary"] != "none":
            ids["abnormal=true"].append(uid)
        for key, val in outcome.items():
            answer[key][val] += 1
            ids[key+"="+val].append(uid)
        state = "missing" if not end or end < 0 else "valid" if 0 < end-start <= 86400000 else "invalid"
        answer["span"][state] += 1
        ids["spanState="+state].append(uid)
        if state == "valid":
            samples.append(end-start)
    samples.sort()
    n = len(samples)
    answer["span"]["meanMs"] = sum(samples)/n if n else None
    for p in (50, 95, 99):
        answer["span"][f"p{p}Ms"] = samples[math.ceil(p*n/100)-1] if n else None
    answer.update(total=len(ids["all"]), abnormal=len(ids["abnormal=true"]), missingStart=missing,
                  badPayloadRounds=bad, conflictRounds=conflicts)
    return answer, ids


def audit(path, folder):
    summary = json.loads((folder / "summary.json").read_text(encoding="utf8"))
    with sqlite3.connect(path.resolve().as_uri()+"?mode=ro", uri=True) as db:
        answer, ids = recompute(db, summary)
    errors = differences(answer, summary)
    pages = json.loads((folder / "ids.json").read_text(encoding="utf8"))
    if not {"all", "abnormal=true"} <= pages.keys():
        raise ValueError("missing all or abnormal=true IDs")
    for key, values in pages.items():
        if sorted(values) != sorted(ids[key]):
            errors.append("ids."+key)
    print(json.dumps({"rounds": answer["total"], "filters": len(pages), "differences": errors}))
    return int(bool(errors))


if __name__ == "__main__":
    cli = argparse.ArgumentParser()
    cli.add_argument("--db", required=True, type=Path)
    cli.add_argument("--export", required=True, type=Path)
    args = cli.parse_args()
    try:
        sys.exit(audit(args.db, args.export))
    except (OSError, ValueError, KeyError, sqlite3.Error) as exc:
        print(type(exc).__name__, file=sys.stderr)
        sys.exit(2)
