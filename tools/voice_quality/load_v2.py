"""Telemetry 2.0 synthetic load / SLO driver (Python standard library only).

Not a unit test: run only against an isolated test server.  It seeds an optional
7-day, ~100k-turn synthetic corpus, then drives concurrent ingest (default
10 turns/s with 5% late batches) and four reader loops, measuring SLOs from
docs/telemetry-v2/02-architecture-implementation-acceptance.md §3.5.
"""
from __future__ import annotations
import argparse
import concurrent.futures
import gzip
import http.client
import json
import math
import os
import queue
import random
import sys
import threading
import time
from pathlib import Path
from urllib.parse import quote, urlencode, urlsplit

from load_events import (
    DAY_MS, EVENTS_PER_TURN, PROFILES, SLO_LIMITS_MS, _DOMAINS, _DOMAIN_OPS, _DOMAIN_TEXTS,
    _VARIANTS, _base_mono, _event, bulk_turns_per_batch, make_bulk_batch, make_envelope,
    make_turn_events
)

def _now_ms():
    return int(time.time() * 1000)


def percentile(values, p):
    ordered = sorted(float(value) for value in values if value is not None)
    if not ordered:
        return None
    index = max(0, math.ceil(p * len(ordered) / 100.0) - 1)
    return ordered[min(index, len(ordered) - 1)]


def latency_stats(values):
    values = [float(value) for value in values if value is not None]
    if not values:
        return {"count": 0, "p50Ms": None, "p95Ms": None, "p99Ms": None, "maxMs": None, "meanMs": None}
    ordered = sorted(values)
    return {
        "count": len(values), "p50Ms": round(percentile(ordered, 50), 3),
        "p95Ms": round(percentile(ordered, 95), 3), "p99Ms": round(percentile(ordered, 99), 3),
        "maxMs": round(ordered[-1], 3), "meanMs": round(sum(ordered) / len(ordered), 3),
    }


