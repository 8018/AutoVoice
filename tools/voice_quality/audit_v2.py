"""Independent, read-only Telemetry 2.0 audit (Python standard library only).

This module deliberately does not import server or client code.  It reads a
consistent SQLite backup, reduces v2_raw_events by the contract in
docs/telemetry-v2/04-implementation-contract.md, and compares the result with
an exported API snapshot.  It never writes to the database (URI mode=ro).
"""
from __future__ import annotations
import argparse
import json
import re
import sqlite3
import sys
from collections import Counter, defaultdict
from pathlib import Path

from audit_facts import (
    APP_FLAVORS, AuditInputError, BARGE_IN_TYPES, BOOL_FACT_KEYS, CACHE_STATES, CLOUD_ROUTES,
    DOMAINS, ENTRY_TYPES, FACT_COLUMNS, FACT_DB, FILTER_FIELDS, FINAL_ROUTES, LATENCY_KEYS,
    NAV_OPERATIONS, NAV_OUTCOMES, NAV_SUCCESS, PRIMARY_FAILURES, ROLLUP_KEY_COLUMNS,
    ROLLUP_VALUE_COLUMNS, SCHEMA_VERSION, _MISSING, _RECEIVED_SPREAD_MS, _TIME_LIMIT_MS,
    _apply_arbiter, _as_row_dict, _canonical_key, _cloud_asr_duration, _effective_result,
    _first_duration, _first_nonblank, _flag, _num, _pick, _prepared, _reason_text, _row_fingerprint,
    _text, dedupe_events, parse_payload_json, reduce_all_facts, reduce_turn
)
from audit_metrics import (
    _add_diff, _distribution, _handshake_class, _latency_stat, _normalize_flavor, _numeric_equal,
    _raw_rate_limited, _rollup_key, _side_metrics, _strata_diff, aggregate_facts, build_compare,
    build_navigation, build_trends, camel_from_db_row, compare_value, compute_rollups,
    derived_subset, fact_matches, navigation_operations_from_raw, parse_slice_spec, quantile,
    select_facts
)


# ---------------------------------------------------------------------------
# Export directory loading
# ---------------------------------------------------------------------------

def _read_json(path, what="JSON file"):
    try:
        return json.loads(Path(path).read_text(encoding="utf-8-sig"))
    except FileNotFoundError:
        raise AuditInputError("missing %s: %s" % (what, path))
    except (OSError, ValueError, UnicodeError) as exc:
        raise AuditInputError("cannot read %s %s: %s" % (what, path, exc))


def _natural_key(path):
    return [int(part) if part.isdigit() else part.lower()
            for part in re.split(r"(\d+)", Path(path).name)]


def _coerce_pages(doc):
    if isinstance(doc, dict) and isinstance(doc.get("pages"), list):
        doc = doc["pages"]
    if isinstance(doc, list):
        if all(isinstance(item, dict) and ("items" in item or "nextCursor" in item or "total" in item) for item in doc):
            pages = list(doc)
        else:
            pages = [{"items": doc, "total": len(doc), "nextCursor": None}]
    elif isinstance(doc, dict) and "items" in doc:
        pages = [doc]
    else:
        raise AuditInputError("turns.json must be a page, a list of pages, or a list of turn items")
    out = []
    for page in pages:
        if isinstance(page, list):
            out.append({"items": page, "total": None, "nextCursor": None, "_items_only": True})
        elif isinstance(page, dict) and isinstance(page.get("items"), list):
            out.append(page)
        else:
            raise AuditInputError("turns page is not an API response with items[]")
    return out


def load_turns_pages(export_dir):
    folder = Path(export_dir)
    files = sorted(folder.glob("turns-page-*.json"), key=_natural_key)
    if files:
        return [_read_json(path, "turns page") for path in files], [str(path) for path in files]
    path = folder / "turns.json"
    if not path.exists():
        raise AuditInputError("missing turns pages: turns-page-*.json or turns.json")
    return _coerce_pages(_read_json(path, "turns.json")), [str(path)]


