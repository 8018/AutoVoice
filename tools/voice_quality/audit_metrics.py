"""Derived statistics, rollups and cross-slice comparison."""
from __future__ import annotations
import math
from collections import Counter, defaultdict

from audit_facts import (
    APP_FLAVORS, AuditInputError, BARGE_IN_TYPES, BOOL_FACT_KEYS, CACHE_STATES, CLOUD_ROUTES,
    DOMAINS, ENTRY_TYPES, FACT_COLUMNS, FACT_DB, FILTER_FIELDS, FINAL_ROUTES, LATENCY_KEYS,
    NAV_OPERATIONS, NAV_OUTCOMES, NAV_SUCCESS, ROLLUP_VALUE_COLUMNS, _MISSING, _as_row_dict,
    _first_nonblank, _flag, _num, _text, dedupe_events, parse_payload_json
)

def quantile(values, percentile):
    ordered = sorted(value for value in values if value is not None)
    if not ordered:
        return None
    index = max(0, math.ceil(percentile * len(ordered) / 100.0) - 1)
    return ordered[min(index, len(ordered) - 1)]


def _latency_stat(facts, key, invalid_count=False, latency_state_guard=True):
    if latency_state_guard:
        values = [f.get(key) for f in facts
                  if f.get("latencyState") != "invalid" and f.get(key) is not None]
    else:
        values = [f.get(key) for f in facts if f.get(key) is not None]
    result = {
        "count": len(values), "p50Ms": quantile(values, 50),
        "p95Ms": quantile(values, 95), "p99Ms": quantile(values, 99),
    }
    if invalid_count:
        result["invalidCount"] = sum(1 for f in facts if f.get("latencyState") == "invalid")
    return result


def aggregate_facts(facts):
    """Compute the overview metric subset from already-filtered/faceted facts."""
    facts = list(facts)
    total = len(facts)
    abnormal = sum(1 for f in facts if f.get("primaryFailure") != "none")

    def count(key, values):
        return {value: sum(1 for f in facts if f.get(key) == value) for value in values}

    routes = count("finalRoute", FINAL_ROUTES)
    cloud_routes = count("cloudRoute", CLOUD_ROUTES)
    cache = count("ttsCacheState", CACHE_STATES)
    cache_den = cache["hit"] + cache["miss"]
    cache["hitRate"] = (cache["hit"] / cache_den) if cache_den else None
    entry_types = count("entryType", ENTRY_TYPES)
    flavors = count("appFlavor", APP_FLAVORS)
    barge_in = count("bargeInType", BARGE_IN_TYPES)

    domain_values = set(DOMAINS)
    domain_values.update(f.get("domain") for f in facts if f.get("domain") is not None)
    domains = {}
    for domain in list(DOMAINS) + sorted(domain_values - set(DOMAINS)):
        subset = [f for f in facts if f.get("domain") == domain]
        if not subset:
            continue
        domain_abnormal = sum(1 for f in subset if f.get("primaryFailure") != "none")
        domains[domain] = {
            "total": len(subset), "abnormal": domain_abnormal,
            "successRate": ((len(subset) - domain_abnormal) / len(subset)) if subset else None,
            "ttfrP95Ms": quantile([
                f.get("ttfrMs") for f in subset
                if f.get("latencyState") != "invalid" and f.get("ttfrMs") is not None], 95),
            "ttfaP95Ms": quantile([
                f.get("ttfaMs") for f in subset
                if f.get("latencyState") != "invalid" and f.get("ttfaMs") is not None], 95),
        }

    clock = [f.get("clockSkewMs") for f in facts if f.get("clockSkewMs") is not None]
    latency = {}
    for short, key in LATENCY_KEYS:
        latency[short] = _latency_stat(facts, key, invalid_count=short in ("ttfr", "ttfa"))

    return {
        "totalTurns": total,
        "abnormalTurns": abnormal,
        "abnormalRate": (abnormal / total) if total else None,
        "missingTerminalTurns": sum(1 for f in facts if f.get("endEpochMs") is None),
        "failureBreakdown": {
            "arbiter": sum(1 for f in facts if f.get("primaryFailure") == "arbiter"),
            "execution": sum(1 for f in facts if f.get("primaryFailure") == "execution"),
            "playback": sum(1 for f in facts if f.get("primaryFailure") == "playback"),
            "timeout": sum(1 for f in facts if f.get("primaryFailure") == "timeout"),
        },
        "latency": latency,
        "routes": routes,
        "cloudRoutes": cloud_routes,
        "cache": cache,
        "bargeIn": barge_in,
        "entryTypes": entry_types,
        "flavors": flavors,
        "domains": domains,
        "dataQuality": {
            "missingEndTurns": sum(1 for f in facts if f.get("endEpochMs") is None),
            "badPayloadTurns": sum(1 for f in facts if f.get("hasBadPayload")),
            "lateEventTurns": sum(1 for f in facts if f.get("hasLateEvent")),
            "clockSkewP50Ms": quantile(clock, 50),
            "clockSkewP95Ms": quantile(clock, 95),
        },
    }


