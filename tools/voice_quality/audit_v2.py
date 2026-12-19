"""Independent, read-only Telemetry 2.0 audit (Python standard library only).

This module deliberately does not import server or client code.  It reads a
consistent SQLite backup, reduces v2_raw_events by the contract in
docs/telemetry-v2/04-implementation-contract.md, and compares the result with
an exported API snapshot.  It never writes to the database (URI mode=ro).
"""
from __future__ import annotations

import argparse
import json
import math
import re
import sqlite3
import sys
from collections import Counter, defaultdict
from pathlib import Path


SCHEMA_VERSION = 2
ENTRY_TYPES = ("wake", "button", "followup", "text", "realtime", "unknown")
APP_FLAVORS = ("open", "iflytek", "unknown")
DOMAINS = ("vehicle", "navigation", "travel_guide", "news", "skill", "realtime", "safety", "unknown")
FINAL_ROUTES = ("cloud_won", "local_priority", "local_fallback_timeout", "local_fallback_offline", "both_failed", "absent")
CLOUD_ROUTES = ("llm", "nlu-traditional", "skill", "safety", "multiple", "other", "absent")
CACHE_STATES = ("hit", "miss", "mixed", "absent")
BARGE_IN_TYPES = ("none", "user_barge_in", "system_preempted")
PRIMARY_FAILURES = ("arbiter", "execution", "playback", "timeout", "none")

# (API / TurnSummary key, v2_turn_facts column)
FACT_COLUMNS = (
    ("turnId", "turn_id"), ("sessionId", "session_id"), ("deviceId", "device_id"),
    ("deviceModel", "device_model"), ("appFlavor", "app_flavor"),
    ("appVersion", "app_version"), ("configVersion", "config_version"),
    ("entryType", "entry_type"), ("domain", "domain"), ("operationId", "operation_id"),
    ("startEpochMs", "start_epoch_ms"), ("endEpochMs", "end_epoch_ms"),
    ("bucket5m", "bucket_5m"), ("arbiterState", "arbiter_state"),
    ("executionState", "execution_state"), ("playbackState", "playback_state"),
    ("primaryFailure", "primary_failure"), ("finalRoute", "final_route"),
    ("cloudRoute", "cloud_route"), ("ttsCacheState", "tts_cache_state"),
    ("bargeInType", "barge_in_type"),
    ("ttfrMs", "ttfr_ms"), ("ttfaMs", "ttfa_ms"), ("localNluMs", "local_nlu_ms"),
    ("cloudAsrMs", "cloud_asr_ms"), ("llmTotalMs", "llm_total_ms"),
    ("llmTtftMs", "llm_ttft_ms"), ("arbiterWaitMs", "arbiter_wait_ms"),
    ("ttsSynthMs", "tts_synth_ms"), ("ttsStartupMs", "tts_startup_ms"),
    ("latencyState", "latency_state"), ("hasLateEvent", "has_late_event"),
    ("hasBadPayload", "has_bad_payload"), ("hasConflict", "has_conflict"),
    ("clockSkewMs", "clock_skew_ms"),
)
FACT_DB = dict(FACT_COLUMNS)
LATENCY_KEYS = (
    ("ttfr", "ttfrMs"), ("ttfa", "ttfaMs"), ("localNluMs", "localNluMs"),
    ("cloudAsrMs", "cloudAsrMs"), ("llmTotalMs", "llmTotalMs"),
    ("llmTtftMs", "llmTtftMs"), ("arbiterWaitMs", "arbiterWaitMs"),
    ("ttsSynthMs", "ttsSynthMs"), ("ttsStartupMs", "ttsStartupMs"),
)
BOOL_FACT_KEYS = {"hasLateEvent", "hasBadPayload", "hasConflict"}
ROLLUP_KEY_COLUMNS = ("bucket_5m", "device_id", "app_flavor", "app_version", "entry_type", "domain")
ROLLUP_VALUE_COLUMNS = (
    "total_turns", "abnormal_turns", "fail_arbiter", "fail_execution", "fail_playback",
    "fail_timeout", "route_cloud_won", "route_local_prio", "route_fallback",
    "tts_cache_hit", "tts_cache_miss", "missing_end", "late_event_turns",
    "bad_payload_turns", "ttfr_sum_ms", "ttfr_valid_count", "ttfa_sum_ms", "ttfa_valid_count",
)
FILTER_FIELDS = {
    "flavor": "appFlavor", "version": "appVersion", "entry": "entryType",
    "device": "deviceId", "domain": "domain",
}