def _load_expected(path_or_data):
    """Normalize supported expected-facts fixtures into a common shape."""
    if isinstance(path_or_data, (str, Path)):
        data = _read_json(path_or_data, "expected fixture")
    else:
        data = path_or_data
    if not isinstance(data, (dict, list)):
        raise AuditInputError("expected fixture must be an object or list")
    raw_turns = data
    top_expected = data if isinstance(data, dict) and ("turns" not in data and "expectedTurns" not in data) else None
    if isinstance(data, dict):
        if "expectedTurns" in data and isinstance(data["expectedTurns"], dict):
            raw_turns = data["expectedTurns"]
        elif isinstance(data.get("turns"), list):
            raw_turns = data["turns"]
        elif isinstance(data.get("turns"), dict):
            raw_turns = data["turns"]
        elif isinstance(data.get("expected"), dict) and isinstance(data["expected"].get("turns"), (list, dict)):
            top_expected = data
            raw_turns = data["expected"]["turns"]
    turns = {}
    if isinstance(raw_turns, dict):
        for turn_id, value in raw_turns.items():
            if isinstance(value, dict) and isinstance(value.get("expected"), dict):
                turns[str(turn_id)] = value["expected"]
            elif isinstance(value, dict):
                turns[str(turn_id)] = value
    elif isinstance(raw_turns, list):
        for item in raw_turns:
            if not isinstance(item, dict):
                continue
            turn_id = _first_nonblank(item.get("id"), item.get("turnId"), item.get("turn_id"))
            expected = item.get("expected") if isinstance(item.get("expected"), dict) else None
            if turn_id and expected is None:
                # Also accept a plain fact list: {"turnId": ..., "ttfrMs": ...}.
                expected = {key: value for key, value in item.items()
                            if key not in ("id", "turnId", "turn_id", "title", "covers", "batchIds")}
            if turn_id and expected is not None:
                turns[turn_id] = expected
    aggregate = None
    snapshot = None
    if isinstance(data, dict):
        candidate = data.get("expected") if isinstance(data.get("expected"), dict) and "turns" not in data.get("expected", {}) else data
        if isinstance(candidate, dict):
            aggregate = candidate.get("aggregate") or candidate.get("expectedAggregate")
            snapshot = candidate.get("snapshot") or data.get("snapshot")
    return {"turns": turns, "aggregate": aggregate, "snapshot": snapshot, "raw": data}


def _load_snapshot(export_dir, manifest, expected_bundle, explicit_path=None):
    if explicit_path:
        return _read_json(explicit_path, "snapshot file")
    snapshot_file = Path(export_dir) / "snapshot.json"
    if snapshot_file.exists():
        return _read_json(snapshot_file, "snapshot.json")
    if isinstance(manifest, dict) and manifest.get("snapshot") is not None:
        snap = manifest["snapshot"]
        if isinstance(snap, str):
            path = Path(export_dir) / snap
            return _read_json(path, "manifest snapshot")
        if isinstance(snap, dict):
            return snap
    if expected_bundle and isinstance(expected_bundle.get("snapshot"), dict):
        return expected_bundle["snapshot"]
    return None


def _load_manifest(export_dir):
    path = Path(export_dir) / "manifest.json"
    if path.exists():
        data = _read_json(path, "manifest.json")
        if not isinstance(data, dict):
            raise AuditInputError("manifest.json must contain a JSON object")
        return data
    return {}


def _bool_counts_diff(snapshot, key, actual, diffs, path):
    if key in snapshot and snapshot[key] != actual:
        _add_diff(diffs, path, snapshot[key], actual)