def fact_matches(fact, filters):
    for name, value in (filters or {}).items():
        if value is None or value == "":
            continue
        if name in FILTER_FIELDS:
            key = FILTER_FIELDS[name]
        elif name in FACT_DB:
            key = name
        else:
            continue
        if fact.get(key) != value:
            return False
    return True


def select_facts(facts, lo, hi, filters=None):
    out = []
    for fact in facts:
        start = fact.get("startEpochMs")
        if start is None or not (lo <= start < hi):
            continue
        if fact_matches(fact, filters):
            out.append(fact)
    return out


def build_trends(facts, lo, hi, filters=None, granularity="5m"):
    unit = {"5m": 300000, "1h": 3600000, "1d": 86400000}.get(granularity)
    if unit is None:
        raise AuditInputError("unsupported trends granularity: %r" % (granularity,))
    selected = select_facts(facts, lo, hi, filters)
    grouped = defaultdict(list)
    for fact in selected:
        bucket = (fact["startEpochMs"] // unit) * unit
        grouped[bucket].append(fact)
    buckets = []
    for bucket in sorted(grouped):
        subset = grouped[bucket]
        total = len(subset)
        abnormal = sum(1 for f in subset if f.get("primaryFailure") != "none")
        ttfr = [f.get("ttfrMs") for f in subset
                if f.get("latencyState") != "invalid" and f.get("ttfrMs") is not None]
        ttfa = [f.get("ttfaMs") for f in subset
                if f.get("latencyState") != "invalid" and f.get("ttfaMs") is not None]
        buckets.append({
            "bucketStartMs": bucket, "totalTurns": total, "abnormalTurns": abnormal,
            "abnormalRate": (abnormal / total) if total else None,
            "ttfrCount": len(ttfr), "ttfrP50Ms": quantile(ttfr, 50), "ttfrP95Ms": quantile(ttfr, 95),
            "ttfaCount": len(ttfa), "ttfaP50Ms": quantile(ttfa, 50), "ttfaP95Ms": quantile(ttfa, 95),
            "failArbiter": sum(1 for f in subset if f.get("primaryFailure") == "arbiter"),
            "failExecution": sum(1 for f in subset if f.get("primaryFailure") == "execution"),
            "failPlayback": sum(1 for f in subset if f.get("primaryFailure") == "playback"),
            "failTimeout": sum(1 for f in subset if f.get("primaryFailure") == "timeout"),
            "routeCloudWon": sum(1 for f in subset if f.get("finalRoute") == "cloud_won"),
            "routeLocalPriority": sum(1 for f in subset if f.get("finalRoute") == "local_priority"),
            "routeFallback": sum(1 for f in subset if f.get("finalRoute") in ("local_fallback_timeout", "local_fallback_offline")),
            "missingEnd": sum(1 for f in subset if f.get("endEpochMs") is None),
            "lateEventTurns": sum(1 for f in subset if f.get("hasLateEvent")),
            "badPayloadTurns": sum(1 for f in subset if f.get("hasBadPayload")),
        })
    return {"from": lo, "to": hi, "granularity": granularity, "buckets": buckets}


def _rollup_key(fact):
    return (
        fact.get("bucket5m"), fact.get("deviceId", ""), fact.get("appFlavor", "unknown"),
        fact.get("appVersion", ""), fact.get("entryType", "unknown"), fact.get("domain", "unknown"),
    )


def compute_rollups(facts):
    """Recompute every v2_metric_rollups_5m counter and latency sum from facts."""
    out = {}
    for fact in facts:
        key = _rollup_key(fact)
        row = out.get(key)
        if row is None:
            row = {column: 0 for column in ROLLUP_VALUE_COLUMNS}
            out[key] = row
        row["total_turns"] += 1
        row["abnormal_turns"] += int(fact.get("primaryFailure") != "none")
        row["fail_arbiter"] += int(fact.get("arbiterState") == "failed")
        row["fail_execution"] += int(fact.get("executionState") == "failed")
        row["fail_playback"] += int(fact.get("playbackState") == "failed")
        row["fail_timeout"] += int(fact.get("primaryFailure") == "timeout")
        row["route_cloud_won"] += int(fact.get("finalRoute") == "cloud_won")
        row["route_local_prio"] += int(fact.get("finalRoute") == "local_priority")
        row["route_fallback"] += int(fact.get("finalRoute") in ("local_fallback_timeout", "local_fallback_offline"))
        row["tts_cache_hit"] += int(fact.get("ttsCacheState") == "hit")
        row["tts_cache_miss"] += int(fact.get("ttsCacheState") == "miss")
        row["missing_end"] += int(fact.get("endEpochMs") is None)
        row["late_event_turns"] += int(bool(fact.get("hasLateEvent")))
        row["bad_payload_turns"] += int(bool(fact.get("hasBadPayload")))
        for prefix, key_name in (("ttfr", "ttfrMs"), ("ttfa", "ttfaMs")):
            value = fact.get(key_name)
            if fact.get("latencyState") != "invalid" and value is not None:
                row[prefix + "_sum_ms"] += value
                row[prefix + "_valid_count"] += 1
    return out


def camel_from_db_row(row):
    """Convert a v2_turn_facts SQLite row into camelCase fact fields."""
    out = {}
    row = _as_row_dict(row)
    for camel, column in FACT_COLUMNS:
        if column not in row:
            continue
        value = row[column]
        if camel in BOOL_FACT_KEYS:
            value = bool(value)
        out[camel] = value
    for camel, column in (("revision", "revision"), ("createdMs", "created_ms"),
                          ("updatedMs", "updated_ms"), ("asrCloud", "asr_cloud"),
                          ("asrLocal", "asr_local"), ("audioPath", "audio_path")):
        if column in row:
            out[camel] = row[column]
    if "turnId" not in out and "turn_id" in row:
        out["turnId"] = row["turn_id"]
    return out


def derived_subset(fact):
    """The recomputable TurnSummary fields (excludes revision/time/asr/audio)."""
    return {camel: fact.get(camel) for camel, _column in FACT_COLUMNS}


def _numeric_equal(expected, actual, tolerance=0.0001):
    if isinstance(expected, bool) or isinstance(actual, bool):
        return expected is actual or expected == actual
    if expected is None or actual is None:
        return expected is actual
    if isinstance(expected, (int, float)) and isinstance(actual, (int, float)):
        if isinstance(expected, int) and isinstance(actual, int):
            return expected == actual
        return abs(float(expected) - float(actual)) <= tolerance
    return expected == actual


def _add_diff(diffs, where, expected, actual):
    if actual is _MISSING:
        actual = "<missing>"
    diffs.append({"where": where, "expected": expected, "actual": actual})


def compare_value(expected, actual, path, diffs, tolerance=0.0001):
    """Compare an expected subset against an actual API value.

    Extra actual keys are allowed (API adds metadata).  Floats (rates) are
    compared with a 1e-4 tolerance, covering the API's 4-decimal rounding.
    """
    if actual is _MISSING:
        _add_diff(diffs, path, expected, actual)
        return
    if isinstance(expected, dict):
        if not isinstance(actual, dict):
            _add_diff(diffs, path, expected, actual)
            return
        for key, value in expected.items():
            child = path + "." + str(key) if path else str(key)
            if key not in actual:
                _add_diff(diffs, child, value, _MISSING)
            else:
                compare_value(value, actual[key], child, diffs, tolerance)
        return
    if isinstance(expected, list):
        if not isinstance(actual, list):
            _add_diff(diffs, path, expected, actual)
            return
        if len(expected) != len(actual):
            _add_diff(diffs, path + ".length", len(expected), len(actual))
        for index, value in enumerate(expected):
            if index >= len(actual):
                _add_diff(diffs, "%s[%d]" % (path, index), value, _MISSING)
            else:
                compare_value(value, actual[index], "%s[%d]" % (path, index), diffs, tolerance)
        return
    if isinstance(expected, (int, float)) and not isinstance(expected, bool):
        if not isinstance(actual, (int, float)) or isinstance(actual, bool) or not _numeric_equal(expected, actual, tolerance):
            _add_diff(diffs, path, expected, actual)
        return
    if expected != actual:
        _add_diff(diffs, path, expected, actual)


# ---------------------------------------------------------------------------
# Independent navigation / compare recomputation from raw events
# ---------------------------------------------------------------------------

def _normalize_flavor(value):
    lowered = _text(value).lower()
    return lowered if lowered in APP_FLAVORS else "unknown"


def _raw_rate_limited(row, payload):
    """The contract §5 rate-limit signal, checked on an event and its payload."""
    result = _text(row.get("result")).lower()
    reason = (_text(row.get("reason")) + " " + _text(payload.get("reason"))).lower()
    payload_result = _text(payload.get("result")).lower()
    payload_outcome = _text(payload.get("outcome")).lower()
    if _flag(payload.get("rateLimited")) or _flag(payload.get("rate_limited")):
        return True
    if "rate_limit" in result or "qps" in result or "rate_limit" in reason or "qps" in reason:
        return True
    if "rate_limit" in payload_result or "qps" in payload_result:
        return True
    if "rate_limit" in payload_outcome or "qps" in payload_outcome:
        return True
    return False


def navigation_operations_from_raw(raw_rows):
    """Derive v2_domain_operations-equivalent navigation rows from raw events."""
    ops = []
    seen = set()
    prepared_raw = []
    for raw in dedupe_events(raw_rows):
        row = _as_row_dict(raw)
        payload, _bad = parse_payload_json(row.get("payload_json"))
        prepared_raw.append((row, payload))
        if _text(row.get("stage")) != "navigation_operation":
            continue
        operation_uid = _first_nonblank(payload.get("operationUid"), payload.get("operation_uid"), row.get("event_uid"))
        if not operation_uid or operation_uid in seen:
            continue
        seen.add(operation_uid)
        operation_name = _first_nonblank(payload.get("operationName"), payload.get("operation"),
                                         payload.get("operation_name"), row.get("operation_id")) or "unknown"
        outcome = _first_nonblank(payload.get("result"), payload.get("outcome"), row.get("result")) or "unknown"
        duration = _num(payload.get("durationMs"))
        if duration is None:
            duration = _num(payload.get("duration_ms"))
        if duration is None:
            duration = _num(row.get("duration_ms"))
        finished = _num(payload.get("finishedEpochMs"))
        if finished is None:
            finished = _num(payload.get("finished_epoch_ms"))
        if finished is None:
            finished = _num(row.get("event_epoch_ms"))
        ops.append({
            "operationUid": operation_uid, "turnId": _text(row.get("turn_id")) or None,
            "deviceId": _text(row.get("device_id")), "appFlavor": _normalize_flavor(row.get("app_flavor")),
            "appVersion": _text(row.get("app_version")), "domain": "navigation",
            "operationName": operation_name, "outcome": outcome, "durationMs": duration,
            "finishedEpochMs": finished, "createdMs": _num(row.get("received_ms")),
            "_raw": (row, payload),
        })
    # Rate-limit lookup mirrors server-query: own raw row, linked eventUid /
    # payload operationUid, or same-turn navigation event for the same op name.
    for op in ops:
        own = op["_raw"]
        hit = _raw_rate_limited(own[0], own[1])
        if not hit:
            for row, payload in prepared_raw:
                if _text(row.get("event_uid")) == op["operationUid"]:
                    hit = True
                elif _first_nonblank(payload.get("operationUid"), payload.get("operation_uid")) == op["operationUid"]:
                    hit = True
                elif (_text(row.get("stage")) == "navigation_operation" and op["turnId"]
                      and _text(row.get("turn_id")) == op["turnId"]
                      and (_text(row.get("operation_id")) == op["operationName"]
                           or _first_nonblank(payload.get("operationName"), payload.get("operation_name")) == op["operationName"])):
                    hit = True
                if hit and _raw_rate_limited(row, payload):
                    break
                if hit and not _raw_rate_limited(row, payload):
                    # The matched linked row itself is not rate-limited; only
                    # the qualification test above matters. Reset and continue.
                    hit = False
        op["_rateLimited"] = hit
    return ops


def _handshake_class(payload):
    result = _text(payload.get("result")).lower()
    decision = _text(payload.get("decision")).lower()
    protocol = _text(payload.get("protocol")).lower()
    if result in ("declined", "rejected") or decision in ("declined", "rejected"):
        return "declined"
    if protocol == "navigation_proposal_v1":
        return "navigation_proposal_v1"
    if protocol == "legacy":
        return "legacy"
    if not protocol:
        if result == "navigation_proposal_v1":
            return "navigation_proposal_v1"
        if result == "legacy":
            return "legacy"
    return "legacy"


def build_navigation(raw_rows, lo, hi, filters=None):
    """Recompute contract §5 navigation response from v2_raw_events."""
    filters = filters or {}
    ops = navigation_operations_from_raw(raw_rows)

    def wanted(op):
        finished = op.get("finishedEpochMs")
        if finished is None or not (lo <= finished < hi):
            return False
        if filters.get("device") not in (None, "") and op.get("deviceId") != filters["device"]:
            return False
        if filters.get("flavor") not in (None, "") and op.get("appFlavor") != filters["flavor"]:
            return False
        if filters.get("version") not in (None, "") and op.get("appVersion") != filters["version"]:
            return False
        return True

    selected = [op for op in ops if wanted(op)]
    operations = []
    for operation_name in NAV_OPERATIONS:
        group = [op for op in selected if op.get("operationName") == operation_name]
        total = len(group)
        outcomes = {name: 0 for name in NAV_OUTCOMES}
        for op in group:
            outcome = _text(op.get("outcome"))
            if outcome in outcomes:
                outcomes[outcome] += 1
        success_like = sum(outcomes[name] for name in NAV_SUCCESS)
        durations = [op["durationMs"] for op in group if op.get("durationMs") is not None]
        non_success = [op for op in group if _text(op.get("outcome")) not in NAV_SUCCESS]
        non_success.sort(key=lambda op: (op.get("finishedEpochMs") or 0, op.get("operationUid") or ""), reverse=True)
        samples = [
            {"operationUid": op["operationUid"], "turnId": op.get("turnId"),
             "outcome": op.get("outcome"), "durationMs": op.get("durationMs"),
             "finishedEpochMs": op.get("finishedEpochMs")}
            for op in non_success[:20]
        ]
        sample_turns = []
        for sample in samples:
            if sample["turnId"] and sample["turnId"] not in sample_turns:
                sample_turns.append(sample["turnId"])
        operations.append({
            "operation": operation_name, "total": total,
            "successRate": (success_like / total) if total else None,
            "outcomes": outcomes, "failureCount": outcomes.get("failed", 0),
            "timeoutCount": outcomes.get("timeout", 0),
            "rateLimitedCount": sum(1 for op in group if op.get("_rateLimited")),
            "p50Ms": quantile(durations, 50), "p95Ms": quantile(durations, 95),
            "sampleTurnIds": sample_turns,
            "sampleOperationUids": [sample["operationUid"] for sample in samples],
            "samples": samples,
        })

    handshakes = {"navigation_proposal_v1": 0, "legacy": 0, "declined": 0}
    for raw in dedupe_events(raw_rows):
        row = _as_row_dict(raw)
        if _text(row.get("stage")) != "navigation_handshake":
            continue
        event_ms = _num(row.get("event_epoch_ms"))
        if event_ms is None or not (lo <= event_ms < hi):
            continue
        if filters.get("device") not in (None, "") and _text(row.get("device_id")) != filters["device"]:
            continue
        if filters.get("flavor") not in (None, "") and _normalize_flavor(row.get("app_flavor")) != filters["flavor"]:
            continue
        if filters.get("version") not in (None, "") and _text(row.get("app_version")) != filters["version"]:
            continue
        payload, _bad = parse_payload_json(row.get("payload_json"))
        handshakes[_handshake_class(payload)] += 1
    return {"from": lo, "to": hi, "operations": operations, "handshakes": handshakes}


def parse_slice_spec(spec):
    """Parse ``flavor:open`` / ``flavor=open`` into a fact filter mapping."""
    text = _text(spec)
    if ":" in text:
        key, value = text.split(":", 1)
    elif "=" in text:
        key, value = text.split("=", 1)
    else:
        raise AuditInputError("invalid compare slice spec: %r" % (spec,))
    key, value = key.strip(), value.strip()
    if key not in FILTER_FIELDS or not value:
        raise AuditInputError("invalid compare slice spec: %r" % (spec,))
    return {FILTER_FIELDS[key]: value}


def _side_metrics(subset):
    total = len(subset)
    abnormal = sum(1 for f in subset if f.get("primaryFailure") != "none")
    ttfr = [f.get("ttfrMs") for f in subset
            if f.get("latencyState") != "invalid" and f.get("ttfrMs") is not None]
    ttfa = [f.get("ttfaMs") for f in subset
            if f.get("latencyState") != "invalid" and f.get("ttfaMs") is not None]
    hit = sum(1 for f in subset if f.get("ttsCacheState") == "hit")
    miss = sum(1 for f in subset if f.get("ttsCacheState") == "miss")
    direct = sum(1 for f in subset if f.get("finalRoute") == "local_priority")
    return {
        "totalTurns": total, "abnormalTurns": abnormal,
        "abnormalRate": (abnormal / total) if total else None,
        "ttfrN": len(ttfr), "ttfrP50Ms": quantile(ttfr, 50), "ttfrP95Ms": quantile(ttfr, 95),
        "ttfaN": len(ttfa), "ttfaP50Ms": quantile(ttfa, 50), "ttfaP95Ms": quantile(ttfa, 95),
        "localDirectRate": (direct / total) if total else None,
        "cacheHitRate": (hit / (hit + miss)) if (hit + miss) else None,
    }, hit + miss


def _distribution(subset, key):
    counts = Counter(f.get(key) for f in subset)
    return {str(name): count for name, count in sorted(counts.items(), key=lambda item: str(item[0])) if name is not None}


def _strata_diff(left_facts, right_facts):
    """True when any entry/device category share differs by more than 20pp."""
    for key in ("entryType", "deviceId"):
        left_n, right_n = len(left_facts), len(right_facts)
        if not left_n or not right_n:
            continue
        names = {f.get(key) for f in left_facts} | {f.get(key) for f in right_facts}
        for name in names:
            left_share = sum(1 for f in left_facts if f.get(key) == name) / left_n
            right_share = sum(1 for f in right_facts if f.get(key) == name) / right_n
            if abs(left_share - right_share) > 0.20 + 1e-12:
                return True
    return False


def build_compare(facts, lo, hi, left_spec, right_spec):
    """Recompute contract §6 compare response from reduced facts."""
    left_filter = parse_slice_spec(left_spec)
    right_filter = parse_slice_spec(right_spec)
    left_facts = [f for f in select_facts(facts, lo, hi, None) if fact_matches(f, left_filter)]
    right_facts = [f for f in select_facts(facts, lo, hi, None) if fact_matches(f, right_filter)]
    left_metrics, left_cache_den = _side_metrics(left_facts)
    right_metrics, right_cache_den = _side_metrics(right_facts)

    def row(key, label, denominator):
        left_value, right_value = left_metrics[key], right_metrics[key]
        delta = None
        if left_value is not None and right_value is not None:
            delta = left_value - right_value
        return {"key": key, "label": label, "left": left_value, "right": right_value,
                "delta": delta, "leftN": denominator(left_metrics, left_cache_den),
                "rightN": denominator(right_metrics, right_cache_den)}

    rows = [
        row("abnormalRate", "明确异常率", lambda m, cache_den: m["totalTurns"]),
        row("ttfrP50Ms", "首反馈 P50", lambda m, cache_den: m["ttfrN"]),
        row("ttfrP95Ms", "首反馈 P95", lambda m, cache_den: m["ttfrN"]),
        row("ttfaP50Ms", "首音 P50", lambda m, cache_den: m["ttfaN"]),
        row("ttfaP95Ms", "首音 P95", lambda m, cache_den: m["ttfaN"]),
        row("localDirectRate", "本地直出率", lambda m, cache_den: m["totalTurns"]),
        row("cacheHitRate", "缓存命中率", lambda m, cache_den: cache_den),
    ]
    small_sample = len(left_facts) < 20 or len(right_facts) < 20
    strata = _strata_diff(left_facts, right_facts)
    warnings = []
    if small_sample:
        warnings.append("小样本（n<20），仅供描述性参考")
    if strata:
        warnings.append("样本分层不可比，仅供描述性参考")
    return {
        "from": lo, "to": hi,
        "left": {"spec": left_spec, "n": len(left_facts), "metrics": left_metrics},
        "right": {"spec": right_spec, "n": len(right_facts), "metrics": right_metrics},
        "rows": rows,
        "comparability": {
            "comparable": not (small_sample or strata), "warnings": warnings,
            "leftDistribution": {"entry": _distribution(left_facts, "entryType"),
                                 "device": _distribution(left_facts, "deviceId")},
            "rightDistribution": {"entry": _distribution(right_facts, "entryType"),
                                  "device": _distribution(right_facts, "deviceId")},
        },
        "_flags": {"smallSample": small_sample, "strata": strata},
    }
