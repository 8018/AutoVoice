"""Deterministic synthetic telemetry profiles, turn events and bulk batches."""
from __future__ import annotations
import zlib

DAY_MS = 86400000
SLO_LIMITS_MS = {
    "ingest": 20.0, "visibility": 1000.0, "overview": 150.0,
    "trends": 80.0, "turns": 120.0, "detail": 40.0,
}
EVENTS_PER_TURN = 15

# Six synthetic fleet profiles.  Tokens/identifiers here are not real devices.
PROFILES = (
    {"deviceId": "load-open-01", "deviceModel": "Xiaomi 14", "appFlavor": "open",
     "appVersion": "1.5.0-load", "configVersion": "cfg-load-20261214", "networkType": "wifi"},
    {"deviceId": "load-open-02", "deviceModel": "Xiaomi 14", "appFlavor": "open",
     "appVersion": "1.5.0-load", "configVersion": "cfg-load-20261214", "networkType": "cellular"},
    {"deviceId": "load-iflytek-01", "deviceModel": "vivo X100", "appFlavor": "iflytek",
     "appVersion": "1.5.0-load", "configVersion": "cfg-load-20261214", "networkType": "wifi"},
    {"deviceId": "load-iflytek-02", "deviceModel": "vivo X100", "appFlavor": "iflytek",
     "appVersion": "1.5.0-load", "configVersion": "cfg-load-20261214", "networkType": "cellular"},
    {"deviceId": "load-open-03", "deviceModel": "Xiaomi 14", "appFlavor": "open",
     "appVersion": "1.4.9-load", "configVersion": "cfg-load-20261214", "networkType": "wifi"},
    {"deviceId": "load-iflytek-03", "deviceModel": "vivo X100", "appFlavor": "iflytek",
     "appVersion": "1.4.9-load", "configVersion": "cfg-load-20261214", "networkType": "wifi"},
)

_VARIANTS = {
    0: {"reason": "cloud_won", "route": "cloud", "exec": "applied", "local_nlu": 100,
        "execute_at": 620, "tts_req": 790, "tts_start": 900, "tts_end": 1800,
        "end_offset": 1860, "cache": "miss", "end": "completed"},
    1: {"reason": "cloud_timeout_use_local", "route": "local", "exec": "applied", "local_nlu": 110,
        "execute_at": 420, "tts_req": 430, "tts_start": 590, "tts_end": 1490,
        "end_offset": 1550, "cache": "hit", "end": "completed"},
    2: {"reason": "local_priority", "route": "local", "exec": "applied", "local_nlu": 90,
        "execute_at": 185, "tts_req": 190, "tts_start": 310, "tts_end": 1210,
        "end_offset": 1270, "cache": "hit", "end": "completed"},
    3: {"reason": "cloud_won", "route": "cloud", "exec": "failed", "local_nlu": 80,
        "execute_at": 520, "tts_req": 560, "tts_start": 690, "tts_end": 1490,
        "end_offset": 1550, "cache": "miss", "end": "completed"},
    4: {"reason": "cloud_won", "route": "cloud", "exec": "applied", "local_nlu": 85,
        "execute_at": 520, "tts_req": 560, "tts_start": 690, "tts_interrupt": 1400,
        "end_offset": 1460, "cache": "hit", "end": "interrupted"},
}
_DOMAIN_OPS = {
    "vehicle": "window.open", "navigation": "plan", "travel_guide": "travel_guide.generate",
    "news": "news.brief", "skill": "weather.get",
}
_DOMAIN_TEXTS = {
    "vehicle": "打开车窗", "navigation": "导航去深圳北站", "travel_guide": "深圳周末两日游攻略",
    "news": "播报今天的科技新闻", "skill": "深圳今天天气怎么样",
}
_DOMAINS = tuple(_DOMAIN_OPS)


def _base_mono(turn_id):
    return 50_000_000 + (zlib.crc32(turn_id.encode("utf-8")) % 1_000_000) * 1000


def _event(turn_id, stage, epoch_ms, mono_ms, *, payload, phase="point", result="ok",
           reason=None, duration=None, emitter="client", span=None, parent=None,
           domain="vehicle", operation=None, level="info"):
    return {
        "eventUid": None, "turnId": turn_id, "sessionId": "sess-" + turn_id,
        "spanId": "sp-%s-%s" % (turn_id, span or stage),
        "parentSpanId": ("sp-%s-%s" % (turn_id, parent)) if parent else None,
        "emitter": emitter, "stage": stage, "phase": phase,
        "eventEpochMs": int(epoch_ms), "deviceMonoMs": (int(mono_ms) if emitter == "client" else None),
        "durationMs": duration, "level": level, "result": result, "reason": reason,
        "domain": domain, "operationId": operation, "payload": payload,
    }