def check_snapshot(snapshot, raw_rows, recomputed_facts, stored_facts, rollups_db, db_raw_count, db_distinct_uids):
    """Validate optional expected row counts and replay invariants."""
    diffs = []
    if not isinstance(snapshot, dict):
        return diffs
    uid_counts = Counter(_text(_as_row_dict(row).get("event_uid")) for row in raw_rows)
    turn_counts = Counter(_text(_as_row_dict(row).get("turn_id")) for row in raw_rows)
    stored_camel = {tid: camel_from_db_row(row) for tid, row in (stored_facts or {}).items()}

    def count_check(keys, actual, label):
        for key in keys:
            if key in snapshot:
                if snapshot[key] != actual:
                    _add_diff(diffs, "snapshot." + label, snapshot[key], actual)
                return
    count_check(("rawEventRows", "rawEvents", "raw_rows", "raw_event_rows"), db_raw_count, "rawEventRows")
    count_check(("distinctEventUids", "distinct_event_uids", "uniqueEventUids"), db_distinct_uids, "distinctEventUids")
    count_check(("turnFactRows", "turnFacts", "turn_fact_rows"), len(stored_facts or {}), "turnFactRows")
    rollup_total = sum(row.get("total_turns", 0) for row in (rollups_db or {}).values())
    count_check(("rollupTotalTurns", "rollup_total_turns", "rollupTurns"), rollup_total, "rollupTotalTurns")

    if isinstance(snapshot.get("turnIds"), list):
        compare_value(sorted(snapshot["turnIds"]), sorted(recomputed_facts), "snapshot.turnIds", diffs)
    if isinstance(snapshot.get("turnEventCounts"), dict):
        for turn_id, expected in snapshot["turnEventCounts"].items():
            actual = turn_counts.get(turn_id, 0)
            if expected != actual:
                _add_diff(diffs, "snapshot.turnEventCounts." + turn_id, expected, actual)
    if isinstance(snapshot.get("eventUidCounts"), dict):
        for uid, expected in snapshot["eventUidCounts"].items():
            actual = uid_counts.get(uid, 0)
            if expected != actual:
                _add_diff(diffs, "snapshot.eventUidCounts." + uid, expected, actual)
    for key in ("replayedEventUids", "duplicateEventUids", "uniqueEventUids", "singleCopyEventUids"):
        if isinstance(snapshot.get(key), list):
            for uid in snapshot[key]:
                if uid_counts.get(uid, 0) != 1:
                    _add_diff(diffs, "snapshot.%s.%s" % (key, uid), 1, uid_counts.get(uid, 0))
    if isinstance(snapshot.get("facts"), dict):
        for turn_id, expected in snapshot["facts"].items():
            actual = dict(recomputed_facts.get(turn_id, {}))
            actual.update({k: v for k, v in stored_camel.get(turn_id, {}).items()
                           if k in ("revision", "createdMs", "updatedMs", "asrCloud", "asrLocal", "audioPath")})
            if turn_id not in recomputed_facts:
                _add_diff(diffs, "snapshot.facts." + turn_id, expected, "<missing turn>")
                continue
            compare_value(expected, actual, "snapshot.facts." + turn_id, diffs)

    invariants = snapshot.get("replay")
    if invariants is None:
        invariants = snapshot.get("replayInvariants")
    if isinstance(invariants, dict):
        invariants = [invariants]
    if isinstance(invariants, list):
        for index, invariant in enumerate(invariants):
            if not isinstance(invariant, dict):
                continue
            prefix = "snapshot.replay[%d]" % index
            for uid in invariant.get("eventUids", []) if isinstance(invariant.get("eventUids"), list) else []:
                if uid_counts.get(uid, 0) != 1:
                    _add_diff(diffs, prefix + ".eventUids." + uid, 1, uid_counts.get(uid, 0))
            for turn_id in invariant.get("turnIds", []) if isinstance(invariant.get("turnIds"), list) else []:
                if turn_id not in recomputed_facts:
                    _add_diff(diffs, prefix + ".turnIds." + turn_id, "turn fact", "<missing>")
            before, after = invariant.get("before"), invariant.get("after")
            deltas = invariant.get("deltas")
            if isinstance(before, dict) and isinstance(after, dict):
                for key, before_value in before.items():
                    if key not in after or not isinstance(before_value, (int, float)) or not isinstance(after[key], (int, float)):
                        continue
                    actual_delta = after[key] - before_value
                    if isinstance(deltas, dict) and key in deltas:
                        if actual_delta != deltas[key]:
                            _add_diff(diffs, prefix + ".deltas." + key, deltas[key], actual_delta)
                    if "deltas" not in invariant and invariant.get("unchanged") is True and actual_delta != 0:
                        _add_diff(diffs, prefix + ".unchanged." + key, 0, actual_delta)
    return diffs


# ---------------------------------------------------------------------------
# Main audit flow
# ---------------------------------------------------------------------------

def _open_readonly(db_path):
    path = Path(db_path).resolve()
    if not path.is_file():
        raise AuditInputError("database not found: %s" % path)
    try:
        conn = sqlite3.connect(path.as_uri() + "?mode=ro", uri=True)
        conn.row_factory = sqlite3.Row
        conn.execute("PRAGMA query_only=ON")
        return conn
    except sqlite3.Error as exc:
        raise AuditInputError("cannot open SQLite read-only: %s" % exc)


def _table_exists(conn, name):
    return conn.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?", (name,)).fetchone() is not None


def _facts_from_db(conn):
    if not _table_exists(conn, "v2_turn_facts"):
        return {}
    rows = conn.execute("SELECT * FROM v2_turn_facts").fetchall()
    return {_text(row["turn_id"]): dict(row) for row in rows}


def _rollups_from_db(conn):
    if not _table_exists(conn, "v2_metric_rollups_5m"):
        return {}
    out = {}
    for row in conn.execute("SELECT * FROM v2_metric_rollups_5m").fetchall():
        data = dict(row)
        key = tuple(data.get(column) for column in ROLLUP_KEY_COLUMNS)
        out[key] = data
    return out


