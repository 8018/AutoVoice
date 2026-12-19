import base64
import contextlib
import copy
import hashlib
import io
import json
import os
import sqlite3
import subprocess
import sys
import tempfile
import unittest
from collections import Counter
from pathlib import Path

import audit_v2
import load_v2


ROOT = Path(__file__).resolve().parent
AUDIT = ROOT / "audit_v2.py"
G2 = ROOT / "g2.json"

SCHEMA = """
CREATE TABLE v2_raw_events (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    event_uid TEXT NOT NULL UNIQUE,
    turn_id TEXT,
    session_id TEXT NOT NULL DEFAULT '',
    device_id TEXT NOT NULL DEFAULT '',
    span_id TEXT,
    parent_span_id TEXT,
    emitter TEXT NOT NULL,
    stage TEXT NOT NULL,
    phase TEXT NOT NULL DEFAULT 'point',
    event_epoch_ms INTEGER NOT NULL,
    device_mono_ms INTEGER,
    duration_ms INTEGER,
    level TEXT NOT NULL DEFAULT 'info',
    result TEXT,
    reason TEXT,
    domain TEXT,
    operation_id TEXT,
    payload_json TEXT,
    received_ms INTEGER NOT NULL,
    device_model TEXT NOT NULL DEFAULT '',
    app_flavor TEXT NOT NULL DEFAULT 'unknown',
    app_version TEXT NOT NULL DEFAULT '',
    config_version TEXT NOT NULL DEFAULT ''
);
CREATE TABLE v2_turn_facts (
    turn_id TEXT PRIMARY KEY,
    session_id TEXT NOT NULL DEFAULT '',
    device_id TEXT NOT NULL DEFAULT '',
    device_model TEXT NOT NULL DEFAULT '',
    app_flavor TEXT NOT NULL DEFAULT 'unknown',
    app_version TEXT NOT NULL DEFAULT '',
    config_version TEXT NOT NULL DEFAULT '',
    entry_type TEXT NOT NULL DEFAULT 'unknown',
    domain TEXT NOT NULL DEFAULT 'unknown',
    operation_id TEXT NOT NULL DEFAULT '',
    start_epoch_ms INTEGER NOT NULL,
    end_epoch_ms INTEGER,
    bucket_5m INTEGER NOT NULL,
    arbiter_state TEXT NOT NULL DEFAULT 'absent',
    execution_state TEXT NOT NULL DEFAULT 'absent',
    playback_state TEXT NOT NULL DEFAULT 'absent',
    primary_failure TEXT NOT NULL DEFAULT 'none',
    final_route TEXT NOT NULL DEFAULT 'absent',
    cloud_route TEXT NOT NULL DEFAULT 'absent',
    tts_cache_state TEXT NOT NULL DEFAULT 'absent',
    barge_in_type TEXT NOT NULL DEFAULT 'none',
    ttfr_ms INTEGER, ttfa_ms INTEGER, local_nlu_ms INTEGER, cloud_asr_ms INTEGER,
    llm_total_ms INTEGER, llm_ttft_ms INTEGER, arbiter_wait_ms INTEGER,
    tts_synth_ms INTEGER, tts_startup_ms INTEGER,
    latency_state TEXT NOT NULL DEFAULT 'missing',
    has_late_event INTEGER NOT NULL DEFAULT 0,
    has_bad_payload INTEGER NOT NULL DEFAULT 0,
    has_conflict INTEGER NOT NULL DEFAULT 0,
    clock_skew_ms INTEGER,
    asr_cloud TEXT, asr_local TEXT, audio_path TEXT,
    revision INTEGER NOT NULL DEFAULT 1,
    created_ms INTEGER NOT NULL,
    updated_ms INTEGER NOT NULL
);
CREATE TABLE v2_metric_rollups_5m (
    bucket_5m INTEGER NOT NULL,
    device_id TEXT NOT NULL,
    app_flavor TEXT NOT NULL,
    app_version TEXT NOT NULL,
    entry_type TEXT NOT NULL,
    domain TEXT NOT NULL,
    total_turns INTEGER NOT NULL DEFAULT 0,
    abnormal_turns INTEGER NOT NULL DEFAULT 0,
    fail_arbiter INTEGER NOT NULL DEFAULT 0,
    fail_execution INTEGER NOT NULL DEFAULT 0,
    fail_playback INTEGER NOT NULL DEFAULT 0,
    fail_timeout INTEGER NOT NULL DEFAULT 0,
    route_cloud_won INTEGER NOT NULL DEFAULT 0,
    route_local_prio INTEGER NOT NULL DEFAULT 0,
    route_fallback INTEGER NOT NULL DEFAULT 0,
    tts_cache_hit INTEGER NOT NULL DEFAULT 0,
    tts_cache_miss INTEGER NOT NULL DEFAULT 0,
    missing_end INTEGER NOT NULL DEFAULT 0,
    late_event_turns INTEGER NOT NULL DEFAULT 0,
    bad_payload_turns INTEGER NOT NULL DEFAULT 0,
    ttfr_sum_ms INTEGER NOT NULL DEFAULT 0,
    ttfr_valid_count INTEGER NOT NULL DEFAULT 0,
    ttfa_sum_ms INTEGER NOT NULL DEFAULT 0,
    ttfa_valid_count INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (bucket_5m, device_id, app_flavor, app_version, entry_type, domain)
);
CREATE TABLE v2_device_ingest_health (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    device_id TEXT NOT NULL,
    app_flavor TEXT NOT NULL,
    bucket_5m INTEGER NOT NULL,
    seq_delta INTEGER NOT NULL DEFAULT 0,
    dropped_json INTEGER NOT NULL DEFAULT 0,
    dropped_audio INTEGER NOT NULL DEFAULT 0,
    received_ms INTEGER NOT NULL
);
CREATE TABLE v2_domain_operations (
    operation_uid TEXT PRIMARY KEY,
    turn_id TEXT,
    device_id TEXT NOT NULL DEFAULT '',
    app_flavor TEXT NOT NULL DEFAULT 'unknown',
    app_version TEXT NOT NULL DEFAULT '',
    domain TEXT NOT NULL,
    operation_name TEXT NOT NULL,
    outcome TEXT NOT NULL,
    duration_ms INTEGER,
    finished_epoch_ms INTEGER NOT NULL,
    created_ms INTEGER NOT NULL
);
CREATE TABLE v2_sessions (
    session_id TEXT PRIMARY KEY,
    device_id TEXT NOT NULL DEFAULT '',
    device_model TEXT NOT NULL DEFAULT '',
    app_flavor TEXT NOT NULL DEFAULT 'unknown',
    app_version TEXT NOT NULL DEFAULT '',
    config_version TEXT NOT NULL DEFAULT '',
    network_type TEXT NOT NULL DEFAULT 'unknown',
    connected_ms INTEGER,
    last_active_ms INTEGER NOT NULL,
    reconnect_count INTEGER NOT NULL DEFAULT 0,
    clock_offset_ms INTEGER,
    rtt_ms INTEGER
);
CREATE TABLE v2_audio_audit_log (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    action TEXT NOT NULL,
    target_device_id TEXT,
    target_turn_id TEXT,
    actor_role TEXT NOT NULL,
    remote_addr TEXT,
    ts_ms INTEGER NOT NULL
);
"""