NAV_OPERATIONS = (
    "plan", "start", "stop", "search", "cancel_search", "map_visibility",
    "map_control", "audio_mute", "audio_volume", "trip_request",
    "trip_authorization", "sdk_submit", "uri_submit",
)
NAV_OUTCOMES = (
    "succeeded", "accepted", "unknown", "unsupported", "missing_location",
    "failed", "timeout", "cancelled", "no_results", "rejected", "handed_off",
)
NAV_SUCCESS = frozenset(("succeeded", "accepted", "handed_off"))

_MISSING = object()
_TIME_LIMIT_MS = 120000
_RECEIVED_SPREAD_MS = 500


class AuditInputError(Exception):
    """The database or exported snapshot is missing or malformed."""


def _text(value):
    if value is None:
        return ""
    return str(value).strip()


def _num(value):
    if value is None or isinstance(value, bool):
        return None
    if isinstance(value, (int, float)):
        if isinstance(value, float) and not math.isfinite(value):
            return None
        return int(value) if isinstance(value, float) and value.is_integer() else value
    if isinstance(value, str):
        try:
            f = float(value.strip())
        except ValueError:
            return None
        if not math.isfinite(f):
            return None
        return int(f) if f.is_integer() else f
    return None


def _flag(value):
    if isinstance(value, bool):
        return value
    if isinstance(value, (int, float)):
        return value == 1
    return _text(value).lower() in ("1", "true", "yes")


def _as_row_dict(row):
    if isinstance(row, dict):
        return row
    try:
        return dict(row)
    except (TypeError, ValueError):
        raise AuditInputError("raw event row is not a mapping")


def _canonical_key(row):
    """Server-engine canonical order: eventEpochMs, id, eventUid (all ascending)."""
    return (
        _num(row.get("event_epoch_ms")) if _num(row.get("event_epoch_ms")) is not None else 0,
        _num(row.get("id")) if _num(row.get("id")) is not None else 0,
        _text(row.get("event_uid")),
    )


def _row_fingerprint(row):
    try:
        return json.dumps(row, sort_keys=True, ensure_ascii=True, default=str)
    except (TypeError, ValueError):
        return repr(sorted(row.items(), key=lambda kv: str(kv[0])))


def dedupe_events(rows):
    """Deduplicate by event_uid and sort in canonical order.

    The database enforces UNIQUE(event_uid); this in-memory step makes replay
    tests and malformed backups deterministic too.  Ties are always broken by
    content, never by input order.
    """
    chosen = {}
    for raw in rows:
        row = _as_row_dict(raw)
        uid = _text(row.get("event_uid"))
        key = ("uid", uid) if uid else ("row", _canonical_key(row), _row_fingerprint(row))
        rank = (_canonical_key(row), _row_fingerprint(row))
        if key not in chosen or rank < chosen[key][0]:
            chosen[key] = (rank, row)
    return [pair[1] for pair in sorted(chosen.values(), key=lambda pair: (pair[0][0], pair[0][1]))]


def parse_payload_json(raw):
    """Return (payload_dict, has_bad_payload). Blank/null is valid empty.

    A bad payload is malformed JSON, valid JSON that is not an object, or an
    explicit payload.bad_payload / payload.badPayload truthy marker.
    """
    if raw is None:
        return {}, False
    if isinstance(raw, (bytes, bytearray)):
        try:
            raw = raw.decode("utf-8")
        except UnicodeDecodeError:
            return {}, True
    if isinstance(raw, dict):
        payload = raw
    else:
        text = _text(raw)
        if not text:
            return {}, False
        try:
            parsed = json.loads(text)
        except (ValueError, TypeError):
            return {}, True
        if not isinstance(parsed, dict):
            return {}, True
        payload = parsed
    bad = _flag(payload.get("bad_payload")) or _flag(payload.get("badPayload"))
    return payload, bad


def _prepared(rows):
    out = []
    for row in dedupe_events(rows):
        payload, bad = parse_payload_json(row.get("payload_json"))
        out.append((row, payload, bad))
    return out


def _first_nonblank(*values):
    for value in values:
        text = _text(value)
        if text:
            return text
    return ""


def _reason_text(row, payload):
    return " ".join(x for x in (_text(row.get("reason")), _text(payload.get("reason"))) if x).lower()


def _effective_result(row, payload):
    """First non-blank result token: lifted column, payload.result, payload.event."""
    return _first_nonblank(row.get("result"), payload.get("result"), payload.get("event")).lower()