def _completeness(conn, window_facts, lo, hi, filters):
    if not _table_exists(conn, "v2_device_ingest_health"):
        return None
    bucket_lo = (lo // 300000) * 300000
    bucket_hi = ((hi + 299999) // 300000) * 300000
    sql = ("SELECT COALESCE(SUM(seq_delta),0) AS seq_delta, "
           "COALESCE(SUM(dropped_json),0) AS dropped_json, "
           "COALESCE(SUM(dropped_audio),0) AS dropped_audio "
           "FROM v2_device_ingest_health WHERE bucket_5m >= ? AND bucket_5m < ?")
    params = [bucket_lo, bucket_hi]
    if (filters or {}).get("device") not in (None, ""):
        sql += " AND device_id = ?"
        params.append(filters["device"])
    if (filters or {}).get("flavor") not in (None, ""):
        sql += " AND app_flavor = ?"
        params.append(filters["flavor"])
    row = conn.execute(sql, params).fetchone()
    seq_delta = row["seq_delta"] if row else 0
    dropped_json = row["dropped_json"] if row else 0
    dropped_audio = row["dropped_audio"] if row else 0
    total = len(window_facts)
    denominator = seq_delta + dropped_json
    return {
        "receivedTurns": total, "seqDelta": seq_delta, "droppedJson": dropped_json,
        "droppedAudio": dropped_audio,
        "rate": min(1.0, total / denominator) if denominator else None,
    }


def _fact_from_page_item(item):
    return {key: item.get(key) for key in derived_subset({}).keys()}


def _compare_fact(expected, actual, path, diffs):
    compare_value(derived_subset(expected), actual, path, diffs)


def _compare_trends(actual, expected, diffs):
    for key in ("from", "to", "granularity"):
        if key in actual and actual[key] != expected[key]:
            _add_diff(diffs, "trends." + key, expected[key], actual[key])
    compare_value(expected["buckets"], actual.get("buckets"), "trends.buckets", diffs)


def _compare_navigation(actual, expected, diffs):
    for key in ("from", "to"):
        if key in actual and actual[key] != expected[key]:
            _add_diff(diffs, "navigation." + key, expected[key], actual[key])
    compare_value(expected, actual, "navigation", diffs)


def _compare_compare(actual, facts, lo, hi, diffs):
    left_actual, right_actual = actual.get("left"), actual.get("right")
    if not isinstance(left_actual, dict) or not isinstance(right_actual, dict):
        _add_diff(diffs, "compare.left/right", "objects with spec", {"left": type(left_actual).__name__, "right": type(right_actual).__name__})
        return
    left_spec, right_spec = left_actual.get("spec"), right_actual.get("spec")
    try:
        expected = build_compare(facts, lo, hi, left_spec, right_spec)
    except AuditInputError as exc:
        _add_diff(diffs, "compare.spec", "valid leftSpec/rightSpec", str(exc))
        return
    if "from" in actual and actual["from"] != lo:
        _add_diff(diffs, "compare.from", lo, actual["from"])
    if "to" in actual and actual["to"] != hi:
        _add_diff(diffs, "compare.to", hi, actual["to"])
    compare_value({"n": expected["left"]["n"], "metrics": expected["left"]["metrics"]},
                  {"n": left_actual.get("n"), "metrics": left_actual.get("metrics")}, "compare.left", diffs)
    compare_value({"n": expected["right"]["n"], "metrics": expected["right"]["metrics"]},
                  {"n": right_actual.get("n"), "metrics": right_actual.get("metrics")}, "compare.right", diffs)
    compare_value(expected["rows"], actual.get("rows"), "compare.rows", diffs)
    actual_cmp = actual.get("comparability") if isinstance(actual.get("comparability"), dict) else {}
    flags = expected.pop("_flags")
    compare_value(expected["comparability"]["leftDistribution"], actual_cmp.get("leftDistribution"),
                  "compare.comparability.leftDistribution", diffs)
    compare_value(expected["comparability"]["rightDistribution"], actual_cmp.get("rightDistribution"),
                  "compare.comparability.rightDistribution", diffs)
    if actual_cmp.get("comparable") != expected["comparability"]["comparable"]:
        _add_diff(diffs, "compare.comparability.comparable", expected["comparability"]["comparable"],
                  actual_cmp.get("comparable"))
    warnings = actual_cmp.get("warnings") if isinstance(actual_cmp.get("warnings"), list) else []
    warning_text = " ".join(str(w) for w in warnings)
    if flags["smallSample"] and not ("小样本" in warning_text or "20" in warning_text or "small" in warning_text.lower()):
        _add_diff(diffs, "compare.comparability.warnings.smallSample", "small-sample warning", warnings)
    if flags["strata"] and not ("分层" in warning_text or "不可比" in warning_text or "stratif" in warning_text.lower()):
        _add_diff(diffs, "compare.comparability.warnings.strata", "stratified-comparability warning", warnings)
    if not flags["smallSample"] and not flags["strata"] and warnings:
        _add_diff(diffs, "compare.comparability.warnings", [], warnings)


def _page_items(pages):
    items = []
    for page in pages:
        if not isinstance(page, dict) or not isinstance(page.get("items"), list):
            raise AuditInputError("turns page must contain items[]")
        items.extend(page["items"])
    return items


def _audit_export(export_dir, raw_rows, recomputed_facts, diffs, manifest, expected_bundle, snapshot):
    facts = recomputed_facts
    fact_list = list(facts.values())
    overview = _read_json(Path(export_dir) / "overview.json", "overview.json")
    if not isinstance(overview, dict):
        raise AuditInputError("overview.json must be an object")
    try:
        lo = int(manifest["from"]) if "from" in manifest else int(overview["from"])
        hi = int(manifest["to"]) if "to" in manifest else int(overview["to"])
    except (KeyError, TypeError, ValueError):
        raise AuditInputError("overview.json/manifest.json need integer from and to")
    if hi <= lo:
        raise AuditInputError("window must satisfy to > from")
    if hi - lo > 7 * 86400000:
        raise AuditInputError("window exceeds 7 days")
    filters = manifest.get("filters") or {}
    if not isinstance(filters, dict):
        raise AuditInputError("manifest.filters must be an object")
    if "from" in manifest and int(manifest["from"]) != overview.get("from"):
        _add_diff(diffs, "overview.from", int(manifest["from"]), overview.get("from"))
    if "to" in manifest and int(manifest["to"]) != overview.get("to"):
        _add_diff(diffs, "overview.to", int(manifest["to"]), overview.get("to"))
    if "asOfMs" in manifest and overview.get("asOfMs") is not None and manifest["asOfMs"] != overview.get("asOfMs"):
        _add_diff(diffs, "overview.asOfMs", manifest["asOfMs"], overview.get("asOfMs"))
    if overview.get("metricVersion") not in (None, "v2"):
        _add_diff(diffs, "overview.metricVersion", "v2", overview.get("metricVersion"))

    window_facts = select_facts(fact_list, lo, hi, filters)
    agg = aggregate_facts(window_facts)
    compare_value(agg, overview, "overview", diffs)

    # Completeness is stored outside turn facts; compare only when the health
    # table exists (export/test databases may omit optional health rows).
    # Filled in by the caller through the context hook below.
    health_hook = manifest.get("_health_expected")
    if isinstance(health_hook, dict):
        compare_value(health_hook, overview.get("completeness"), "overview.completeness", diffs)

    if overview.get("comparison") is not None:
        length = hi - lo
        prev_lo = lo - length
        prev_facts = select_facts(fact_list, prev_lo, lo, filters)
        prev_agg = aggregate_facts(prev_facts)
        cur_rate = agg["abnormalRate"]
        prev_rate = prev_agg["abnormalRate"]
        expected_cmp = {
            "previousTotalTurns": prev_agg["totalTurns"],
            "previousAbnormalTurns": prev_agg["abnormalTurns"],
            "previousAbnormalRate": prev_rate,
            "abnormalRateDelta": (cur_rate - prev_rate) if cur_rate is not None and prev_rate is not None else None,
            "currentTtfrP95Ms": agg["latency"]["ttfr"]["p95Ms"],
            "previousTtfrP95Ms": prev_agg["latency"]["ttfr"]["p95Ms"],
            "currentTtfaP95Ms": agg["latency"]["ttfa"]["p95Ms"],
            "previousTtfaP95Ms": prev_agg["latency"]["ttfa"]["p95Ms"],
        }
        compare_value(expected_cmp, overview["comparison"], "overview.comparison", diffs)

    # Trends.
    trends = _read_json(Path(export_dir) / "trends.json", "trends.json")
    if not isinstance(trends, dict):
        raise AuditInputError("trends.json must be an object")
    granularity = trends.get("granularity", "5m")
    expected_trends = build_trends(fact_list, lo, hi, filters, granularity)
    _compare_trends(trends, expected_trends, diffs)

    # Turns pages and cursor invariants.
    pages, _page_files = load_turns_pages(export_dir)
    items = _page_items(pages)
    expected_order = sorted(window_facts, key=lambda f: (f.get("startEpochMs") or 0, f.get("turnId") or ""), reverse=True)
    expected_ids = [f.get("turnId") for f in expected_order]
    actual_ids = [item.get("turnId") if isinstance(item, dict) else None for item in items]
    actual_counter = Counter(actual_ids)
    expected_set = set(expected_ids)
    duplicates = sorted(str(k) for k, v in actual_counter.items() if v > 1)
    missing = sorted(str(k) for k in expected_set - set(actual_ids))
    unexpected = sorted(str(k) for k in set(actual_ids) - expected_set if k is not None)
    if duplicates:
        _add_diff(diffs, "turns.pages.duplicateTurnIds", [], duplicates)
    if missing:
        _add_diff(diffs, "turns.pages.missingTurnIds", [], missing)
    if unexpected:
        _add_diff(diffs, "turns.pages.unexpectedTurnIds", [], unexpected)
    if actual_ids != expected_ids:
        _add_diff(diffs, "turns.pages.order", expected_ids, actual_ids)
    for index, page in enumerate(pages):
        prefix = "turns.pages[%d]" % index
        if page.get("_items_only"):
            continue
        if "total" in page and page.get("total") != len(expected_ids):
            _add_diff(diffs, prefix + ".total", len(expected_ids), page.get("total"))
        next_cursor = page.get("nextCursor")
        if index < len(pages) - 1 and not next_cursor:
            _add_diff(diffs, prefix + ".nextCursor", "non-null cursor for next page", next_cursor)
        if index == len(pages) - 1 and next_cursor:
            _add_diff(diffs, prefix + ".nextCursor", None, next_cursor)
        if index > 0:
            prev_cursor = pages[index - 1].get("nextCursor")
            if prev_cursor and page.get("cursor") is not None and page.get("cursor") != prev_cursor:
                _add_diff(diffs, prefix + ".cursor", prev_cursor, page.get("cursor"))
        if index > 0 and not page.get("items") and expected_ids:
            _add_diff(diffs, prefix + ".items", "non-empty page before end", [])
    by_id = {f.get("turnId"): f for f in expected_order}
    for index, item in enumerate(items):
        if not isinstance(item, dict):
            continue
        turn_id = item.get("turnId")
        if turn_id in by_id:
            _compare_fact(by_id[turn_id], item, "turns.items." + str(turn_id), diffs)

    # Optional turn detail files.
    detail_dir = Path(export_dir) / "turns"
    if detail_dir.is_dir():
        for path in sorted(detail_dir.glob("*.json"), key=_natural_key):
            detail = _read_json(path, "turn detail")
            if not isinstance(detail, dict):
                raise AuditInputError("turn detail must be an object: %s" % path)
            fact = detail.get("fact") if isinstance(detail.get("fact"), dict) else detail
            turn_id = _first_nonblank(fact.get("turnId"), path.stem)
            recomputed = facts.get(turn_id)
            if recomputed is None:
                _add_diff(diffs, "turns.detail." + turn_id, "known turn", "<missing>")
                continue
            _compare_fact(recomputed, fact, "turns.detail." + turn_id + ".fact", diffs)
            events_actual = detail.get("events") if isinstance(detail.get("events"), list) else []
            if events_actual:
                expected_events = _api_events_for_turn(raw_rows, turn_id)
                if len(events_actual) != len(expected_events):
                    _add_diff(diffs, "turns.detail." + turn_id + ".events.length", len(expected_events), len(events_actual))
                else:
                    for event_index, (expected_event, actual_event) in enumerate(zip(expected_events, events_actual)):
                        if not isinstance(actual_event, dict):
                            _add_diff(diffs, "turns.detail.%s.events[%d]" % (turn_id, event_index),
                                      expected_event, actual_event)
                            continue
                        expected_compare = dict(expected_event)
                        if expected_event.get("payload") == "[unparseable]":
                            # The API representation of malformed payload_json may
                            # be a placeholder or sanitized object; never demand a
                            # specific placeholder.
                            expected_compare.pop("payload", None)
                        compare_value(expected_compare, actual_event,
                                      "turns.detail.%s.events[%d]" % (turn_id, event_index), diffs)

    # Navigation.
    navigation = _read_json(Path(export_dir) / "navigation.json", "navigation.json")
    if not isinstance(navigation, dict):
        raise AuditInputError("navigation.json must be an object")
    nav_expected = build_navigation(raw_rows, lo, hi, filters)
    _compare_navigation(navigation, nav_expected, diffs)

    # Compare.
    compare_actual = _read_json(Path(export_dir) / "compare.json", "compare.json")
    if not isinstance(compare_actual, dict):
        raise AuditInputError("compare.json must be an object")
    _compare_compare(compare_actual, fact_list, lo, hi, diffs)

    return {"from": lo, "to": hi, "filters": filters, "windowTurns": len(window_facts),
            "pages": len(pages), "pageItems": len(items)}


def _api_events_for_turn(raw_rows, turn_id):
    events = []
    for raw in dedupe_events([_as_row_dict(r) for r in raw_rows if _text(_as_row_dict(r).get("turn_id")) == turn_id]):
        row = _as_row_dict(raw)
        payload, bad = parse_payload_json(row.get("payload_json"))
        events.append({
            "id": _num(row.get("id")), "eventUid": _text(row.get("event_uid")),
            "turnId": _text(row.get("turn_id")) or None, "sessionId": _text(row.get("session_id")),
            "deviceId": _text(row.get("device_id")), "spanId": row.get("span_id"),
            "parentSpanId": row.get("parent_span_id"), "emitter": _text(row.get("emitter")),
            "stage": _text(row.get("stage")), "phase": _text(row.get("phase")),
            "eventEpochMs": _num(row.get("event_epoch_ms")),
            "deviceMonoMs": _num(row.get("device_mono_ms")),
            "durationMs": _num(row.get("duration_ms")), "level": _text(row.get("level")),
            "result": row.get("result"), "reason": row.get("reason"), "domain": row.get("domain"),
            "operationId": row.get("operation_id"),
            "payload": "[unparseable]" if bad else payload,
            "receivedMs": _num(row.get("received_ms")),
        })
    events.sort(key=lambda e: (e["deviceMonoMs"] is None, e["deviceMonoMs"] if e["deviceMonoMs"] is not None else 0,
                               e["eventEpochMs"] if e["eventEpochMs"] is not None else 0, e["id"] if e["id"] is not None else 0))
    return events


def _check_expected_facts(expected_bundle, facts, raw_rows, stored_facts, diffs):
    uid_counts = Counter(_text(_as_row_dict(row).get("event_uid")) for row in raw_rows)
    for turn_id, expected in (expected_bundle.get("turns") or {}).items():
        if turn_id not in facts:
            _add_diff(diffs, "expected." + turn_id, "turn fact", "<missing>")
            continue
        fact = facts[turn_id]
        for key, value in expected.items():
            path = "expected.%s.%s" % (turn_id, key)
            if key in ("eventCount", "rawEventCount", "eventUidCount"):
                actual = uid_counts.get(turn_id, 0)
                # eventCount in a golden fixture means raw rows for that turn;
                # UID count is the same under event_uid uniqueness.
                actual = sum(1 for raw in raw_rows
                             if _text(_as_row_dict(raw).get("turn_id")) == turn_id)
                if value != actual:
                    _add_diff(diffs, path, value, actual)
            elif key == "eventUids":
                actual = sorted(_text(_as_row_dict(raw).get("event_uid")) for raw in raw_rows
                                if _text(_as_row_dict(raw).get("turn_id")) == turn_id)
                compare_value(sorted(value), actual, path, diffs)
            elif key in ("revision", "createdMs", "updatedMs"):
                stored = camel_from_db_row(stored_facts.get(turn_id, {}))
                if stored.get(key) != value:
                    _add_diff(diffs, path, value, stored.get(key))
            elif key in fact:
                compare_value(value, fact[key], path, diffs)
            elif not key.startswith("_"):
                _add_diff(diffs, path, value, "<not a recomputable fact field>")
    aggregate = expected_bundle.get("aggregate")
    if isinstance(aggregate, dict):
        compare_value(aggregate, aggregate_facts(facts.values()), "expected.aggregate", diffs)


def audit(db_path, export_dir, expected_path=None, snapshot_path=None):
    """Run the audit and return a JSON-serializable result (never raises for differences)."""
    diffs = []
    export_dir = Path(export_dir)
    if not export_dir.is_dir():
        raise AuditInputError("export directory not found: %s" % export_dir)
    manifest = _load_manifest(export_dir)
    expected_bundle = None
    expected_source = expected_path or manifest.get("expected")
    if expected_source:
        if isinstance(expected_source, str) and not Path(expected_source).is_absolute() and not Path(expected_source).exists():
            candidate = export_dir / expected_source
            expected_source = candidate if candidate.exists() else expected_source
        expected_bundle = _load_expected(expected_source)
    snapshot = _load_snapshot(export_dir, manifest, expected_bundle, snapshot_path)

    conn = _open_readonly(db_path)
    try:
        if not _table_exists(conn, "v2_raw_events"):
            raise AuditInputError("database has no v2_raw_events table")
        if not _table_exists(conn, "v2_turn_facts"):
            raise AuditInputError("database has no v2_turn_facts table")
        if not _table_exists(conn, "v2_metric_rollups_5m"):
            raise AuditInputError("database has no v2_metric_rollups_5m table")
        try:
            raw_rows = [dict(row) for row in conn.execute("SELECT * FROM v2_raw_events").fetchall()]
        except sqlite3.Error as exc:
            raise AuditInputError("cannot read v2_raw_events: %s" % exc)
        raw_rows.sort(key=_canonical_key)
        db_raw_count = conn.execute("SELECT COUNT(*) FROM v2_raw_events").fetchone()[0]
        db_distinct_uids = conn.execute("SELECT COUNT(DISTINCT event_uid) FROM v2_raw_events").fetchone()[0]
        duplicate_uid_groups = conn.execute(
            "SELECT event_uid, COUNT(*) AS c FROM v2_raw_events GROUP BY event_uid HAVING c > 1").fetchall()
        if duplicate_uid_groups:
            _add_diff(diffs, "db.duplicateEventUidRows", [], [
                {"eventUid": row[0], "rows": row[1]} for row in duplicate_uid_groups[:20]])
        stored_facts = _facts_from_db(conn)
        rollups_db = _rollups_from_db(conn)
        facts = reduce_all_facts(raw_rows)

        # Stored fact materialization must match independent raw reduction.
        for turn_id in sorted(set(facts) | set(stored_facts)):
            if turn_id not in stored_facts:
                _add_diff(diffs, "v2_turn_facts." + turn_id, "stored fact", "<missing>")
            elif turn_id not in facts:
                _add_diff(diffs, "v2_turn_facts." + turn_id, "<no turn>", "unexpected stored fact")
            else:
                stored_camel = camel_from_db_row(stored_facts[turn_id])
                compare_value(derived_subset(facts[turn_id]), stored_camel,
                              "v2_turn_facts." + turn_id, diffs)
        recomputed_rollups = compute_rollups(facts.values())
        # Materialization totals (SUM rollups == COUNT facts) independent of raw.
        fact_count = len(stored_facts)
        rollup_total = sum(int(row.get("total_turns") or 0) for row in rollups_db.values())
        if fact_count != rollup_total:
            _add_diff(diffs, "rollups.total_turns.sum_vs_turn_facts.count", fact_count, rollup_total)
        if len(facts) != fact_count:
            _add_diff(diffs, "raw.reducedTurnCount_vs_turn_facts.count", len(facts), fact_count)
        if len(recomputed_rollups) != len(rollups_db):
            _add_diff(diffs, "rollups.rowCount", len(recomputed_rollups), len(rollups_db))
        for key in sorted(set(recomputed_rollups) | set(rollups_db), key=lambda k: tuple(str(part) for part in k)):
            expected_row = recomputed_rollups.get(key)
            actual_row = rollups_db.get(key)
            label = "rollups[" + ",".join(str(part) for part in key) + "]"
            if expected_row is None:
                _add_diff(diffs, label, "<no bucket>", {k: actual_row.get(k) for k in ROLLUP_VALUE_COLUMNS if actual_row})
                continue
            if actual_row is None:
                _add_diff(diffs, label, expected_row, "<missing bucket>")
                continue
            for column in ROLLUP_VALUE_COLUMNS:
                expected_value = expected_row.get(column)
                actual_value = actual_row.get(column)
                if expected_value != actual_value:
                    _add_diff(diffs, label + "." + column, expected_value, actual_value)

        # Optional snapshot (manifest / snapshot.json / --snapshot / --expected).
        if snapshot is not None:
            diffs.extend(check_snapshot(snapshot, raw_rows, facts, stored_facts, rollups_db,
                                        db_raw_count, db_distinct_uids))
        # Expected facts before export comparison (same result, clearer order).
        if expected_bundle is not None:
            _check_expected_facts(expected_bundle, facts, raw_rows, stored_facts, diffs)

        # Overview completeness requires DB access; compute and stash it for
        # the export comparison without altering manifest on disk.
        try:
            overview = _read_json(export_dir / "overview.json", "overview.json")
            manifest_for_export = dict(manifest)
            if isinstance(overview, dict) and "from" in overview and "to" in overview:
                lo0 = int(manifest.get("from", overview["from"]))
                hi0 = int(manifest.get("to", overview["to"]))
                filters0 = manifest.get("filters") or {}
                if isinstance(filters0, dict) and hi0 > lo0:
                    window0 = select_facts(list(facts.values()), lo0, hi0, filters0)
                    health_expected = _completeness(conn, window0, lo0, hi0, filters0)
                    if health_expected is not None:
                        manifest_for_export["_health_expected"] = health_expected
        except (AuditInputError, ValueError, TypeError, sqlite3.Error):
            manifest_for_export = manifest
        export_info = _audit_export(export_dir, raw_rows, facts, diffs, manifest_for_export,
                                    expected_bundle, snapshot)
    finally:
        conn.close()

    capped = diffs[:250]
    result = {
        "ok": not diffs,
        "db": str(Path(db_path)),
        "export": str(export_dir),
        "rawEventRows": db_raw_count,
        "distinctEventUids": db_distinct_uids,
        "turnCount": len(facts),
        "storedTurnFactRows": len(stored_facts),
        "rollupTotalTurns": rollup_total,
        "exportWindow": {"from": export_info["from"], "to": export_info["to"],
                         "filters": export_info["filters"], "turns": export_info["windowTurns"],
                         "pages": export_info["pages"], "pageItems": export_info["pageItems"]},
        "differenceCount": len(diffs),
        "differences": capped,
    }
    if len(diffs) > len(capped):
        result["differencesTruncated"] = len(diffs) - len(capped)
    if expected_bundle is not None:
        result["expectedTurnsChecked"] = len(expected_bundle.get("turns") or {})
    if snapshot is not None:
        result["snapshotChecked"] = True
    return result


def main(argv=None):
    parser = argparse.ArgumentParser(description="Independent read-only Telemetry 2.0 golden audit")
    parser.add_argument("--db", required=True, type=Path, help="consistent SQLite backup (opened read-only)")
    parser.add_argument("--export", required=True, type=Path, help="directory with exported API responses")
    parser.add_argument("--expected", type=Path, default=None, help="optional expected facts (e.g. g2.json)")
    parser.add_argument("--snapshot", type=Path, default=None, help="optional expected snapshot/replay invariants")
    parser.add_argument("--pretty", action="store_true", help="pretty-print the JSON summary")
    args = parser.parse_args(argv)
    try:
        result = audit(args.db, args.export, args.expected, args.snapshot)
        code = 0 if result["ok"] else 1
    except (AuditInputError, OSError, ValueError, KeyError, TypeError, sqlite3.Error) as exc:
        result = {"ok": False, "inputErrors": ["%s: %s" % (type(exc).__name__, exc)]}
        code = 2
    print(json.dumps(result, ensure_ascii=True, indent=2 if args.pretty else None, default=str))
    return code


if __name__ == "__main__":
    sys.exit(main())