class Client:
    """Thread-safe stdlib HTTP client with one persistent keep-alive connection per thread.

    OkHttp on Android reuses connections; opening a fresh TCP socket for every sample would
    measure the Windows connect/close path rather than the server's ingest response time.
    """

    def __init__(self, base_url, timeout=10.0):
        self.base = base_url.rstrip("/")
        self.timeout = timeout
        self._local = threading.local()
        parsed = urlsplit(self.base)
        self._scheme = parsed.scheme or "http"
        self._host = parsed.hostname or "127.0.0.1"
        self._port = parsed.port or (443 if self._scheme == "https" else 80)
        self._base_path = parsed.path.rstrip("/")

    def _connection(self, fresh=False):
        connection = getattr(self._local, "connection", None)
        if connection is None or fresh:
            if connection is not None:
                try:
                    connection.close()
                except OSError:
                    pass
            if self._scheme == "https":
                connection = http.client.HTTPSConnection(self._host, self._port, timeout=self.timeout)
            else:
                connection = http.client.HTTPConnection(self._host, self._port, timeout=self.timeout)
            self._local.connection = connection
        return connection

    def raw_request(self, method, path, token, body=None, content_encoding=None):
        headers = {"X-Telemetry-Token": token, "Accept": "application/json"}
        if body is not None:
            headers["Content-Type"] = "application/json"
            if content_encoding:
                headers["Content-Encoding"] = content_encoding
        target = self._base_path + path
        for attempt in (0, 1):
            # Rotate well before Tomcat's keep-alive request cap. This also avoids
            # reusing a socket the server may have half-closed for idle cleanup.
            used = getattr(self._local, "requests_on_connection", 0)
            connection = self._connection(fresh=attempt > 0 or used >= 50)
            if attempt > 0 or used >= 50:
                self._local.requests_on_connection = 0
            try:
                connection.request(method, target, body=body, headers=headers)
                response = connection.getresponse()
                raw = response.read()
                status = response.status
                self._local.requests_on_connection = (
                    0 if used >= 50 else used + 1
                )
                if response.will_close:
                    try:
                        connection.close()
                    except OSError:
                        pass
                    self._local.connection = None
                    self._local.requests_on_connection = 0
                break
            except (http.client.HTTPException, OSError, TimeoutError) as exc:
                try:
                    connection.close()
                except OSError:
                    pass
                self._local.connection = None
                if attempt == 0:
                    continue
                return 0, {}, "%s: %s" % (type(exc).__name__, exc)
        try:
            parsed = json.loads(raw.decode("utf-8")) if raw else {}
        except (ValueError, UnicodeError):
            parsed = {}
        return status, parsed, raw[:300].decode("utf-8", "replace")

    def ingest(self, envelope, token):
        data = json.dumps(envelope, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
        gz = gzip.compress(data)
        return self.raw_request("POST", "/api/v2/telemetry/ingest", token, gz, "gzip")

    def get(self, path, token):
        return self.raw_request("GET", path, token)


def _record_error(errors, endpoint, status, body):
    busy = status == 503 or "SQLITE_BUSY" in (body or "")
    errors.append({"endpoint": endpoint, "status": status, "busyOr503": busy,
                   "detail": (body or "")[:200]})
    return busy


def _slo_entry(name, actual, limit):
    passed = actual is not None and actual <= limit
    return {"metric": name, "limitMs": limit, "actualMs": actual, "pass": bool(passed)}


def evaluate_slo(summary):
    """Attach ``slo`` rows + ``failures`` and return overall pass boolean."""
    latency = summary["latency"]
    rows = [
        _slo_entry("ingestP95Ms", latency["ingest"]["p95Ms"], SLO_LIMITS_MS["ingest"]),
        _slo_entry("visibilityP95Ms", latency["visibility"]["p95Ms"], SLO_LIMITS_MS["visibility"]),
        _slo_entry("overviewP95Ms", latency["overview"]["p95Ms"], SLO_LIMITS_MS["overview"]),
        _slo_entry("trendsP95Ms", latency["trends"]["p95Ms"], SLO_LIMITS_MS["trends"]),
        _slo_entry("turnsP95Ms", latency["turns"]["p95Ms"], SLO_LIMITS_MS["turns"]),
        _slo_entry("detailP95Ms", latency["detail"]["p95Ms"], SLO_LIMITS_MS["detail"]),
    ]
    counts = summary["counts"]
    rows.append({"metric": "busyOr503Count", "limit": 0, "actual": counts["busyOr503Count"],
                 "pass": counts["busyOr503Count"] == 0})
    rows.append({"metric": "errorCount", "limit": 0, "actual": counts["errorCount"],
                 "pass": counts["errorCount"] == 0})
    rows.append({"metric": "lostTurns", "limit": 0, "actual": counts["lostTurns"],
                 "pass": counts["lostTurns"] == 0})
    if counts.get("bulkTurnsRequested", 0) > 0:
        ok = (counts.get("bulkTurnsAccepted") == counts["bulkTurnsRequested"]
              and counts.get("bulkOverviewTurns") == counts["bulkTurnsRequested"])
        rows.append({"metric": "bulkAcceptedAndVisible", "limit": counts["bulkTurnsRequested"],
                     "actual": counts.get("bulkOverviewTurns"), "pass": bool(ok)})
    failures = []
    for row in rows:
        if not row["pass"]:
            if "actualMs" in row:
                failures.append("%s p95=%s > limit %s ms or no samples" % (row["metric"], row["actualMs"], row["limitMs"]))
            else:
                failures.append("%s actual=%s (required %s)" % (row["metric"], row["actual"], row["limit"]))
    summary["slo"] = rows
    summary["failures"] = failures
    summary["ok"] = not failures
    return summary["ok"]


def _validate_query(kind, status, parsed):
    if status != 200:
        return False
    if kind == "overview":
        return isinstance(parsed, dict) and "totalTurns" in parsed
    if kind == "trends":
        return isinstance(parsed, dict) and isinstance(parsed.get("buckets"), list)
    if kind == "turns":
        return isinstance(parsed, dict) and isinstance(parsed.get("items"), list)
    if kind == "detail":
        return isinstance(parsed, dict) and isinstance(parsed.get("fact"), dict)
    return False


def _seed_bulk(client, args, started_ms):
    """POST all bulk batches concurrently; return aggregate seed statistics."""
    anchor_ms = started_ms - 60000
    span_ms = int(args.bulk_span_hours * 3600000)
    per_batch = bulk_turns_per_batch(args.bulk_batch_events)
    batch_count = math.ceil(args.bulk_turns / per_batch)
    stats = {"batches": batch_count, "acceptedTurns": 0, "acceptedEvents": 0,
             "errors": 0, "errorSamples": [], "latencyMs": []}
    lock = threading.Lock()

    def one(index):
        meta = make_bulk_batch(index, seed=args.seed, bulk_turns=args.bulk_turns,
                               anchor_ms=anchor_ms, span_ms=span_ms, batch_events=args.bulk_batch_events)
        envelope = meta["envelope"]
        last = (0, {}, "", 0.0)
        deadline = time.monotonic() + max(180.0, float(args.visibility_timeout))
        attempt = 0
        while True:
            t0 = time.perf_counter()
            status, body, raw = client.ingest(envelope, args.access_token)
            elapsed = (time.perf_counter() - t0) * 1000
            last = (status, body, raw, elapsed)
            if status == 202 and isinstance(body, dict) and body.get("accepted") is True:
                break
            if status in (400, 401, 403, 413, 415):
                break
            if time.monotonic() >= deadline:
                break
            # Ingest is deliberately bounded by queued-event count; 503 is the expected
            # backpressure signal while a large corpus is seeded. Back off and retry.
            time.sleep(min(0.1 * (2 ** min(attempt, 5)), 2.0))
            attempt += 1
        status, body, raw, elapsed = last
        ok = status == 202 and isinstance(body, dict) and body.get("accepted") is True
        count_ok = ok and body.get("count", meta["eventCount"]) == meta["eventCount"]
        if ok and not count_ok:
            ok = False
        if ok:
            return {"ok": True, "turns": meta["turnCount"], "events": meta["eventCount"], "ms": elapsed}
        return {"ok": False, "status": status, "detail": raw, "ms": elapsed, "index": index}

    done = 0
    with concurrent.futures.ThreadPoolExecutor(max_workers=args.seed_workers) as pool:
        for result in pool.map(one, range(batch_count)):
            done += 1
            if result["ok"]:
                stats["acceptedTurns"] += result["turns"]
                stats["acceptedEvents"] += result["events"]
                stats["latencyMs"].append(result["ms"])
            else:
                stats["errors"] += 1
                if len(stats["errorSamples"]) < 8:
                    stats["errorSamples"].append({"batch": result.get("index"), "status": result.get("status"),
                                                  "detail": result.get("detail")})
            if done % 200 == 0 or done == batch_count:
                print("seed %d/%d batches, %d/%d turns accepted, errors=%d" % (
                    done, batch_count, stats["acceptedTurns"], args.bulk_turns, stats["errors"]), flush=True)
    stats["anchorMs"] = anchor_ms
    stats["spanMs"] = span_ms
    stats["lastStartMs"] = anchor_ms
    # oldest synthetic start, including the deterministic jitter
    stats["firstStartMs"] = anchor_ms - span_ms
    stats["latency"] = latency_stats(stats.pop("latencyMs"))
    return stats


def run(args):
    """Execute seed + load, print a SLO table, optionally write manifest/summary."""
    if args.seed_bulk and args.bulk_turns is None:
        args.bulk_turns = 100000
    if not args.seed_bulk:
        args.bulk_turns = 0
    if args.duration < 0 or args.rate <= 0 or args.readers < 1:
        raise ValueError("duration must be >=0, rate >0, readers >=1")
    if args.seed_workers < 1:
        raise ValueError("--seed-workers must be >= 1")
    if args.bulk_turns < 0 or args.bulk_turns > 10000000:
        raise ValueError("bulk-turns out of range")
    if args.bulk_turns and not args.seed_bulk:
        raise ValueError("--bulk-turns needs --seed-bulk")
    if args.seed_bulk and not (EVENTS_PER_TURN <= args.bulk_batch_events <= 512):
        raise ValueError("--bulk-batch-events must be between 15 and 512")
    if not (0 <= args.late_rate <= 0.5):
        raise ValueError("--late-rate must be between 0 and 0.5")

    client = Client(args.url, timeout=args.timeout)
    started_ms = _now_ms()
    seed_stats = None
    if args.seed_bulk and args.bulk_turns:
        print("seeding %d synthetic turns (~%d events) ..." % (
            args.bulk_turns, args.bulk_turns * EVENTS_PER_TURN), flush=True)
        seed_stats = _seed_bulk(client, args, started_ms)
        seed_stats["overviewTurns"] = None
        if seed_stats["acceptedTurns"] > 0:
            # Verify the bulk corpus with one broad overview query.  The seed
            # anchor is start-of-seeding-60s and the default span is 6 days,
            # leaving a day of headroom inside the 7-day API window.
            bulk_from = seed_stats["anchorMs"] - seed_stats["spanMs"] - 60000
            bulk_to = seed_stats["anchorMs"] + 86400000
            if bulk_to - bulk_from > 7 * DAY_MS:
                bulk_to = bulk_from + 7 * DAY_MS
            # Ingest is asynchronous (bounded queue + micro-batches), so a 202 for
            # every seed batch does not mean the last transaction has committed yet.
            # Poll until the whole corpus is visible (or the visibility budget
            # expires) before starting the timed load/read phase.
            bulk_deadline = time.monotonic() + max(float(args.visibility_timeout), 180.0)
            status, body, raw = 0, None, ""
            while True:
                status, body, raw = client.get(
                    "/api/v2/telemetry/overview?" + urlencode({"from": bulk_from, "to": bulk_to}),
                    args.admin_token)
                if status == 200 and isinstance(body, dict):
                    seed_stats["overviewTurns"] = body.get("totalTurns")
                    if seed_stats["overviewTurns"] == args.bulk_turns:
                        break
                else:
                    seed_stats["overviewError"] = {"status": status, "detail": raw[:200]}
                if time.monotonic() >= bulk_deadline:
                    break
                time.sleep(0.25)
            print("bulk overview totalTurns=%s (requested %d)" % (
                seed_stats["overviewTurns"], args.bulk_turns), flush=True)

    load_start_ms = _now_ms()
    duration = float(args.duration)
    # Use a UTC 7-day window that covers the seeded corpus and this run's live
    # writes.  With defaults the corpus spans 6 days and leaves 1 day headroom.
    if seed_stats and args.bulk_turns:
        window_from = seed_stats["firstStartMs"] - 60000
        window_to = window_from + 7 * DAY_MS
        if window_to < load_start_ms + (duration + 30) * 1000:
            print("WARNING: seeded corpus is too old for the 7-day window; some seeds will be outside overview queries",
                  flush=True)
        bulk_ids = ["bulk-%s-%06d" % (args.seed, i) for i in range(min(args.bulk_turns, 200))]
    else:
        window_from = load_start_ms - 60000
        window_to = window_from + 7 * DAY_MS
        bulk_ids = []
    common = urlencode({"from": window_from, "to": window_to})
    print("load window [%d, %d) duration=%ss rate=%s/s readers=%d lateRate=%s" % (
        window_from, window_to, duration, args.rate, args.readers, args.late_rate), flush=True)

    shared_lock = threading.Lock()
    shared_ids = list(bulk_ids)
    reader_stop = threading.Event()
    vis_queue = queue.Queue()
    vis_state = {"pending": 0, "observedBaseline": 0, "observedLate": 0, "lost": 0}
    vis_lock = threading.Lock()

    writer_result = {}

    def writer():
        rng = random.Random((args.seed * 1000003) ^ 0x5EED)
        next_tick = time.perf_counter()
        deadline = next_tick + duration
        pending_late = []
        sent_ids = []
        stats = {"latencies": [], "errors": [], "accepted": 0, "acceptedEvents": 0,
                 "lateScheduled": 0, "lateAccepted": 0, "lateLatencies": [], "turnsAttempted": 0}
        i = 0

        def send_late(item):
            due, late_event, profile = item
            wait = due - time.perf_counter()
            if wait > 0:
                time.sleep(wait)
            turn_id = late_event["turnId"]
            envelope = make_envelope(profile, [late_event], None)
            t0 = time.perf_counter()
            status, body, raw = client.ingest(envelope, args.access_token)
            stats["lateLatencies"].append((time.perf_counter() - t0) * 1000)
            if status == 202 and isinstance(body, dict) and body.get("accepted") is True:
                stats["lateAccepted"] += 1
                vis_queue.put({"turnId": turn_id, "kind": "late", "sentPerf": time.perf_counter()})
            else:
                _record_error(stats["errors"], "ingestLate", status, raw)

        while True:
            now = time.perf_counter()
            while pending_late and pending_late[0][0] <= now:
                send_late(pending_late.pop(0))
                now = time.perf_counter()
            if now >= deadline:
                break
            if now < next_tick:
                time.sleep(min(next_tick - now, 0.01))
                continue
            turn_id = "live-%s-%06d" % (args.seed, i)
            late = rng.random() < args.late_rate
            variant = rng.randrange(0, 3) if late else rng.randrange(0, 5)
            r = rng.random()
            entry = "wake" if r < 0.7 else ("button" if r < 0.9 else "followup")
            domain = _DOMAINS[rng.randrange(len(_DOMAINS))]
            profile = PROFILES[(i + args.seed) % len(PROFILES)]
            turn_start = _now_ms()
            events, late_event = make_turn_events(
                turn_id, turn_start, variant=variant, entry=entry, drop_end=late,
                domain=domain, operation_id=_DOMAIN_OPS[domain],
            )
            envelope = make_envelope(profile, events, None)
            t0 = time.perf_counter()
            status, body, raw = client.ingest(envelope, args.access_token)
            stats["latencies"].append((time.perf_counter() - t0) * 1000)
            stats["turnsAttempted"] += 1
            if status == 202 and isinstance(body, dict) and body.get("accepted") is True:
                accepted_at = time.perf_counter()
                stats["accepted"] += 1
                stats["acceptedEvents"] += len(events)
                sent_ids.append(turn_id)
                vis_queue.put({"turnId": turn_id, "kind": "exists", "sentPerf": accepted_at})
                with shared_lock:
                    shared_ids.append(turn_id)
                    if len(shared_ids) > 500:
                        del shared_ids[:len(shared_ids) - 500]
                if late_event is not None:
                    stats["lateScheduled"] += 1
                    pending_late.append((accepted_at + args.late_delay_ms / 1000.0, late_event, profile))
                    pending_late.sort(key=lambda item: item[0])
            else:
                _record_error(stats["errors"], "ingest", status, raw)
            i += 1
            next_tick += 1.0 / args.rate
        for item in pending_late:
            send_late(item)
        stats["sentIds"] = sent_ids
        writer_result.update(stats)

    def reader(kind):
        stats = {"latencies": [], "errors": [], "requests": 0}
        local_rng = random.Random((args.seed * 7919) + sum(ord(char) for char in kind))
        while not reader_stop.is_set():
            stats["requests"] += 1
            if kind == "overview":
                path = "/api/v2/telemetry/overview?" + common
            elif kind == "trends":
                path = "/api/v2/telemetry/trends?" + common + "&granularity=5m"
            elif kind == "turns":
                path = "/api/v2/telemetry/turns?" + common + "&limit=50&flavor=open&entry=wake"
            else:
                with shared_lock:
                    turn_id = shared_ids[local_rng.randrange(len(shared_ids))] if shared_ids else None
                if turn_id is None:
                    time.sleep(0.02)
                    stats["requests"] -= 1
                    continue
                path = "/api/v2/telemetry/turns/" + quote(turn_id, safe="") + "?includeRaw=true"
            t0 = time.perf_counter()
            status, body, raw = client.get(path, args.admin_token)
            if kind == "detail" and status == 404:
                # The async micro-batch may not have materialized a just-accepted turn yet;
                # visibility latency is measured separately by visibility_worker.
                time.sleep(0.01)
                stats["requests"] -= 1
                continue
            stats["latencies"].append((time.perf_counter() - t0) * 1000)
            if not _validate_query(kind, status, body):
                _record_error(stats["errors"], kind, status, raw)
        return stats

    def visibility_worker():
        pending = {}
        rr = 0
        lat_baseline = []
        lat_late = []
        errors = []
        extra_polls = 0
        while True:
            while True:
                try:
                    item = vis_queue.get_nowait()
                except queue.Empty:
                    break
                pending.setdefault(item["turnId"], []).append(item)
                with vis_lock:
                    vis_state["pending"] += 1
            if reader_stop.is_set() and not pending:
                break
            if not pending:
                try:
                    item = vis_queue.get(timeout=0.05)
                    pending.setdefault(item["turnId"], []).append(item)
                    with vis_lock:
                        vis_state["pending"] += 1
                except queue.Empty:
                    if reader_stop.is_set():
                        break
                continue
            keys = list(pending.keys())
            turn_id = keys[rr % len(keys)]
            rr += 1
            items = pending[turn_id]
            item = items[0]
            status, body, raw = client.get(
                "/api/v2/telemetry/turns/" + quote(turn_id, safe="") + "?includeRaw=false",
                args.admin_token)
            extra_polls += 1
            now = time.perf_counter()
            fact = body.get("fact") if isinstance(body, dict) else None
            if status == 200 and isinstance(fact, dict):
                if item["kind"] == "exists":
                    satisfied = fact.get("turnId") == turn_id
                else:
                    satisfied = fact.get("playbackState") == "failed"
                if satisfied:
                    elapsed = (now - item["sentPerf"]) * 1000
                    if item["kind"] == "exists":
                        lat_baseline.append(elapsed)
                    else:
                        lat_late.append(elapsed)
                    items.pop(0)
                    with vis_lock:
                        vis_state["pending"] -= 1
                        if item["kind"] == "exists":
                            vis_state["observedBaseline"] += 1
                        else:
                            vis_state["observedLate"] += 1
                    if not items:
                        pending.pop(turn_id, None)
                    continue
            elif status != 200:
                # Detail may briefly 404 while the async ingest queue commits.
                pass
            if now - item["sentPerf"] > args.visibility_timeout:
                # Timed out: mark all entries for this turn as lost.
                for lost_item in items:
                    with vis_lock:
                        vis_state["pending"] -= 1
                        vis_state["lost"] += 1
                pending.pop(turn_id, None)
                continue
            # Round-robin: rotate this turn to the tail of the key order.
            pending[turn_id] = items
            if len(keys) > 1:
                # keys list order is insertion order; moving the turn id makes
                # the next dict iteration poll a different pending turn.
                moved = pending.pop(turn_id)
                pending[turn_id] = moved
            time.sleep(0.01)
        for items in pending.values():
            with vis_lock:
                vis_state["lost"] += len(items)
                vis_state["pending"] -= len(items)
        return lat_baseline, lat_late, errors, extra_polls

    writer_thread = threading.Thread(target=writer, name="load-writer")
    visibility_result = {}

    def vis_thread():
        visibility_result["data"] = visibility_worker()

    vis_thread_obj = threading.Thread(target=vis_thread, name="visibility")
    reader_threads = [threading.Thread(target=lambda k=kind: reader_results.__setitem__(k, reader(k)),
                                       name="reader-" + kind)
                      for kind in ("overview", "trends", "turns", "detail")]
    reader_results = {}
    for thread in reader_threads:
        thread.start()
    vis_thread_obj.start()
    writer_thread.start()

    # Let the writer finish its own deadline + late-event drain.  Readers stay
    # active while late batches and visibility polling drain.
    writer_thread.join(timeout=duration + args.late_delay_ms / 1000.0 + args.visibility_timeout + 30)
    if writer_thread.is_alive():
        _record_error(writer_result.setdefault("errors", []), "writer", 0, "writer thread did not finish")
    vis_deadline = time.perf_counter() + args.visibility_timeout + 2
    while time.perf_counter() < vis_deadline:
        with vis_lock:
            pending = vis_state["pending"]
        if pending == 0:
            break
        time.sleep(0.05)
    reader_stop.set()
    for thread in reader_threads:
        thread.join(timeout=30)
    vis_thread_obj.join(timeout=args.visibility_timeout + 10)

    lat_baseline, lat_late, vis_errors, extra_polls = visibility_result.get("data", ([], [], [], 0))
    errors = []
    for _kind, stats in reader_results.items():
        errors.extend(stats["errors"])
    errors.extend(writer_result.get("errors", []))
    errors.extend(vis_errors)
    if seed_stats:
        errors.extend({"endpoint": "bulkSeed", "status": 0, "busyOr503": False,
                       "detail": str(sample)} for sample in seed_stats.get("errorSamples", []))
    busy_count = sum(1 for error in errors if error.get("busyOr503"))
    requests = {"ingest": len(writer_result.get("latencies", [])) + len(writer_result.get("lateLatencies", [])),
                "visibilityPolls": extra_polls}
    for kind, stats in reader_results.items():
        requests[kind] = stats["requests"]
    ingest_latencies = writer_result.get("latencies", []) + writer_result.get("lateLatencies", [])
    latencies = {name: latency_stats(values) for name, values in {
        "ingest": ingest_latencies, "overview": reader_results.get("overview", {}).get("latencies", []),
        "trends": reader_results.get("trends", {}).get("latencies", []),
        "turns": reader_results.get("turns", {}).get("latencies", []),
        "detail": reader_results.get("detail", {}).get("latencies", []),
        "visibility": lat_baseline + lat_late,
        "visibilityBaseline": lat_baseline, "visibilityLate": lat_late,
        "ingestLate": writer_result.get("lateLatencies", []),
    }.items()}
    accepted = writer_result.get("accepted", 0)
    observed_baseline = len(lat_baseline)
    lost = max(0, accepted - observed_baseline) + max(0, writer_result.get("lateAccepted", 0) - len(lat_late))
    counts = {
        "bulkTurnsRequested": args.bulk_turns if args.seed_bulk else 0,
        "bulkTurnsAccepted": (seed_stats or {}).get("acceptedTurns", 0),
        "bulkEventsAccepted": (seed_stats or {}).get("acceptedEvents", 0),
        "bulkOverviewTurns": (seed_stats or {}).get("overviewTurns"),
        "bulkSeedErrors": (seed_stats or {}).get("errors", 0),
        "turnsAttempted": writer_result.get("turnsAttempted", 0),
        "turnBatchesAccepted": accepted,
        "turnEventsAccepted": writer_result.get("acceptedEvents", 0),
        "lateBatchesScheduled": writer_result.get("lateScheduled", 0),
        "lateBatchesAccepted": writer_result.get("lateAccepted", 0),
        "visibilityObservedBaseline": len(lat_baseline),
        "visibilityObservedLate": len(lat_late),
        "visibilityPending": vis_state["pending"], "visibilityLost": vis_state["lost"],
        "lostTurns": lost, "errorCount": len(errors), "busyOr503Count": busy_count,
        "requests": requests,
    }
    if seed_stats:
        seed_overview_ok = seed_stats.get("overviewTurns") == args.bulk_turns if args.bulk_turns else True
        if not seed_overview_ok and not any("bulk" in str(f).lower() for f in []):
            errors.append({"endpoint": "bulkVerify", "status": 0, "busyOr503": False,
                           "detail": "overview totalTurns=%s != seeded %s" % (
                               seed_stats.get("overviewTurns"), args.bulk_turns)})
            counts["errorCount"] = len(errors)
    summary = {
        "startedAtMs": load_start_ms, "finishedAtMs": _now_ms(),
        "params": {"url": args.url, "durationSeconds": duration, "rate": args.rate,
                   "seed": args.seed, "readers": args.readers, "lateRate": args.late_rate,
                   "lateDelayMs": args.late_delay_ms, "seedBulk": args.seed_bulk,
                   "bulkTurns": args.bulk_turns, "bulkSpanHours": args.bulk_span_hours},
        "window": {"from": window_from, "to": window_to},
        "counts": counts,
        "latency": latencies,
        "seed": ({k: v for k, v in seed_stats.items() if k not in ("errorSamples",)} if seed_stats else None),
        "errorsSample": errors[:30],
    }
    evaluate_slo(summary)
    print(json.dumps({"latency": latencies, "counts": counts}, ensure_ascii=True), flush=True)
    for row in summary["slo"]:
        if "actualMs" in row:
            print("%s %-22s actual=%s limit=%s ms" % ("PASS" if row["pass"] else "FAIL", row["metric"],
                                                       row["actualMs"], row["limitMs"]), flush=True)
        else:
            print("%s %-22s actual=%s limit=%s" % ("PASS" if row["pass"] else "FAIL", row["metric"],
                                                   row["actual"], row["limit"]), flush=True)
    print("RESULT: %s" % ("PASS" if summary["ok"] else "FAIL"), flush=True)
    if args.output:
        out = Path(args.output)
        out.mkdir(parents=True, exist_ok=True)
        manifest = {
            "generator": "tools/voice_quality/load_v2.py", "generatedAtMs": _now_ms(),
            "params": summary["params"], "window": summary["window"],
            "sloLimitsMs": SLO_LIMITS_MS, "windowDays": 7.0,
            "bulk": ({"turns": args.bulk_turns, "events": args.bulk_turns * EVENTS_PER_TURN,
                      "spanHours": args.bulk_span_hours, "turnIdPrefix": "bulk-%s-" % args.seed}
                     if args.seed_bulk else None),
            "liveTurnIdPrefix": "live-%s-" % args.seed,
            "python": sys.version.split()[0],
        }
        (out / "manifest.json").write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        (out / "summary.json").write_text(json.dumps(summary, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    return 0 if summary["ok"] else 1


def build_parser():
    parser = argparse.ArgumentParser(description="Telemetry 2.0 concurrent load and SLO gate")
    parser.add_argument("--url", required=True, help="server base URL, e.g. http://127.0.0.1:8090")
    parser.add_argument("--access-token", default=os.environ.get("VOICE_QUALITY_ACCESS_TOKEN"),
                        help="ingest bearer token (or VOICE_QUALITY_ACCESS_TOKEN)")
    parser.add_argument("--admin-token", default=os.environ.get("VOICE_QUALITY_ADMIN_TOKEN"),
                        help="admin/viewer token for queries (or VOICE_QUALITY_ADMIN_TOKEN)")
    parser.add_argument("--duration", type=float, default=180.0, help="load seconds (default 180)")
    parser.add_argument("--rate", type=float, default=10.0, help="turns/s (default 10)")
    parser.add_argument("--seed", type=int, default=42, help="deterministic synthetic data seed")
    parser.add_argument("--readers", type=int, default=4, help="concurrent reader loops (default 4)")
    parser.add_argument("--late-rate", type=float, default=0.05, help="fraction of turns with a late event (default 0.05)")
    parser.add_argument("--late-delay-ms", type=float, default=1200.0, help="late batch delay (default 1200)")
    parser.add_argument("--timeout", type=float, default=10.0, help="HTTP timeout seconds")
    parser.add_argument("--visibility-timeout", type=float, default=30.0,
                        help="seconds to wait for a written turn to become visible")
    parser.add_argument("--seed-bulk", action="store_true", help="preload synthetic 7-day corpus before loading")
    parser.add_argument("--bulk-turns", type=int, default=None,
                        help="bulk corpus turns with --seed-bulk (default 100000)")
    parser.add_argument("--bulk-span-hours", type=float, default=144.0,
                        help="spread of bulk turns inside the 7-day window (default 144h = 6 days)")
    parser.add_argument("--bulk-batch-events", type=int, default=500,
                        help="events per bulk ingest POST (15..512; default 500 = 33 turns)")
    parser.add_argument("--seed-workers", type=int, default=2, help="parallel bulk seed POSTs (default 2)")
    parser.add_argument("--output", type=Path, default=None, help="directory for manifest.json and summary.json")
    return parser


def main(argv=None):
    parser = build_parser()
    args = parser.parse_args(argv)
    if not args.access_token or not args.admin_token:
        parser.error("--access-token and --admin-token are required (or set VOICE_QUALITY_ACCESS_TOKEN / VOICE_QUALITY_ADMIN_TOKEN)")
    try:
        return run(args)
    except (ValueError, OSError) as exc:
        print("load_v2.py: %s: %s" % (type(exc).__name__, exc), file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())