def _apply_arbiter(row, payload):
    reason = _reason_text(row, payload)
    route = _text(payload.get("route")).lower()
    if "both_failed" in reason:
        return "failed", "both_failed"
    if "cloud_timeout" in reason:
        arbiter = "fallback"
    elif route in ("local", "cloud") or "cloud_won" in reason or "local_priority" in reason:
        arbiter = "routed"
    else:
        arbiter = "unknown"
    # final_route is classified independently from arbiter_state (an offline
    # local fallback is routed, not an arbiter failure).
    if "cloud_timeout" in reason:
        return arbiter, "local_fallback_timeout"
    if "offline" in reason and ("local" in reason or "fallback" in reason or route == "local"):
        return arbiter, "local_fallback_offline"
    if route == "local" and "priority" in reason:
        return arbiter, "local_priority"
    if route == "cloud" or "cloud_won" in reason:
        return arbiter, "cloud_won"
    if route == "local":
        return arbiter, "local_priority"
    return arbiter, None


def _pick(values, order, default):
    present = set(values)
    for value in order:
        if value in present:
            return value
    return default


def _cloud_asr_duration(parsed):
    events = [(r, p) for r, p, _ in parsed if _text(r.get("stage")) == "cloud_asr"]
    for row, _payload in events:
        value = _num(row.get("duration_ms"))
        if value is not None:
            return value
    ends = [(r, p) for r, p in events if _text(r.get("phase")).lower() == "end"]
    starts = [(r, p) for r, p in events if _text(r.get("phase")).lower() == "start"]
    for end_row, _end_payload in ends:
        prior = [item for item in starts if _canonical_key(item[0]) < _canonical_key(end_row)]
        if not prior:
            continue
        end_span = _text(end_row.get("span_id"))
        same_span = [item for item in prior if end_span and _text(item[0].get("span_id")) == end_span]
        if same_span:
            prior = same_span
        start_row = max(prior, key=lambda item: _canonical_key(item[0]))[0]
        value = None
        end_epoch, start_epoch = _num(end_row.get("event_epoch_ms")), _num(start_row.get("event_epoch_ms"))
        end_mono, start_mono = _num(end_row.get("device_mono_ms")), _num(start_row.get("device_mono_ms"))
        if end_epoch is not None and start_epoch is not None:
            value = end_epoch - start_epoch
        elif end_mono is not None and start_mono is not None:
            value = end_mono - start_mono
        if value is not None:
            return value
    return None


def _first_duration(parsed, stages):
    stages = set(stages)
    for row, _payload, _bad in parsed:
        if _text(row.get("stage")) not in stages:
            continue
        value = _num(row.get("duration_ms"))
        if value is not None:
            return value
    return None


