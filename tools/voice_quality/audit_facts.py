"""Canonical event ordering, deduplication and per-turn reduction."""
from __future__ import annotations
import json
import math
from collections import Counter, defaultdict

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
