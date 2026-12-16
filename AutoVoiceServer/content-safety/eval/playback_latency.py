"""Aggregate device event timestamps without printing utterances, identifiers or replies."""
import argparse
from collections import Counter, defaultdict
import json
from math import ceil
from pathlib import Path


def summarize(paths):
    rounds = defaultdict(set)
    for path in paths:
        for row in json.loads(path.read_text(encoding="utf-8-sig"))["rounds"]:
            uid = row["utterance_id"]
            if not uid:
                raise ValueError("missing utterance id")
            for event in row["events"]:
                rounds[uid].add((event["ts_ms"], event["stage"]))
    series = defaultdict(list)
    skipped = Counter()
    for events in rounds.values():
        stamps = defaultdict(list)
        for ts, stage in sorted(events):
            stamps[stage].append(ts)
        if not stamps["tts_play_start"]:
            skipped["no_start"] += 1
            continue
        start = stamps["tts_play_start"][0]
        requests = [ts for ts in stamps["tts_play_request"] if ts <= start]
        if not requests:
            skipped["missing_request"] += 1
            continue
        request = requests[-1]
        ends = [ts for ts in stamps["vad_end"] if ts <= request]
        if not ends:
            skipped["missing_vad_end"] += 1
            continue
        series["vad_to_play"].append(start - ends[-1])
        series["request_to_play"].append(start - request)
        for kind in ("hit", "miss"):
            if any(request <= ts <= start for ts in stamps["tts_cache_" + kind]):
                series["request_to_play_" + kind].append(start - request)
    results = {"rounds":len(rounds), "excluded":dict(skipped)}
    for key, values in series.items():
        values.sort()
        results[key] = {"n":len(values), "p50_ms":values[ceil(len(values)*.50)-1],
                        "p95_ms":values[ceil(len(values)*.95)-1]}
    return results


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("json", nargs="+", type=Path)
    args = parser.parse_args()
    summary = summarize(args.json)
    print(json.dumps(summary, indent=2))
    if "vad_to_play" not in summary:
        raise SystemExit("No complete timing pairs")