RAW_COLUMNS = (
    "id", "event_uid", "turn_id", "session_id", "device_id", "device_model",
    "span_id", "parent_span_id", "emitter", "stage", "phase", "event_epoch_ms",
    "device_mono_ms", "duration_ms", "level", "result", "reason", "domain",
    "operation_id", "payload_json", "received_ms", "app_flavor", "app_version", "config_version",
)


def load_g2():
    return json.loads(G2.read_text(encoding="utf-8"))


def raw_row(uid, turn, stage, epoch, mono=None, payload=None, result=None,
            received=10000, **extra):
    row = {
        "id": None, "event_uid": uid, "turn_id": turn, "session_id": "sess-" + (turn or "system"),
        "device_id": "dev-a", "device_model": "Model A", "span_id": None,
        "parent_span_id": None, "emitter": "client", "stage": stage, "phase": "point",
        "event_epoch_ms": epoch, "device_mono_ms": mono, "duration_ms": None,
        "level": "info", "result": result, "reason": None, "domain": "vehicle",
        "operation_id": "op", "payload_json": json.dumps(payload or {}),
        "received_ms": received, "app_flavor": "open", "app_version": "1.0",
        "config_version": "cfg",
    }
    row.update(extra)
    return row


def event_to_row(event, batch, row_id):
    env = batch["envelope"]
    payload_json = event.get("payloadJson")
    if payload_json is None:
        payload_json = json.dumps(event["payload"], ensure_ascii=False, separators=(",", ":"))
    return {
        "id": row_id, "event_uid": event["eventUid"], "turn_id": event["turnId"],
        "session_id": event["sessionId"], "device_id": env["deviceId"],
        "device_model": env["deviceModel"], "span_id": event["spanId"],
        "parent_span_id": event["parentSpanId"], "emitter": event["emitter"],
        "stage": event["stage"], "phase": event["phase"], "event_epoch_ms": event["eventEpochMs"],
        "device_mono_ms": event["deviceMonoMs"], "duration_ms": event["durationMs"],
        "level": event["level"], "result": event["result"], "reason": event["reason"],
        "domain": event["domain"], "operation_id": event["operationId"],
        "payload_json": payload_json, "received_ms": batch["deliveryAtMs"],
        "app_flavor": env["appFlavor"], "app_version": env["appVersion"],
        "config_version": env["configVersion"],
    }


def simulate_g2_delivery(g2=None):
    """Replay every phase in order with deterministic received_ms and row ids.

    Duplicate eventUids are inserted once (INSERT OR IGNORE / UNIQUE(event_uid))."""
    g2 = g2 or load_g2()
    by_id = {batch["id"]: batch for batch in g2["batches"]}
    rows = {}
    for phase in g2["delivery"]:
        for batch_id in phase["batchIds"]:
            batch = by_id[batch_id]
            for event in batch["envelope"]["events"]:
                if event["eventUid"] in rows:
                    continue
                row = event_to_row(event, batch, len(rows) + 1)
                rows[event["eventUid"]] = row
    return list(rows.values())


def insert_raw(conn, rows):
    sql = "INSERT INTO v2_raw_events (%s) VALUES (%s)" % (
        ",".join(RAW_COLUMNS), ",".join("?" for _ in RAW_COLUMNS))
    conn.executemany(sql, [tuple(row.get(column) for column in RAW_COLUMNS) for row in rows])


def insert_facts(conn, facts):
    columns = [column for _camel, column in audit_v2.FACT_COLUMNS]
    columns += ["asr_cloud", "asr_local", "audio_path", "revision", "created_ms", "updated_ms"]
    sql = "INSERT INTO v2_turn_facts (%s) VALUES (%s)" % (
        ",".join(columns), ",".join("?" for _ in columns))
    for fact in facts:
        values = []
        for camel, _column in audit_v2.FACT_COLUMNS:
            value = fact.get(camel)
            if camel in audit_v2.BOOL_FACT_KEYS:
                value = int(bool(value))
            values.append(value)
        values += [None, None, None, 1, 1000, 1000]
        conn.execute(sql, values)


def insert_rollups(conn, rollups):
    columns = list(audit_v2.ROLLUP_KEY_COLUMNS) + list(audit_v2.ROLLUP_VALUE_COLUMNS)
    sql = "INSERT INTO v2_metric_rollups_5m (%s) VALUES (%s)" % (
        ",".join(columns), ",".join("?" for _ in columns))
    for key, values in rollups.items():
        conn.execute(sql, list(key) + [values.get(column, 0) for column in audit_v2.ROLLUP_VALUE_COLUMNS])


def make_db(path, rows, facts=None, rollups=None):
    facts = facts if facts is not None else audit_v2.reduce_all_facts(rows)
    rollups = rollups if rollups is not None else audit_v2.compute_rollups(facts.values())
    conn = sqlite3.connect(path)
    try:
        conn.executescript(SCHEMA)
        insert_raw(conn, rows)
        insert_facts(conn, facts.values())
        insert_rollups(conn, rollups)
        conn.commit()
    finally:
        conn.close()
    return facts