def make_turn_events(turn_id, start_epoch_ms, variant=0, entry="wake", drop_end=False,
                     domain="vehicle", operation_id="window.open"):
    """Build a realistic ~15-event turn envelope body.

    Returns ``(events, late_event)``.  With ``drop_end=True`` the completed
    tts_play_end is omitted from ``events`` and returned as a failed
    ``late_event`` to POST in a separate batch ~1.2 s later.  All IDs/timestamps
    are synthetic and deterministic for a given argument tuple.
    """
    variant = int(variant) % 5
    if drop_end and variant == 4:
        variant = 0  # a late tts_play_end only applies to a play_end variant
    cfg = _VARIANTS[variant]
    anchor = int(start_epoch_ms) + 1500
    mono_anchor = _base_mono(turn_id)
    text = _DOMAIN_TEXTS.get(domain, _DOMAIN_TEXTS["vehicle"])

    def ev(stage, at, **kw):
        epoch = anchor + at
        mono = mono_anchor + at
        kw.setdefault("domain", domain)
        kw.setdefault("operation", operation_id)
        kw.setdefault("payload", {})
        return _event(turn_id, stage, epoch, mono, **kw)

    events = [
        ev("utterance_start", -1500, payload={"entryType": entry, "text": text}),
        ev("vad_start", -1400, phase="start", payload={"segment": 1}, span="vad", parent="utterance"),
        ev("local_asr", -350, payload={"text": text, "confidence": 0.95}, duration=350,
           span="local-asr", parent="vad"),
        ev("vad_end", 0, phase="end", payload={"segmentCount": 1, "bytes": 48000}, duration=1400,
           span="vad", parent="utterance"),
        ev("local_nlu", cfg["local_nlu"], payload={"intent": domain + "/" + operation_id}, duration=35,
           span="local-nlu", parent="vad"),
        ev("cloud_asr", 200, payload={"text": text, "provider": "cloud"}, duration=300,
           emitter="server", span="cloud-asr"),
        ev("device_arbiter", 320, reason=cfg["reason"],
           payload={"reason": cfg["reason"], "route": cfg["route"], "winner": cfg["route"]},
           span="arbiter", parent="vad"),
        ev("llm", 600, payload={"ttftMs": 160, "text": text, "model": "deepseek-v2-load"},
           duration=600, emitter="server", span="llm", parent="cloud-asr"),
        ev("cloud_arbiter", 800, payload={"route": "llm"}, emitter="server", span="cloud-arbiter",
           parent="llm"),
        ev("execute", cfg["execute_at"], result=cfg["exec"],
           payload={"result": cfg["exec"], "intent": domain + "/" + operation_id},
           span="execute", parent="arbiter"),
        ev("tts_play_request", cfg["tts_req"], payload={"text": text}, span="tts-request", parent="execute"),
        ev("tts_cache_" + cfg["cache"], cfg["tts_req"] + 1, payload={"hit": cfg["cache"] == "hit"},
           span="tts-cache", parent="tts-request"),
        ev("tts_play_start", cfg["tts_start"], phase="start", payload={"text": text, "cached": cfg["cache"] == "hit"},
           span="tts-play", parent="tts-request"),
    ]
    if variant == 4:
        events.append(ev("tts_play_interrupted", cfg["tts_interrupt"], phase="end", result="interrupted",
                         reason="user_barge_in", duration=560,
                         payload={"event": "interrupted", "bargeInType": "user_barge_in"}, span="tts-play",
                         parent="tts-request", level="warn"))
    else:
        events.append(ev("tts_play_end", cfg["tts_end"], phase="end", result="completed",
                         payload={"event": "completed"}, duration=900, span="tts-play", parent="tts-request"))
    events.append(ev("turn_finished", cfg["end_offset"], result=("failed" if cfg["exec"] == "failed" else "ok"),
                     payload={"entryType": entry, "status": ("failed" if cfg["exec"] == "failed" else "completed")},
                     span="turn-finished", parent="utterance"))

    events.sort(key=lambda event: event["eventEpochMs"])
    for seq, event in enumerate(events, 1):
        event["eventUid"] = "%s:client:%04d" % (turn_id, seq)
    late_event = None
    if drop_end:
        late_event = next(event for event in events if event["stage"] == "tts_play_end")
        events = [event for event in events if event is not late_event]
        # Late failure keeps the same eventUid as the original terminal event but
        # gets a synthetic failed result/error payload.
        late_event["result"] = "failed"
        late_event["reason"] = "tts_playback_failed"
        late_event["level"] = "error"
        late_event["payload"] = {"event": "failed", "error": "player_error"}
    return events, late_event


def make_envelope(profile, events, client_health=None):
    return {
        "schemaVersion": 2, "deviceId": profile["deviceId"], "deviceModel": profile["deviceModel"],
        "appFlavor": profile["appFlavor"], "appVersion": profile["appVersion"],
        "configVersion": profile["configVersion"], "networkType": profile.get("networkType", "unknown"),
        "clientHealth": client_health, "events": events,
    }


def bulk_turns_per_batch(batch_events=500):
    return max(1, min(512, int(batch_events)) // EVENTS_PER_TURN)


def make_bulk_batch(batch_index, *, seed, bulk_turns, anchor_ms, span_ms, batch_events=500):
    """Build one deterministic bulk-seed envelope and its small metadata."""
    per_batch = bulk_turns_per_batch(batch_events)
    start_i = batch_index * per_batch
    count = min(per_batch, bulk_turns - start_i)
    if count <= 0:
        return None
    profile = PROFILES[batch_index % len(PROFILES)]
    events = []
    span_ms = max(1, int(span_ms))
    denominator = max(1, int(bulk_turns) - 1)
    for i in range(start_i, start_i + count):
        turn_id = "bulk-%s-%06d" % (seed, i)
        start_epoch = int(anchor_ms) - span_ms + int(i * span_ms / denominator)
        # deterministic small spread within a bucket; stays inside the window
        start_epoch += (i * 7919) % 997
        domain = _DOMAINS[i % len(_DOMAINS)]
        entry = "wake" if i % 10 < 7 else ("button" if i % 10 < 9 else "followup")
        turn_events, _late = make_turn_events(
            turn_id, start_epoch, variant=i % 5, entry=entry,
            domain=domain, operation_id=_DOMAIN_OPS[domain],
        )
        events.extend(turn_events)
    health = {"seqStart": start_i + 1, "seqEnd": start_i + count,
              "droppedJson": 0, "droppedAudio": 0, "bufferedRounds": 0}
    return {
        "batchIndex": batch_index, "turnCount": count, "eventCount": len(events),
        "turnsPerBatch": per_batch, "envelope": make_envelope(profile, events, health),
    }