def reduce_turn(events):
    """Deterministically reduce one turn's raw v2 event rows into a TurnSummary.

    ``events`` is any iterable of mappings with v2_raw_events column names
    (snake_case).  Result is independent of input order and duplicate eventUid.
    """
    parsed = _prepared(events)
    if not parsed:
        raise ValueError("a turn needs at least one raw event")

    def latest_meta(column, default=""):
        for row, _payload, _bad in reversed(parsed):
            value = _text(row.get(column))
            if value:
                return value
        return default

    turn_id = _text(parsed[0][0].get("turn_id"))
    session_id = latest_meta("session_id")
    device_id = latest_meta("device_id")
    device_model = latest_meta("device_model")
    raw_flavor = latest_meta("app_flavor")
    app_flavor = raw_flavor.lower() if raw_flavor.lower() in APP_FLAVORS else "unknown"
    app_version = latest_meta("app_version")
    config_version = latest_meta("config_version")
    operation_id = latest_meta("operation_id")

    # Entry type: latest candidate event with a non-blank value; an unknown
    # latest value does not fall back to an older event.
    entry_type = "unknown"
    for row, payload, _bad in reversed(parsed):
        if _text(row.get("stage")) not in ("utterance_start", "turn_finished"):
            continue
        candidate = _first_nonblank(payload.get("entryType"), payload.get("entry_type"), payload.get("source"))
        if not candidate:
            continue
        candidate = candidate.lower()
        entry_type = candidate if candidate in ENTRY_TYPES else "unknown"
        break

    # Domain: latest explicit event.domain, then execute.payload.intent prefix
    # or execute.payload.domain, then unknown.
    domain = ""
    for row, _payload, _bad in reversed(parsed):
        value = _text(row.get("domain"))
        if value:
            domain = value.lower()
            break
    if not domain:
        for row, payload, _bad in reversed(parsed):
            if _text(row.get("stage")) != "execute":
                continue
            intent = _text(payload.get("intent"))
            if intent:
                # Accept both "vehicle/window.open" and "/vehicle/window.open"
                # (server-engine allows the optional leading slash).
                prefix = intent.lstrip("/").split("/", 1)[0].strip().lower()
                if prefix:
                    domain = prefix
                    break
            value = _text(payload.get("domain")).lower()
            if value:
                domain = value
                break
    domain = domain or "unknown"

    # Clock anchor.
    anchor = None
    if entry_type == "text":
        for row, _payload, _bad in parsed:
            if _text(row.get("stage")) == "utterance_start" and _num(row.get("device_mono_ms")) is not None:
                anchor = _num(row.get("device_mono_ms"))
                break
    else:
        candidates = []
        for row, _payload, _bad in parsed:
            is_vad_end = (_text(row.get("stage")) == "vad" and _text(row.get("phase")).lower() == "end") or _text(row.get("stage")) == "vad_end"
            if is_vad_end and _num(row.get("device_mono_ms")) is not None:
                candidates.append(_num(row.get("device_mono_ms")))
        anchor = candidates[-1] if candidates else None

    def monos(stage, predicate=None):
        out = []
        for row, payload, _bad in parsed:
            if _text(row.get("stage")) != stage:
                continue
            value = _num(row.get("device_mono_ms"))
            if value is not None and (predicate is None or predicate(row, payload)):
                out.append(value)
        return out

    def diff_from_anchor(values):
        if anchor is None or not values:
            return None
        return min(values) - anchor

    ttfr_values = monos("first_feedback") + monos("tts_play_start") + monos(
        "execute", lambda row, payload: _effective_result(row, payload) == "applied")
    ttfr_ms = diff_from_anchor(ttfr_values)
    ttfa_ms = diff_from_anchor(monos("tts_play_start"))
    local_nlu_ms = diff_from_anchor(monos("local_nlu"))
    arbiter_wait_ms = diff_from_anchor(monos("device_arbiter"))

    tts_startup_ms = None
    starts = []
    requests = []
    for row, _payload, _bad in parsed:
        stage = _text(row.get("stage"))
        value = _num(row.get("device_mono_ms"))
        if value is None:
            continue
        if stage == "tts_play_start":
            starts.append((value, _canonical_key(row)))
        elif stage == "tts_play_request":
            requests.append((value, _canonical_key(row)))
    if starts:
        start_mono, _start_key = min(starts, key=lambda item: (item[0], item[1]))
        prior = [item for item in requests if item[0] <= start_mono]
        if prior:
            request_mono = max(prior, key=lambda item: (item[0], item[1]))[0]
            tts_startup_ms = start_mono - request_mono

    cloud_asr_ms = _cloud_asr_duration(parsed)
    llm_total_ms = None
    llm_ttft_ms = None
    for row, payload, _bad in parsed:
        if _text(row.get("stage")) != "llm":
            continue
        value = _num(row.get("duration_ms"))
        if value is None:
            continue
        llm_total_ms = value
        ttft = _num(payload.get("ttftMs"))
        if ttft is None:
            ttft = _num(payload.get("ttft_ms"))
        llm_ttft_ms = ttft if ttft is not None else value
        break
    if llm_total_ms is None:
        for row, payload, _bad in parsed:
            if _text(row.get("stage")) != "llm":
                continue
            ttft = _num(payload.get("ttftMs"))
            if ttft is None:
                ttft = _num(payload.get("ttft_ms"))
            if ttft is not None:
                llm_ttft_ms = ttft
                break
    tts_synth_ms = _first_duration(parsed, ("tts_synth_ok", "tts_synth_failed"))

    latency_values = {
        "ttfrMs": ttfr_ms, "ttfaMs": ttfa_ms, "localNluMs": local_nlu_ms,
        "cloudAsrMs": cloud_asr_ms, "llmTotalMs": llm_total_ms,
        "llmTtftMs": llm_ttft_ms, "arbiterWaitMs": arbiter_wait_ms,
        "ttsSynthMs": tts_synth_ms, "ttsStartupMs": tts_startup_ms,
    }
    invalid_latency = False
    for key, value in latency_values.items():
        if value is not None and (value < 0 or value > _TIME_LIMIT_MS):
            latency_values[key] = None
            invalid_latency = True
    if invalid_latency:
        latency_state = "invalid"
    elif latency_values["ttfrMs"] is None and latency_values["ttfaMs"] is None:
        latency_state = "missing"
    else:
        latency_state = "valid"

    # Arbitration and route.
    arbiter_candidates = []
    route_candidates = []
    arbiter_events = []
    for row, payload, _bad in parsed:
        if _text(row.get("stage")) != "device_arbiter":
            continue
        arb, route = _apply_arbiter(row, payload)
        arbiter_candidates.append(arb)
        arbiter_events.append(arb)
        if route:
            route_candidates.append(route)
    arbiter_state = _pick(
        arbiter_candidates, ("failed", "fallback", "routed", "unknown"), "absent")
    final_route = _pick(
        route_candidates,
        ("both_failed", "local_fallback_timeout", "local_fallback_offline", "local_priority", "cloud_won"),
        "absent",
    )

    # Execution state.
    execution_tokens = []
    execution_events = False
    for row, payload, _bad in parsed:
        if _text(row.get("stage")) != "execute":
            continue
        execution_events = True
        for value in (row.get("result"), payload.get("result"), payload.get("event")):
            token = _text(value).lower()
            if token in ("failed", "rejected", "applied", "duplicate"):
                execution_tokens.append(token)
    execution_state = _pick(execution_tokens, ("failed", "rejected", "applied", "duplicate"),
                            "unknown" if execution_events else "absent")

    # Playback state.
    playback_tokens = []
    for row, payload, _bad in parsed:
        stage = _text(row.get("stage"))
        if stage in ("tts_play_request", "tts_play_start"):
            playback_tokens.append("pending")
        elif stage == "tts_play_interrupted":
            playback_tokens.append("interrupted")
        elif stage == "tts_play_end":
            values = {_text(value).lower() for value in (row.get("result"), payload.get("result"), payload.get("event")) if _text(value)}
            if "failed" in values:
                playback_tokens.append("failed")
            if "completed" in values:
                playback_tokens.append("completed")
            if not (values & {"failed", "completed"}):
                playback_tokens.append("unknown")
    playback_state = _pick(
        playback_tokens, ("failed", "interrupted", "completed", "unknown", "pending"), "absent")

    # TTS cache.
    cache_tokens = []
    for row, _payload, _bad in parsed:
        stage = _text(row.get("stage"))
        if stage == "tts_cache_hit":
            cache_tokens.append("hit")
        elif stage == "tts_cache_miss":
            cache_tokens.append("miss")
    cache_set = set(cache_tokens)
    tts_cache_state = "mixed" if len(cache_set) > 1 else (next(iter(cache_set)) if cache_set else "absent")

    # Barge-in.
    interrupted = [(row, payload) for row, payload, _bad in parsed
                   if _text(row.get("stage")) == "tts_play_interrupted"]
    barge_in_type = "none"
    if interrupted:
        user = False
        for row, payload in interrupted:
            value = (_text(payload.get("bargeInType")) or _text(payload.get("barge_in_type"))).lower()
            if value == "user_barge_in" or "user_barge_in" in _reason_text(row, payload):
                user = True
                break
        barge_in_type = "user_barge_in" if user else "system_preempted"

    # Cloud semantic route.
    cloud_routes = set()
    for row, payload, _bad in parsed:
        if _text(row.get("stage")) != "cloud_arbiter":
            continue
        route = _text(payload.get("route")).lower()
        if not route:
            continue
        cloud_routes.add(route)
    if not cloud_routes:
        cloud_route = "absent"
    elif len(cloud_routes) > 1:
        cloud_route = "multiple"
    else:
        only_route = next(iter(cloud_routes))
        cloud_route = only_route if only_route in ("llm", "nlu-traditional", "skill", "safety") else "other"

    # Timeout primary failure: only terminal stages are inspected (an arbiter
    # cloud_timeout_use_local fallback is not an abnormal timeout).
    timeout_tokens = ("timeout", "timed_out", "disconnected")
    timeout_terminal_stages = {
        "turn_finished", "execute", "tts_play_end", "tts_play_interrupted",
        "tts_synth_failed", "navigation_operation",
    }
    timeout_terminal = False
    for row, payload, _bad in parsed:
        if _text(row.get("stage")) not in timeout_terminal_stages:
            continue
        values = (row.get("reason"), payload.get("reason"), row.get("result"),
                  payload.get("result"), payload.get("event"))
        if any(token in _text(value).lower() for value in values for token in timeout_tokens):
            timeout_terminal = True
            break
    if arbiter_state == "failed":
        primary_failure = "arbiter"
    elif execution_state == "failed":
        primary_failure = "execution"
    elif playback_state == "failed":
        primary_failure = "playback"
    elif timeout_terminal:
        primary_failure = "timeout"
    else:
        primary_failure = "none"

    # Conflict detection.
    has_conflict = False
    terminal_tokens = defaultdict(set)
    for row, payload, _bad in parsed:
        stage = _text(row.get("stage"))
        if stage == "tts_play_end":
            result_text = _first_nonblank(row.get("result"), payload.get("result"))
            event_text = _text(payload.get("event"))
            if result_text and event_text and result_text.lower() != event_text.lower():
                has_conflict = True
            values = {_text(value).lower() for value in (row.get("result"), payload.get("result"), payload.get("event")) if _text(value)}
            token = "failed" if "failed" in values else ("completed" if "completed" in values else "unknown")
            terminal_tokens["tts_play_end"].add(token)
        elif stage == "execute":
            for value in (row.get("result"), payload.get("result"), payload.get("event")):
                token = _text(value).lower()
                if token in ("failed", "rejected", "applied", "duplicate", "unknown"):
                    terminal_tokens["execute"].add(token)
        elif stage == "device_arbiter":
            terminal_tokens["device_arbiter"].add(_apply_arbiter(row, payload)[0])
        elif stage == "cloud_arbiter":
            route = _text(payload.get("route")).lower()
            if route:
                terminal_tokens["cloud_arbiter"].add(route)
        elif stage == "turn_finished":
            token = _first_nonblank(row.get("result"), payload.get("result"), payload.get("event"),
                                    row.get("reason"), payload.get("reason")).lower()
            if token:
                terminal_tokens["turn_finished"].add(token)
    if any(len(tokens) > 1 for tokens in terminal_tokens.values()):
        has_conflict = True

    received = [_num(row.get("received_ms")) for row, _payload, _bad in parsed]
    received = [value for value in received if value is not None]
    has_late_event = bool(received) and (max(received) - min(received) > _RECEIVED_SPREAD_MS)
    has_bad_payload = any(bad for _row, _payload, bad in parsed)
    skews = []
    for row, _payload, _bad in parsed:
        received_ms = _num(row.get("received_ms"))
        event_ms = _num(row.get("event_epoch_ms"))
        if received_ms is not None and event_ms is not None:
            skews.append(received_ms - event_ms)
    clock_skew_ms = min(skews) if skews else None

    epochs = [_num(row.get("event_epoch_ms")) for row, _payload, _bad in parsed]
    epochs = [value for value in epochs if value is not None]
    start_epoch_ms = min(epochs) if epochs else 0
    end_epoch_ms = None
    for row, _payload, _bad in parsed:
        if _text(row.get("stage")) == "turn_finished":
            end_epoch_ms = _num(row.get("event_epoch_ms"))
    bucket_5m = int(start_epoch_ms // 300000) * 300000 if isinstance(start_epoch_ms, (int, float)) else 0

    fact = {
        "turnId": turn_id, "sessionId": session_id, "deviceId": device_id,
        "deviceModel": device_model, "appFlavor": app_flavor, "appVersion": app_version,
        "configVersion": config_version, "entryType": entry_type, "domain": domain,
        "operationId": operation_id, "startEpochMs": start_epoch_ms,
        "endEpochMs": end_epoch_ms, "bucket5m": bucket_5m,
        "arbiterState": arbiter_state, "executionState": execution_state,
        "playbackState": playback_state, "primaryFailure": primary_failure,
        "finalRoute": final_route, "cloudRoute": cloud_route,
        "ttsCacheState": tts_cache_state, "bargeInType": barge_in_type,
        **latency_values,
        "latencyState": latency_state, "hasLateEvent": has_late_event,
        "hasBadPayload": has_bad_payload, "hasConflict": has_conflict,
        "clockSkewMs": clock_skew_ms,
    }
    return fact


def reduce_all_facts(rows):
    """Reduce every turn_id group; navigation-only/system rows never create turns."""
    groups = defaultdict(list)
    for raw in rows:
        row = _as_row_dict(raw)
        turn_id = _text(row.get("turn_id"))
        if turn_id:
            groups[turn_id].append(row)
    facts = {}
    for turn_id, events in groups.items():
        stages = {_text(_as_row_dict(event).get("stage")) for event in events}
        if stages and stages <= {"navigation_operation", "navigation_handshake"}:
            continue
        facts[turn_id] = reduce_turn(events)
    return dict(sorted(facts.items()))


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