def write_json(path, value):
    Path(path).parent.mkdir(parents=True, exist_ok=True)
    Path(path).write_text(json.dumps(value, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def make_export(folder, raw_rows, facts, lo, hi, filters=None, page_size=3,
                include_details=False):
    folder = Path(folder)
    folder.mkdir(parents=True, exist_ok=True)
    filters = filters or {}
    window_facts = audit_v2.select_facts(facts, lo, hi, filters)
    overview = {"from": lo, "to": hi, "asOfMs": hi + 1000, "metricVersion": "v2",
                **audit_v2.aggregate_facts(window_facts)}
    # Empty health table in these unit-test databases.
    overview["completeness"] = {"receivedTurns": len(window_facts), "seqDelta": 0,
                                "droppedJson": 0, "droppedAudio": 0, "rate": None}
    overview["availableFilters"] = {
        "devices": sorted({f.get("deviceId") for f in facts if f.get("deviceId")}),
        "versions": sorted({f.get("appVersion") for f in facts if f.get("appVersion")}),
        "flavors": sorted({f.get("appFlavor") for f in facts if f.get("appFlavor")}),
    }
    overview["comparison"] = None
    write_json(folder / "overview.json", overview)
    write_json(folder / "trends.json", audit_v2.build_trends(facts, lo, hi, filters, "5m"))
    ordered = sorted(window_facts, key=lambda f: (f["startEpochMs"], f["turnId"]), reverse=True)
    pages = []
    for start in range(0, len(ordered), page_size):
        chunk = ordered[start:start + page_size]
        end = start + page_size
        cursor = None
        if end < len(ordered):
            cursor = base64.urlsafe_b64encode(
                ("%d|%s" % (chunk[-1]["startEpochMs"], chunk[-1]["turnId"])).encode("utf-8")
            ).decode("ascii").rstrip("=")
        pages.append({"items": chunk, "total": len(ordered), "nextCursor": cursor})
    if not pages:
        pages = [{"items": [], "total": 0, "nextCursor": None}]
    for index, page in enumerate(pages, 1):
        write_json(folder / ("turns-page-%02d.json" % index), page)
    write_json(folder / "navigation.json", audit_v2.build_navigation(raw_rows, lo, hi, filters))
    compare = audit_v2.build_compare(facts, lo, hi, "flavor:open", "flavor:iflytek")
    compare.pop("_flags", None)
    write_json(folder / "compare.json", compare)
    write_json(folder / "manifest.json", {"from": lo, "to": hi, "filters": filters})
    if include_details:
        for turn_id in [f["turnId"] for f in window_facts]:
            detail = {"fact": next(f for f in window_facts if f["turnId"] == turn_id),
                      "events": audit_v2._api_events_for_turn(raw_rows, turn_id),
                      "domainOperations": []}
            write_json(folder / "turns" / (turn_id + ".json"), detail)
    return overview


def golden_env(tmp):
    g2 = load_g2()
    rows = simulate_g2_delivery(g2)
    db = Path(tmp) / "golden.db"
    facts = make_db(db, rows)
    export = Path(tmp) / "export"
    lo, hi = g2["window"]["from"], g2["window"]["to"]
    make_export(export, rows, list(facts.values()), lo, hi, include_details=True)
    return g2, rows, facts, db, export, lo, hi


def run_cli(*args):
    return subprocess.run([sys.executable, "-B", str(AUDIT), *args],
                          capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=90)


class ReducerTests(unittest.TestCase):
    def _base_rows(self, turn="t1"):
        return [
            raw_row(turn + ":1", turn, "vad_end", 1000, 1500, {"entryType": "wake"}, received=10000),
            raw_row(turn + ":2", turn, "execute", 1100, 1650, {"result": "applied"}, result="applied", received=10000),
            raw_row(turn + ":3", turn, "tts_play_start", 1200, 1750, {}, received=10000),
            raw_row(turn + ":4", turn, "tts_play_end", 1300, 1850, {"event": "completed"}, result="completed", received=10000),
            raw_row(turn + ":5", turn, "turn_finished", 1400, 1950, {"entryType": "wake"}, received=10000),
        ]

    def test_reduce_turn_order_and_replay_independent(self):
        rows = self._base_rows()
        fact = audit_v2.reduce_turn(rows)
        self.assertEqual(fact, audit_v2.reduce_turn(list(reversed(rows))))
        self.assertEqual(fact, audit_v2.reduce_turn(rows + rows[:3]))
        self.assertEqual(150, fact["ttfrMs"])
        self.assertEqual(250, fact["ttfaMs"])
        self.assertEqual("valid", fact["latencyState"])
        self.assertEqual("none", fact["primaryFailure"])
        self.assertEqual("completed", fact["playbackState"])
        self.assertEqual("applied", fact["executionState"])
        self.assertEqual(1000, fact["startEpochMs"])
        self.assertEqual(1400, fact["endEpochMs"])
        self.assertEqual("wake", fact["entryType"])
        # event_uids are de-duplicated even if the caller passes the same rows again
        grouped = rows + [dict(row, id=99) for row in rows[:2]]
        self.assertEqual(fact, audit_v2.reduce_turn(grouped))

    def test_negative_latency_nulls_offending_metric_only(self):
        rows = [
            raw_row("n:1", "n", "vad_end", 1000, 1000, {"entryType": "wake"}, received=10000),
            raw_row("n:2", "n", "first_feedback", 1010, 950, {}, received=10000),
            raw_row("n:3", "n", "execute", 1050, 1100, {"result": "applied"}, result="applied", received=10000),
            raw_row("n:4", "n", "tts_play_start", 1100, 1200, {}, received=10000),
            raw_row("n:5", "n", "tts_play_end", 1300, 1400, {"event": "completed"}, result="completed", received=10000),
            raw_row("n:6", "n", "turn_finished", 1400, 1500, {"entryType": "wake"}, received=10000),
        ]
        fact = audit_v2.reduce_turn(rows)
        self.assertEqual("invalid", fact["latencyState"])
        self.assertIsNone(fact["ttfrMs"])  # raw -50, not replaced by the later +100 sample
        self.assertEqual(200, fact["ttfaMs"])
        self.assertEqual("wake", fact["entryType"])
        self.assertEqual("none", fact["primaryFailure"])
        # >120000 is invalid too and no valid ttfa remains -> invalid + null
        rows2 = [
            raw_row("m:1", "m", "vad_end", 1000, 0, {"entryType": "wake"}, received=10000),
            raw_row("m:2", "m", "tts_play_start", 1100, 120001, {}, received=10000),
            raw_row("m:3", "m", "turn_finished", 1200, 130000, {"entryType": "wake"}, received=10000),
        ]
        fact2 = audit_v2.reduce_turn(rows2)
        self.assertEqual("invalid", fact2["latencyState"])
        self.assertIsNone(fact2["ttfrMs"])
        self.assertIsNone(fact2["ttfaMs"])
        self.assertIsNone(fact2["ttsStartupMs"])

    def test_playback_and_execution_precedence(self):
        rows = [
            raw_row("e:1", "e", "vad_end", 1000, 1000, {"entryType": "button"}, received=10000),
            raw_row("e:2", "e", "device_arbiter", 1050, 1100, {"route": "cloud", "reason": "cloud_won"}, received=10000),
            raw_row("e:3", "e", "execute", 1100, 1200, {"result": "failed"}, result="failed", received=10000),
            raw_row("e:4", "e", "tts_play_start", 1150, 1250, {}, received=10000),
            raw_row("e:5", "e", "tts_play_end", 1300, 1450, {"event": "completed"}, result="completed", received=10000),
            raw_row("e:6", "e", "turn_finished", 1400, 1500, {"entryType": "button"}, received=10000),
        ]
        fact = audit_v2.reduce_turn(rows)
        self.assertEqual("failed", fact["executionState"])
        self.assertEqual("completed", fact["playbackState"])
        self.assertEqual("execution", fact["primaryFailure"])
        self.assertEqual("cloud_won", fact["finalRoute"])
        barge = [
            raw_row("b:1", "b", "vad_end", 2000, 2000, {"entryType": "wake"}, received=20000),
            raw_row("b:2", "b", "device_arbiter", 2050, 2100, {"route": "cloud", "reason": "cloud_won"}, received=20000),
            raw_row("b:3", "b", "execute", 2100, 2200, {"result": "applied"}, result="applied", received=20000),
            raw_row("b:4", "b", "tts_play_start", 2150, 2250, {}, received=20000),
            raw_row("b:5", "b", "tts_play_interrupted", 2300, 2450,
                    {"event": "interrupted", "bargeInType": "user_barge_in"}, result="interrupted",
                    received=20000),
            raw_row("b:6", "b", "turn_finished", 2400, 2500, {"entryType": "wake"}, received=20000),
        ]
        fact_b = audit_v2.reduce_turn(barge)
        self.assertEqual("interrupted", fact_b["playbackState"])
        self.assertEqual("user_barge_in", fact_b["bargeInType"])
        self.assertEqual("none", fact_b["primaryFailure"])
        self.assertEqual("valid", fact_b["latencyState"])

    def test_late_event_bad_payload_and_clock_skew(self):
        rows = [
            raw_row("l:1", "l", "vad_end", 1000, 1000, {"entryType": "wake"}, received=10000),
            raw_row("l:2", "l", "first_feedback", 1100, 1600, {}, received=10000),
            raw_row("l:3", "l", "tts_play_request", 1150, 1650, {}, received=10000),
            raw_row("l:4", "l", "tts_play_end", 1200, 1700, {"event": "failed"}, result="failed", received=10600),
            raw_row("l:5", "l", "turn_finished", 1300, 1800, {"entryType": "wake"}, received=10600),
        ]
        fact = audit_v2.reduce_turn(rows)
        self.assertTrue(fact["hasLateEvent"])
        self.assertEqual("failed", fact["playbackState"])
        self.assertEqual("playback", fact["primaryFailure"])
        self.assertEqual(min(r["received_ms"] - r["event_epoch_ms"] for r in rows), fact["clockSkewMs"])
        self.assertEqual(8850, fact["clockSkewMs"])
        bad = audit_v2.reduce_turn(rows + [
            raw_row("l:6", "l", "tts_play_end", 1250, 1750, {}, result="failed",
                    payload_json="{not-json", received=10600),
        ])
        self.assertTrue(bad["hasBadPayload"])
        self.assertEqual("failed", bad["playbackState"])
        marker = audit_v2.reduce_turn(rows + [
            raw_row("l:7", "l", "local_nlu", 1400, 1900, {"bad_payload": True}, received=10600),
        ])
        self.assertTrue(marker["hasBadPayload"])
        # exactly 500 ms spread is not late; 501 ms is
        not_late = [dict(r) for r in rows[:3]]
        for row in not_late:
            row["received_ms"] = 10000 if row["event_uid"] != "l:3" else 10500
        self.assertFalse(audit_v2.reduce_turn(not_late)["hasLateEvent"])
        for row in not_late:
            if row["event_uid"] == "l:3":
                row["received_ms"] = 10501
        self.assertTrue(audit_v2.reduce_turn(not_late)["hasLateEvent"])

    def test_missing_latency_state_and_parse_payload(self):
        rows = [
            raw_row("x:1", "x", "vad_end", 1000, 1000, {"entryType": "wake"}, received=10000),
            raw_row("x:2", "x", "device_arbiter", 1100, None, {"reason": "both_failed", "route": "none"},
                    result="failed", received=10000),
            raw_row("x:3", "x", "turn_finished", 1200, 1200, {"entryType": "wake"}, received=10000),
        ]
        fact = audit_v2.reduce_turn(rows)
        self.assertEqual("missing", fact["latencyState"])
        self.assertEqual("arbiter", fact["primaryFailure"])
        self.assertEqual("both_failed", fact["finalRoute"])
        self.assertEqual("failed", fact["arbiterState"])
        self.assertIsNone(fact["arbiterWaitMs"])
        self.assertEqual("absent", fact["executionState"])
        self.assertEqual("absent", fact["playbackState"])
        self.assertEqual(({}, False), audit_v2.parse_payload_json(None))
        self.assertEqual(({}, False), audit_v2.parse_payload_json(""))
        self.assertTrue(audit_v2.parse_payload_json("[]")[1])
        self.assertTrue(audit_v2.parse_payload_json('{"badPayload": true}')[1])
        self.assertFalse(audit_v2.parse_payload_json('{"bad_payload": false}')[1])

    def test_domain_falls_back_to_intent_prefix_with_optional_leading_slash(self):
        rows = [
            raw_row("d:1", "d", "utterance_start", 1000, 1000, {"entryType": "wake"},
                    received=10000, domain=None),
            raw_row("d:2", "d", "execute", 1100, 1100, {"intent": "/vehicle/climate.set"},
                    result="applied", received=10000, domain=None),
            raw_row("d:3", "d", "turn_finished", 1200, 1200, {"entryType": "wake"},
                    received=10000, domain=None),
        ]
        self.assertEqual("vehicle", audit_v2.reduce_turn(rows)["domain"])
        rows[1]["payload_json"] = json.dumps({"intent": "navigation/plan"})
        self.assertEqual("navigation", audit_v2.reduce_turn(rows)["domain"])


class GoldenAndAggregateTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.g2 = load_g2()
        cls.rows = simulate_g2_delivery(cls.g2)
        cls.facts = audit_v2.reduce_all_facts(cls.rows)
        cls.lo, cls.hi = cls.g2["window"]["from"], cls.g2["window"]["to"]

    def test_g2_expected_facts_cover_all_ten_and_match_reducer(self):
        self.assertEqual([f"G2-{i:02d}" for i in range(1, 11)], [t["id"] for t in self.g2["turns"]])
        for turn in self.g2["turns"]:
            fact = self.facts[turn["id"]]
            for key, value in turn["expected"].items():
                if key == "eventCount":
                    actual = sum(1 for row in self.rows if row["turn_id"] == turn["id"])
                else:
                    actual = fact[key]
                self.assertEqual(value, actual, "%s.%s" % (turn["id"], key))
        self.assertEqual(10, len(self.facts))
        self.assertEqual(152, len(self.rows))
        self.assertEqual("invalid", self.facts["G2-10"]["latencyState"])
        self.assertTrue(self.facts["G2-10"]["hasBadPayload"])
        self.assertTrue(self.facts["G2-03"]["hasLateEvent"])
        self.assertEqual("playback", self.facts["G2-03"]["primaryFailure"])
        self.assertEqual("execution", self.facts["G2-05"]["primaryFailure"])
        self.assertEqual("arbiter", self.facts["G2-08"]["primaryFailure"])
        self.assertIsNone(self.facts["G2-09"]["localNluMs"])
        self.assertIsNone(self.facts["G2-09"]["cloudAsrMs"])
        self.assertEqual("none", self.facts["G2-07"]["primaryFailure"])
        self.assertEqual("user_barge_in", self.facts["G2-07"]["bargeInType"])

    def test_aggregate_and_rollups_from_facts(self):
        agg = audit_v2.aggregate_facts(self.facts.values())
        self.assertEqual(agg, self.g2["expected"]["aggregate"])
        self.assertEqual(10, agg["totalTurns"])
        self.assertEqual(3, agg["abnormalTurns"])
        self.assertEqual(0.3, agg["abnormalRate"])
        self.assertEqual({"arbiter": 1, "execution": 1, "playback": 1, "timeout": 0}, agg["failureBreakdown"])
        self.assertEqual(7, agg["routes"]["cloud_won"])
        self.assertEqual(1, agg["routes"]["local_priority"])
        self.assertEqual(1, agg["routes"]["local_fallback_timeout"])
        self.assertEqual(1, agg["routes"]["both_failed"])
        self.assertEqual(3, agg["cache"]["hit"])
        self.assertEqual(5, agg["cache"]["miss"])
        self.assertEqual(0.375, agg["cache"]["hitRate"])
        self.assertEqual(8, agg["latency"]["ttfr"]["count"])
        self.assertEqual(7, agg["latency"]["ttfa"]["count"])
        self.assertEqual(1, agg["latency"]["ttfr"]["invalidCount"])
        self.assertEqual(1, agg["latency"]["ttfa"]["invalidCount"])
        self.assertEqual({"missingEndTurns": 0, "badPayloadTurns": 1, "lateEventTurns": 1,
                          "clockSkewP50Ms": 4950, "clockSkewP95Ms": 6200}, agg["dataQuality"])
        rollups = audit_v2.compute_rollups(self.facts.values())
        by_column = Counter()
        for row in rollups.values():
            for column, value in row.items():
                by_column[column] += value
        self.assertEqual(10, by_column["total_turns"])
        self.assertEqual(3, by_column["abnormal_turns"])
        self.assertEqual(1, by_column["fail_arbiter"])
        self.assertEqual(1, by_column["fail_execution"])
        self.assertEqual(1, by_column["fail_playback"])
        self.assertEqual(1, by_column["late_event_turns"])
        self.assertEqual(1, by_column["bad_payload_turns"])
        self.assertEqual(3, by_column["tts_cache_hit"])
        self.assertEqual(5, by_column["tts_cache_miss"])
        self.assertEqual(8, by_column["ttfr_valid_count"])
        self.assertEqual(sum(f["ttfrMs"] for f in self.facts.values()
                             if f["latencyState"] != "invalid" and f["ttfrMs"] is not None),
                         by_column["ttfr_sum_ms"])
        self.assertEqual(7, by_column["ttfa_valid_count"])
        # Rollup rows must be partitioned by the six-field key.
        self.assertEqual(len(rollups), len({(f["bucket5m"], f["deviceId"], f["appFlavor"],
                                             f["appVersion"], f["entryType"], f["domain"])
                                            for f in self.facts.values()}))

    def test_navigation_and_compare_recomputation(self):
        nav = audit_v2.build_navigation(self.rows, self.lo, self.hi, {})
        self.assertEqual(13, len(nav["operations"]))
        self.assertTrue(all(len(op["outcomes"]) == 11 for op in nav["operations"]))
        ops = {op["operation"]: op for op in nav["operations"]}
        self.assertEqual(2, ops["plan"]["total"])
        self.assertEqual(2, ops["plan"]["outcomes"]["succeeded"])
        self.assertEqual(1.0, ops["plan"]["successRate"])
        self.assertEqual(0, ops["plan"]["rateLimitedCount"])
        self.assertEqual([], ops["plan"]["samples"])
        self.assertEqual([], ops["plan"]["sampleTurnIds"])
        self.assertEqual(2, ops["search"]["total"])
        self.assertEqual(1, ops["search"]["outcomes"]["failed"])
        self.assertEqual(1, ops["search"]["outcomes"]["succeeded"])
        self.assertEqual(0.5, ops["search"]["successRate"])
        self.assertEqual(1, ops["search"]["failureCount"])
        self.assertEqual(1, ops["search"]["rateLimitedCount"])
        self.assertEqual(["G2-02"], ops["search"]["sampleTurnIds"])
        self.assertEqual(["nav-g2-02-search-01"], ops["search"]["sampleOperationUids"])
        self.assertEqual(1, ops["trip_request"]["total"])
        self.assertEqual(1, ops["trip_request"]["outcomes"]["handed_off"])
        self.assertEqual(0, ops["trip_request"]["failureCount"])
        self.assertEqual({"navigation_proposal_v1": 0, "legacy": 0, "declined": 0}, nav["handshakes"])
        compare = audit_v2.build_compare(self.facts.values(), self.lo, self.hi, "flavor:open", "flavor:iflytek")
        self.assertEqual(6, compare["left"]["n"])
        self.assertEqual(4, compare["right"]["n"])
        self.assertEqual(7, len(compare["rows"]))
        self.assertEqual(["abnormalRate", "ttfrP50Ms", "ttfrP95Ms", "ttfaP50Ms",
                          "ttfaP95Ms", "localDirectRate", "cacheHitRate"],
                         [row["key"] for row in compare["rows"]])
        self.assertFalse(compare["comparability"]["comparable"])
        self.assertTrue(compare["_flags"]["smallSample"])
        self.assertEqual({"wake": 4, "button": 1, "text": 1},
                         compare["comparability"]["leftDistribution"]["entry"])
        self.assertEqual({"wake": 2, "button": 1, "followup": 1},
                         compare["comparability"]["rightDistribution"]["entry"])
        self.assertEqual(6, next(r for r in compare["rows"] if r["key"] == "cacheHitRate")["leftN"])
        self.assertEqual(6, next(r for r in compare["rows"] if r["key"] == "ttfrP50Ms")["leftN"])
        self.assertEqual(2, next(r for r in compare["rows"] if r["key"] == "ttfrP50Ms")["rightN"])

    def test_navigation_handshake_classification(self):
        raw = [
            raw_row("h:1", None, "navigation_handshake", 5000, None, {"protocol": "navigation_proposal_v1"},
                    received=10000, device_id="d1", domain="navigation"),
            raw_row("h:2", None, "navigation_handshake", 5001, None, {"protocol": "legacy"}, received=10000),
            raw_row("h:3", None, "navigation_handshake", 5002, None, {"protocol": "navigation_proposal_v1",
                                                                      "decision": "declined"}, received=10000),
            raw_row("h:4", None, "navigation_handshake", 5003, None, {"result": "rejected"}, received=10000),
            raw_row("h:5", None, "navigation_handshake", 5004, None, {"result": "navigation_proposal_v1"},
                    received=10000),
            raw_row("h:6", None, "navigation_handshake", 5005, None, {}, received=10000),
        ]
        nav = audit_v2.build_navigation(raw, 0, 10000, {})
        self.assertEqual({"navigation_proposal_v1": 2, "legacy": 2, "declined": 2}, nav["handshakes"])


class AuditEndToEndTests(unittest.TestCase):
    def test_golden_audit_ok_with_expected_snapshot_and_details(self):
        with tempfile.TemporaryDirectory() as tmp:
            g2, rows, facts, db, export, lo, hi = golden_env(tmp)
            result = audit_v2.audit(db, export, G2)
            self.assertTrue(result["ok"], json.dumps(result["differences"][:8], ensure_ascii=False))
            self.assertEqual(0, result["differenceCount"])
            self.assertEqual(152, result["rawEventRows"])
            self.assertEqual(10, result["turnCount"])
            self.assertEqual(10, result["exportWindow"]["turns"])
            self.assertEqual(4, result["exportWindow"]["pages"])
            self.assertEqual(10, result["expectedTurnsChecked"])
            self.assertTrue(result["snapshotChecked"])

    def test_pre_late_and_post_late_states_each_audit_clean(self):
        with tempfile.TemporaryDirectory() as tmp:
            g2 = load_g2()
            lo, hi = g2["window"]["from"], g2["window"]["to"]
            for phase_count, name, expected_rows in ((1, "baseline", 150), (2, "after-late", 151)):
                state_dir = Path(tmp) / name
                state_dir.mkdir()
                rows = simulate_g2_delivery({**g2, "delivery": g2["delivery"][:phase_count]})
                self.assertEqual(expected_rows, len(rows))
                db = state_dir / "state.db"
                facts = make_db(db, rows)
                export = state_dir / "export"
                make_export(export, rows, list(facts.values()), lo, hi)
                result = audit_v2.audit(db, export)
                self.assertTrue(result["ok"], "%s: %s" % (name, json.dumps(result["differences"][:5], ensure_ascii=False)))
                self.assertEqual(10, result["turnCount"])
                self.assertEqual(expected_rows, result["rawEventRows"])
                self.assertEqual(10, result["rollupTotalTurns"])

    def test_completeness_health_overlap_and_rate(self):
        with tempfile.TemporaryDirectory() as tmp:
            g2, rows, facts, db, export, lo, hi = golden_env(tmp)
            conn = sqlite3.connect(db)
            conn.execute(
                "INSERT INTO v2_device_ingest_health "
                "(device_id, app_flavor, bucket_5m, seq_delta, dropped_json, dropped_audio, received_ms) "
                "VALUES ('g2-open-01','open',?,?,?,?,?)", (lo, 6, 1, 0, lo + 1000))
            conn.commit()
            conn.close()
            overview = json.loads((export / "overview.json").read_text(encoding="utf-8"))
            overview["completeness"] = {"receivedTurns": 10, "seqDelta": 6, "droppedJson": 1,
                                        "droppedAudio": 0, "rate": 1.0}
            write_json(export / "overview.json", overview)
            self.assertTrue(audit_v2.audit(db, export)["ok"])
            overview["completeness"]["seqDelta"] = 10
            overview["completeness"]["rate"] = 10 / 11
            write_json(export / "overview.json", overview)
            result = audit_v2.audit(db, export)
            self.assertFalse(result["ok"])
            self.assertIn("overview.completeness.seqDelta",
                          [difference["where"] for difference in result["differences"]])

    def test_rollup_counter_mismatch_is_detected_and_exit_one(self):
        with tempfile.TemporaryDirectory() as tmp:
            g2, rows, facts, db, export, lo, hi = golden_env(tmp)
            # confirm a clean baseline via CLI as well
            clean = run_cli("--db", str(db), "--export", str(export), "--expected", str(G2))
            self.assertEqual(0, clean.returncode, clean.stderr + clean.stdout)
            self.assertTrue(json.loads(clean.stdout)["ok"])
            conn = sqlite3.connect(db)
            conn.execute("UPDATE v2_metric_rollups_5m SET abnormal_turns = abnormal_turns + 1 "
                         "WHERE bucket_5m = ? AND device_id = ?", (lo + 3600000, "g2-open-01"))
            conn.commit()
            conn.close()
            bad = run_cli("--db", str(db), "--export", str(export))
            self.assertEqual(1, bad.returncode, bad.stderr)
            parsed = json.loads(bad.stdout)
            self.assertFalse(parsed["ok"])
            self.assertTrue(any("abnormal_turns" in d["where"] for d in parsed["differences"]))

    def test_rollup_sum_versus_fact_count_detected(self):
        with tempfile.TemporaryDirectory() as tmp:
            g2, rows, facts, db, export, lo, hi = golden_env(tmp)
            conn = sqlite3.connect(db)
            conn.execute("DELETE FROM v2_metric_rollups_5m WHERE bucket_5m = ? AND device_id = ?",
                         (lo + 7200000, "g2-open-01"))  # G2-03 bucket
            conn.commit()
            conn.close()
            result = audit_v2.audit(db, export)
            self.assertFalse(result["ok"])
            self.assertTrue(any(d["where"] == "rollups.total_turns.sum_vs_turn_facts.count"
                                for d in result["differences"]))

    def test_pagination_duplicate_missing_and_order_are_detected(self):
        with tempfile.TemporaryDirectory() as tmp:
            g2, rows, facts, db, export, lo, hi = golden_env(tmp)
            page1 = export / "turns-page-01.json"
            original = json.loads(page1.read_text(encoding="utf-8"))
            mutated = copy.deepcopy(original)
            mutated["items"].append(copy.deepcopy(mutated["items"][0]))
            write_json(page1, mutated)
            result = audit_v2.audit(db, export)
            self.assertFalse(result["ok"])
            wheres = [d["where"] for d in result["differences"]]
            self.assertIn("turns.pages.duplicateTurnIds", wheres)
            self.assertIn("turns.pages.order", wheres)
        with tempfile.TemporaryDirectory() as tmp:
            g2, rows, facts, db, export, lo, hi = golden_env(tmp)
            page2 = export / "turns-page-02.json"
            mutated = json.loads(page2.read_text(encoding="utf-8"))
            removed = mutated["items"].pop(0)
            mutated["total"] = 9
            write_json(page2, mutated)
            result = audit_v2.audit(db, export)
            self.assertFalse(result["ok"])
            wheres = [d["where"] for d in result["differences"]]
            self.assertIn("turns.pages.missingTurnIds", wheres)
            self.assertIn("turns.pages[1].total", wheres)
        with tempfile.TemporaryDirectory() as tmp:
            g2, rows, facts, db, export, lo, hi = golden_env(tmp)
            p1 = export / "turns-page-01.json"
            p2 = export / "turns-page-02.json"
            a, b = json.loads(p1.read_text(encoding="utf-8")), json.loads(p2.read_text(encoding="utf-8"))
            # Swap one item between pages but keep cursor metadata/total.
            a["items"][0], b["items"][0] = b["items"][0], a["items"][0]
            write_json(p1, a)
            write_json(p2, b)
            result = audit_v2.audit(db, export)
            self.assertFalse(result["ok"])
            self.assertIn("turns.pages.order", [d["where"] for d in result["differences"]])

    def test_turns_json_list_of_pages_is_supported(self):
        with tempfile.TemporaryDirectory() as tmp:
            g2, rows, facts, db, export, lo, hi = golden_env(tmp)
            pages = [json.loads(p.read_text(encoding="utf-8"))
                     for p in sorted(export.glob("turns-page-*.json"))]
            for p in export.glob("turns-page-*.json"):
                p.unlink()
            write_json(export / "turns.json", pages)
            self.assertTrue(audit_v2.audit(db, export)["ok"])

    def test_overview_trends_navigation_compare_mismatches_detected(self):
        with tempfile.TemporaryDirectory() as tmp:
            g2, rows, facts, db, export, lo, hi = golden_env(tmp)
            overview = json.loads((export / "overview.json").read_text(encoding="utf-8"))
            overview["totalTurns"] += 1
            overview["latency"]["ttfr"]["p99Ms"] += 1
            write_json(export / "overview.json", overview)
            result = audit_v2.audit(db, export)
            wheres = [d["where"] for d in result["differences"]]
            self.assertIn("overview.totalTurns", wheres)
            self.assertIn("overview.latency.ttfr.p99Ms", wheres)
        with tempfile.TemporaryDirectory() as tmp:
            g2, rows, facts, db, export, lo, hi = golden_env(tmp)
            trends = json.loads((export / "trends.json").read_text(encoding="utf-8"))
            trends["buckets"][0]["totalTurns"] += 2
            write_json(export / "trends.json", trends)
            nav = json.loads((export / "navigation.json").read_text(encoding="utf-8"))
            nav["operations"][0]["total"] += 1
            write_json(export / "navigation.json", nav)
            cmp = json.loads((export / "compare.json").read_text(encoding="utf-8"))
            cmp["rows"][0]["delta"] += 0.1
            write_json(export / "compare.json", cmp)
            result = audit_v2.audit(db, export)
            wheres = [d["where"] for d in result["differences"]]
            self.assertTrue(any(w.startswith("trends.buckets[0].totalTurns") for w in wheres))
            self.assertIn("navigation.operations[0].total", wheres)
            self.assertIn("compare.rows[0].delta", wheres)

    def test_expected_fact_and_snapshot_mismatch_detected(self):
        with tempfile.TemporaryDirectory() as tmp:
            g2, rows, facts, db, export, lo, hi = golden_env(tmp)
            altered = copy.deepcopy(g2)
            altered["turns"][0]["expected"]["ttfrMs"] = 999
            altered["expected"]["snapshot"]["rawEventRows"] = 151
            expected_path = Path(tmp) / "altered-g2.json"
            write_json(expected_path, altered)
            result = audit_v2.audit(db, export, expected_path)
            self.assertFalse(result["ok"])
            wheres = [d["where"] for d in result["differences"]]
            self.assertIn("expected.G2-01.ttfrMs", wheres)
            self.assertIn("snapshot.rawEventRows", wheres)

    def test_missing_export_and_bad_db_exit_two(self):
        with tempfile.TemporaryDirectory() as tmp:
            g2, rows, facts, db, export, lo, hi = golden_env(tmp)
            missing = run_cli("--db", str(db), "--export", str(Path(tmp) / "nope"))
            self.assertEqual(2, missing.returncode, missing.stdout + missing.stderr)
            self.assertFalse(json.loads(missing.stdout)["ok"])
            self.assertIn("inputErrors", json.loads(missing.stdout))
            (export / "trends.json").unlink()
            incomplete = run_cli("--db", str(db), "--export", str(export))
            self.assertEqual(2, incomplete.returncode, incomplete.stdout + incomplete.stderr)
            self.assertFalse(json.loads(incomplete.stdout)["ok"])
            not_db = run_cli("--db", str(export / "overview.json"), "--export", str(export))
            self.assertEqual(2, not_db.returncode, not_db.stdout + not_db.stderr)

    def test_audit_is_read_only(self):
        with tempfile.TemporaryDirectory() as tmp:
            g2, rows, facts, db, export, lo, hi = golden_env(tmp)
            before = hashlib.sha256(db.read_bytes()).hexdigest()
            stat_before = db.stat().st_mtime_ns
            result = audit_v2.audit(db, export, G2)
            self.assertTrue(result["ok"])
            self.assertEqual(before, hashlib.sha256(db.read_bytes()).hexdigest())
            self.assertEqual(stat_before, db.stat().st_mtime_ns)
            # The connection is switched to PRAGMA query_only and opened via mode=ro.
            conn = audit_v2._open_readonly(db)
            try:
                with self.assertRaises(sqlite3.OperationalError):
                    conn.execute("UPDATE v2_turn_facts SET revision = revision + 1")
            finally:
                conn.close()

    def test_filtered_export_with_manifest(self):
        with tempfile.TemporaryDirectory() as tmp:
            g2 = load_g2()
            rows = simulate_g2_delivery(g2)
            facts = audit_v2.reduce_all_facts(rows)
            db = Path(tmp) / "f.db"
            make_db(db, rows, facts)
            export = Path(tmp) / "export"
            lo, hi = g2["window"]["from"], g2["window"]["to"]
            make_export(export, rows, list(facts.values()), lo, hi,
                        filters={"flavor": "open"}, include_details=False)
            result = audit_v2.audit(db, export)
            self.assertTrue(result["ok"], json.dumps(result["differences"][:5], ensure_ascii=False))
            self.assertEqual(6, result["exportWindow"]["turns"])


class LoadHelperTests(unittest.TestCase):
    def test_turn_event_generator_has_full_v2_envelopes(self):
        required = {"eventUid", "turnId", "sessionId", "spanId", "parentSpanId", "emitter",
                    "stage", "phase", "eventEpochMs", "deviceMonoMs", "durationMs", "level",
                    "result", "reason", "domain", "operationId", "payload"}
        for variant in range(5):
            events, late = load_v2.make_turn_events("live-42-000001", 1797600000000,
                                                    variant=variant, entry="wake")
            self.assertEqual(15, len(events), variant)
            self.assertIsNone(late)
            self.assertEqual(15, len({event["eventUid"] for event in events}))
            self.assertTrue(all(required <= set(event) for event in events))
            self.assertTrue(all(event["phase"] in ("start", "end", "point") for event in events))
            self.assertTrue(all(isinstance(event["payload"], dict) for event in events))
            self.assertTrue(any(event["emitter"] == "server" for event in events))
            self.assertTrue(any(event["emitter"] == "client" for event in events))
            self.assertTrue(all(event["deviceMonoMs"] is None for event in events
                                if event["emitter"] == "server"))
            self.assertEqual(events, load_v2.make_turn_events(
                "live-42-000001", 1797600000000, variant=variant, entry="wake")[0])
            env = load_v2.make_envelope(load_v2.PROFILES[variant % len(load_v2.PROFILES)], events, None)
            self.assertEqual(2, env["schemaVersion"])
            self.assertEqual(events, env["events"])
            self.assertIn(env["appFlavor"], ("open", "iflytek"))
        events4 = load_v2.make_turn_events("x", 1797600000000, variant=4)[0]
        interrupted = next(event for event in events4 if event["stage"] == "tts_play_interrupted")
        self.assertEqual("user_barge_in", interrupted["payload"]["bargeInType"])

    def test_drop_end_returns_one_failed_late_event(self):
        main, late = load_v2.make_turn_events("live-42-000002", 1797600000000, variant=1, drop_end=True)
        self.assertEqual(14, len(main))
        self.assertIsNotNone(late)
        self.assertEqual("tts_play_end", late["stage"])
        self.assertEqual("failed", late["result"])
        self.assertEqual("failed", late["payload"]["event"])
        self.assertNotIn(late["eventUid"], {event["eventUid"] for event in main})
        self.assertEqual(15, len({event["eventUid"] for event in main} | {late["eventUid"]}))
        # drop_end on the barge-in variant is guarded to produce a play_end variant
        main4, late4 = load_v2.make_turn_events("live-42-000004", 1797600000000, variant=4, drop_end=True)
        self.assertEqual(14, len(main4))
        self.assertIsNotNone(late4)

    def test_bulk_batch_shape_and_volume(self):
        anchor = 1797600000000
        span = 6 * 86400000
        batch = load_v2.make_bulk_batch(0, seed=42, bulk_turns=100000, anchor_ms=anchor,
                                        span_ms=span, batch_events=500)
        self.assertEqual(33, batch["turnCount"])
        self.assertEqual(33 * 15, batch["eventCount"])
        self.assertEqual(495, len(batch["envelope"]["events"]))
        self.assertEqual(2, batch["envelope"]["schemaVersion"])
        self.assertEqual([], [e for e in batch["envelope"]["events"] if not e["eventUid"]])
        turn_ids = {e["turnId"] for e in batch["envelope"]["events"]}
        self.assertEqual(33, len(turn_ids))
        self.assertTrue(all(tid.startswith("bulk-42-") for tid in turn_ids))
        epochs = [e["eventEpochMs"] for e in batch["envelope"]["events"]]
        self.assertTrue(all(anchor - span - 1500 <= epoch <= anchor + 1500 for epoch in epochs))
        last_index = (100000 + 33 - 1) // 33 - 1
        last = load_v2.make_bulk_batch(last_index, seed=42, bulk_turns=100000, anchor_ms=anchor,
                                       span_ms=span, batch_events=500)
        self.assertEqual(10, last["turnCount"])
        self.assertEqual(150, last["eventCount"])
        self.assertIsNone(load_v2.make_bulk_batch(last_index + 1, seed=42, bulk_turns=100000,
                                                  anchor_ms=anchor, span_ms=span, batch_events=500))
        self.assertEqual(33, load_v2.bulk_turns_per_batch(500))
        with contextlib.redirect_stderr(io.StringIO()), self.assertRaises(SystemExit):
            load_v2.build_parser().parse_args([])

    def test_latency_statistics_are_nearest_rank_and_slo_gate_is_strict(self):
        self.assertEqual(3.0, load_v2.percentile([5, 1, 3, 2, 4], 50))
        self.assertEqual(5.0, load_v2.percentile([1, 2, 3, 4, 5], 95))
        self.assertIsNone(load_v2.percentile([], 95))
        stats = load_v2.latency_stats([1, 2, 3, 4, 100])
        self.assertEqual({"count": 5, "p50Ms": 3.0, "p95Ms": 100.0, "p99Ms": 100.0,
                          "maxMs": 100.0, "meanMs": 22.0}, stats)
        zero = load_v2.latency_stats([])
        self.assertEqual(0, zero["count"])
        self.assertIsNone(zero["p95Ms"])
        summary = {
            "latency": {name: load_v2.latency_stats([10.0]) for name in
                        ("ingest", "visibility", "overview", "trends", "turns", "detail")},
            "counts": {"busyOr503Count": 0, "errorCount": 0, "lostTurns": 0,
                       "bulkTurnsRequested": 0},
        }
        self.assertTrue(load_v2.evaluate_slo(summary))
        summary["latency"]["ingest"] = load_v2.latency_stats([20.1])
        self.assertFalse(load_v2.evaluate_slo(summary))
        self.assertTrue(any("ingestP95Ms" in failure for failure in summary["failures"]))
        summary["latency"]["ingest"] = load_v2.latency_stats([20.0])
        summary["counts"]["busyOr503Count"] = 1
        summary["counts"]["errorCount"] = 1
        self.assertFalse(load_v2.evaluate_slo(summary))
        summary["counts"].update(busyOr503Count=0, errorCount=0, lostTurns=1)
        self.assertFalse(load_v2.evaluate_slo(summary))
        summary["counts"]["lostTurns"] = 0
        summary["latency"]["visibility"] = load_v2.latency_stats([])
        self.assertFalse(load_v2.evaluate_slo(summary))

    def test_load_cli_defaults_and_generator_determinism(self):
        parser = load_v2.build_parser()
        args = parser.parse_args(["--url", "http://127.0.0.1:9", "--access-token", "a", "--admin-token", "b"])
        self.assertEqual(180.0, args.duration)
        self.assertEqual(10.0, args.rate)
        self.assertEqual(42, args.seed)
        self.assertEqual(4, args.readers)
        self.assertIsNone(args.bulk_turns)
        self.assertEqual(144.0, args.bulk_span_hours)
        args2 = parser.parse_args(["--url", "http://127.0.0.1:9", "--access-token", "a", "--admin-token", "b",
                                   "--seed-bulk"])
        self.assertTrue(args2.seed_bulk)
        # The first and last synthetic turns are deterministic and unique.
        first = load_v2.make_bulk_batch(0, seed=7, bulk_turns=66, anchor_ms=1797600000000,
                                        span_ms=3600000)[ "envelope"]["events"]
        last = load_v2.make_bulk_batch(1, seed=7, bulk_turns=66, anchor_ms=1797600000000,
                                       span_ms=3600000)["envelope"]["events"]
        self.assertEqual(set(), {e["turnId"] for e in first} & {e["turnId"] for e in last})
        self.assertEqual(set(), {e["eventUid"] for e in first} & {e["eventUid"] for e in last})
        self.assertEqual(66, len({e["turnId"] for e in first} | {e["turnId"] for e in last}))


if __name__ == "__main__":
    unittest.main()
