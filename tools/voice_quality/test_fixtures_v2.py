import copy
import json
import unittest
from collections import Counter
from pathlib import Path

import audit_v2
from test_audit_v2 import simulate_g2_delivery


ROOT = Path(__file__).resolve().parent
G2_PATH = ROOT / "g2.json"
EVENT_KEYS = (
    "eventUid", "turnId", "sessionId", "spanId", "parentSpanId", "emitter", "stage",
    "phase", "eventEpochMs", "deviceMonoMs", "durationMs", "level", "result", "reason",
    "domain", "operationId", "payload",
)


def load_g2():
    return json.loads(G2_PATH.read_text(encoding="utf-8"))


class GoldenFixtureContract(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.g2 = load_g2()
        cls.batches = {batch["id"]: batch for batch in cls.g2["batches"]}
        cls.turns = {turn["id"]: turn for turn in cls.g2["turns"]}

    def test_exactly_ten_g2_turns_and_documented_expected_facts(self):
        self.assertEqual(2, self.g2["schemaVersion"])
        self.assertEqual([f"G2-{i:02d}" for i in range(1, 11)], list(self.turns))
        e = {turn_id: turn["expected"] for turn_id, turn in self.turns.items()}
        self.assertEqual(("none", "local_fallback_timeout", 420, 590),
                         (e["G2-01"]["primaryFailure"], e["G2-01"]["finalRoute"],
                          e["G2-01"]["ttfrMs"], e["G2-01"]["ttfaMs"]))
        self.assertEqual(("open", "wake", "fallback", "hit", "applied", "completed"),
                         (e["G2-01"]["appFlavor"], e["G2-01"]["entryType"], e["G2-01"]["arbiterState"],
                          e["G2-01"]["ttsCacheState"], e["G2-01"]["executionState"], e["G2-01"]["playbackState"]))
        self.assertEqual(("iflytek", "navigation", "cloud_won", 1290, 1620),
                         (e["G2-02"]["appFlavor"], e["G2-02"]["domain"], e["G2-02"]["finalRoute"],
                          e["G2-02"]["ttfrMs"], e["G2-02"]["ttfaMs"]))
        self.assertEqual("plan", e["G2-02"]["operationId"])
        self.assertEqual(("playback", "cloud_won", 1180, None, "failed", True),
                         (e["G2-03"]["primaryFailure"], e["G2-03"]["finalRoute"], e["G2-03"]["ttfrMs"],
                          e["G2-03"]["ttfaMs"], e["G2-03"]["playbackState"], e["G2-03"]["hasLateEvent"]))
        self.assertEqual(("button", "open"), (e["G2-03"]["entryType"], e["G2-03"]["appFlavor"]))
        self.assertEqual(("none", "local_priority", 185, 310),
                         (e["G2-04"]["primaryFailure"], e["G2-04"]["finalRoute"],
                          e["G2-04"]["ttfrMs"], e["G2-04"]["ttfaMs"]))
        self.assertEqual(("execution", "failed", "completed", 520, 690),
                         (e["G2-05"]["primaryFailure"], e["G2-05"]["executionState"],
                          e["G2-05"]["playbackState"], e["G2-05"]["ttfrMs"], e["G2-05"]["ttfaMs"]))
        self.assertEqual(("iflytek", "button", "cloud_won"),
                         (e["G2-05"]["appFlavor"], e["G2-05"]["entryType"], e["G2-05"]["finalRoute"]))
        self.assertEqual(("travel_guide", "none", "cloud_won", 890, 1180),
                         (e["G2-06"]["domain"], e["G2-06"]["primaryFailure"], e["G2-06"]["finalRoute"],
                          e["G2-06"]["ttfrMs"], e["G2-06"]["ttfaMs"]))
        self.assertEqual(("news", "none", "cloud_won", 740, 1050),
                         (e["G2-07"]["domain"], e["G2-07"]["primaryFailure"], e["G2-07"]["finalRoute"],
                          e["G2-07"]["ttfrMs"], e["G2-07"]["ttfaMs"]))
        self.assertEqual(("interrupted", "user_barge_in", "none"),
                         (e["G2-07"]["playbackState"], e["G2-07"]["bargeInType"], e["G2-07"]["primaryFailure"]))
        self.assertEqual(("iflytek", "wake", "arbiter", "both_failed", "failed", None, None, "missing"),
                         (e["G2-08"]["appFlavor"], e["G2-08"]["entryType"], e["G2-08"]["primaryFailure"],
                          e["G2-08"]["finalRoute"], e["G2-08"]["arbiterState"], e["G2-08"]["ttfrMs"],
                          e["G2-08"]["ttfaMs"], e["G2-08"]["latencyState"]))
        self.assertEqual(("absent", "absent", None, None),
                         (e["G2-08"]["executionState"], e["G2-08"]["playbackState"],
                          e["G2-08"]["arbiterWaitMs"], e["G2-08"]["localNluMs"]))
        self.assertEqual(("open", "text", "skill", "cloud_won", 610, 840),
                         (e["G2-09"]["appFlavor"], e["G2-09"]["entryType"], e["G2-09"]["domain"],
                          e["G2-09"]["finalRoute"], e["G2-09"]["ttfrMs"], e["G2-09"]["ttfaMs"]))
        self.assertEqual(("iflytek", "followup", "navigation", "cloud_won", "none"),
                         (e["G2-10"]["appFlavor"], e["G2-10"]["entryType"], e["G2-10"]["domain"],
                          e["G2-10"]["finalRoute"], e["G2-10"]["primaryFailure"]))
        self.assertEqual(("invalid", None, None, True, "absent"),
                         (e["G2-10"]["latencyState"], e["G2-10"]["ttfrMs"], e["G2-10"]["ttfaMs"],
                          e["G2-10"]["hasBadPayload"], e["G2-10"]["playbackState"]))
        self.assertEqual(10, self.g2["expected"]["turnCount"])
        self.assertEqual(3, self.g2["expected"]["aggregate"]["abnormalTurns"])
        self.assertEqual(152, self.g2["expected"]["snapshot"]["rawEventRows"])

    def test_batches_and_delivery_are_machine_readable_and_complete(self):
        roles = Counter(batch["role"] for batch in self.g2["batches"])
        self.assertEqual({"initial": 10, "late": 1, "duplicate": 1, "bad_payload": 1}, dict(roles))
        phase_batches = [batch_id for phase in self.g2["delivery"] for batch_id in phase["batchIds"]]
        self.assertEqual(13, len(phase_batches))
        self.assertEqual(set(self.batches), set(phase_batches))
        self.assertEqual(["baseline", "late", "duplicate", "bad_payload"],
                         [phase["phase"] for phase in self.g2["delivery"]])
        for batch in self.g2["batches"]:
            env = batch["envelope"]
            self.assertEqual(2, env["schemaVersion"])
            for key in ("deviceId", "deviceModel", "appFlavor", "appVersion", "configVersion", "networkType"):
                self.assertTrue(env.get(key), "%s envelope missing %s" % (batch["id"], key))
            self.assertIn("events", env)
            self.assertIsInstance(batch["deliveryAtMs"], int)
            for event in env["events"]:
                self.assertEqual(18 if "payloadJson" in event else 17, len(event), batch["id"])
                for key in EVENT_KEYS:
                    self.assertIn(key, event, "%s missing %s" % (event.get("eventUid"), key))
                self.assertIn(event["turnId"], batch["turnIds"])
                self.assertTrue(event["eventUid"] and event["spanId"] and event["sessionId"])
                self.assertIn(event["phase"], ("start", "end", "point"))
                self.assertIsInstance(event["eventEpochMs"], int)
                self.assertIsInstance(event["payload"], dict)
                self.assertIn("durationMs", event)
                if event["emitter"] == "server":
                    self.assertIsNone(event["deviceMonoMs"])
                if event["emitter"] == "client" and event.get("payloadJson") is None:
                    if not (event["turnId"] == "G2-08" and event["stage"] == "device_arbiter"):
                        self.assertIsNotNone(event["deviceMonoMs"], event["eventUid"])
        # Every phase id refers to exactly one batch, and late/duplicate/bad replay roles are explicit.
        self.assertEqual("g2-03-late", self.g2["replay"]["late"]["batchId"])
        self.assertEqual("g2-04-replay", self.g2["replay"]["duplicate"]["batchId"])
        self.assertEqual("g2-10-bad", self.g2["replay"]["badPayload"]["batchId"])
        self.assertEqual(1200, self.batches["g2-03-late"]["arrivalDelayMs"])
        self.assertEqual("g2-04", self.batches["g2-04-replay"]["replayOf"])
        self.assertEqual(self.batches["g2-04"]["envelope"]["events"],
                         self.batches["g2-04-replay"]["envelope"]["events"])
        self.assertEqual(self.batches["g2-03"]["deliveryAtMs"] + 1200,
                         self.batches["g2-03-late"]["deliveryAtMs"])
        self.assertEqual(self.batches["g2-04"]["deliveryAtMs"],
                         self.batches["g2-04-replay"]["deliveryAtMs"])

    def test_event_uid_uniqueness_and_duplicate_replay_scope(self):
        counts = Counter()
        for batch in self.g2["batches"]:
            for event in batch["envelope"]["events"]:
                counts[event["eventUid"]] += 1
        self.assertEqual(152, len(counts))
        duplicated = {uid for uid, count in counts.items() if count == 2}
        self.assertEqual(15, len(duplicated))
        self.assertEqual({e["eventUid"] for e in self.batches["g2-04"]["envelope"]["events"]}, duplicated)
        self.assertTrue(all(count in (1, 2) for count in counts.values()))
        self.assertEqual(1200, self.batches["g2-03-late"]["deliveryAtMs"] - self.batches["g2-03"]["deliveryAtMs"])
        self.assertEqual(100, self.batches["g2-10-bad"]["deliveryAtMs"] - self.batches["g2-10"]["deliveryAtMs"])

    def test_phase_states_follow_documented_transitions(self):
        # Simulate every delivery phase with deterministic received_ms and row ids.
        unique = {}
        facts_by_phase = {}
        for phase in self.g2["delivery"]:
            for batch_id in phase["batchIds"]:
                batch = self.batches[batch_id]
                for event in batch["envelope"]["events"]:
                    if event["eventUid"] not in unique:
                        unique[event["eventUid"]] = True
            facts = audit_v2.reduce_all_facts(simulate_g2_delivery({
                **self.g2, "delivery": self.g2["delivery"][:self.g2["delivery"].index(phase) + 1],
            }))
            facts_by_phase[phase["phase"]] = (dict(facts), len(unique))
        self.assertEqual(["baseline", "late", "duplicate", "bad_payload"], list(facts_by_phase))
        self.assertEqual((10, 150), (len(facts_by_phase["baseline"][0]), facts_by_phase["baseline"][1]))
        self.assertEqual((10, 151), (len(facts_by_phase["late"][0]), facts_by_phase["late"][1]))
        self.assertEqual((10, 151), (len(facts_by_phase["duplicate"][0]), facts_by_phase["duplicate"][1]))
        self.assertEqual((10, 152), (len(facts_by_phase["bad_payload"][0]), facts_by_phase["bad_payload"][1]))

        base03 = facts_by_phase["baseline"][0]["G2-03"]
        late03 = facts_by_phase["late"][0]["G2-03"]
        self.assertEqual(("none", "pending", False, 16),
                         (base03["primaryFailure"], base03["playbackState"], base03["hasLateEvent"],
                          self.turns["G2-03"]["expected"]["eventCount"] - 1))
        self.assertEqual(("playback", "failed", True, 17),
                         (late03["primaryFailure"], late03["playbackState"], late03["hasLateEvent"],
                          self.turns["G2-03"]["expected"]["eventCount"]))
        self.assertEqual(1180, base03["ttfrMs"])
        self.assertEqual(1180, late03["ttfrMs"])
        self.assertIsNone(late03["ttfaMs"])
        # Duplicate phase must not move any fact or any count.
        self.assertEqual(facts_by_phase["late"][0], facts_by_phase["duplicate"][0])
        self.assertEqual(151, facts_by_phase["duplicate"][1])
        self.assertEqual(facts_by_phase["late"][0]["G2-04"], facts_by_phase["duplicate"][0]["G2-04"])
        # Bad payload + negative latency only change G2-10 and do not make it abnormal.
        base10 = facts_by_phase["baseline"][0]["G2-10"]
        bad10 = facts_by_phase["bad_payload"][0]["G2-10"]
        self.assertEqual((610, "valid", False), (base10["ttfrMs"], base10["latencyState"], base10["hasBadPayload"]))
        self.assertEqual((None, "invalid", True, "none"),
                         (bad10["ttfrMs"], bad10["latencyState"], bad10["hasBadPayload"], bad10["primaryFailure"]))
        self.assertIsNone(bad10["ttfaMs"])
        self.assertEqual(base10, facts_by_phase["duplicate"][0]["G2-10"])
        self.assertEqual(2, sum(1 for f in facts_by_phase["baseline"][0].values() if f["primaryFailure"] != "none"))
        self.assertEqual(3, sum(1 for f in facts_by_phase["late"][0].values() if f["primaryFailure"] != "none"))
        self.assertEqual(3, sum(1 for f in facts_by_phase["bad_payload"][0].values() if f["primaryFailure"] != "none"))

    def test_phase_overrides_equal_full_expected_in_final_phase(self):
        final = simulate_g2_delivery(self.g2)
        facts = audit_v2.reduce_all_facts(final)
        rows_by_turn = Counter(row["turn_id"] for row in final)
        overrides = self.g2["expected"]["phaseOverrides"]
        self.assertEqual({"baseline", "late", "duplicate", "bad_payload"}, set(overrides))
        self.assertEqual({}, overrides["bad_payload"])
        for turn_id, turn in self.turns.items():
            expected = turn["expected"]
            actual = facts[turn_id]
            for key, value in expected.items():
                if key == "eventCount":
                    self.assertEqual(value, rows_by_turn[turn_id], turn_id + ".eventCount")
                else:
                    self.assertEqual(value, actual[key], turn_id + "." + key)
        self.assertEqual(overrides["baseline"]["G2-03"],
                         {"primaryFailure": "none", "playbackState": "pending", "hasLateEvent": False, "eventCount": 16})
        self.assertEqual(overrides["baseline"]["G2-10"],
                         {"ttfrMs": 610, "ttfaMs": None, "latencyState": "valid", "hasBadPayload": False, "eventCount": 12})
        self.assertEqual({"G2-10": overrides["baseline"]["G2-10"]}, overrides["late"])
        self.assertEqual(overrides["late"], overrides["duplicate"])

    def test_snapshot_counts_and_replay_invariants(self):
        rows = simulate_g2_delivery(self.g2)
        snapshot = self.g2["expected"]["snapshot"]
        self.assertEqual(152, len(rows))
        self.assertEqual(snapshot["rawEventRows"], len(rows))
        self.assertEqual(snapshot["distinctEventUids"], len({row["event_uid"] for row in rows}))
        self.assertEqual(snapshot["turnFactRows"], 10)
        self.assertEqual(snapshot["rollupTotalTurns"], 10)
        self.assertEqual(snapshot["turnIds"], [f"G2-{i:02d}" for i in range(1, 11)])
        counts = Counter(row["turn_id"] for row in rows)
        self.assertEqual(snapshot["turnEventCounts"], dict(counts))
        uid_counts = Counter(row["event_uid"] for row in rows)
        self.assertTrue(all(uid_counts[uid] == 1 for uid in snapshot["replayedEventUids"]))
        for invariant in snapshot["replay"]:
            for key, delta in invariant["deltas"].items():
                self.assertEqual(delta, invariant["after"][key] - invariant["before"][key])
        deltas = {invariant["name"]: invariant["deltas"] for invariant in snapshot["replay"]}
        dup = next(value for name, value in deltas.items() if "duplicate" in name.lower())
        self.assertEqual({"rawEventRows": 0, "turnFactRows": 0, "rollupTotalTurns": 0}, dup)

    def test_text_anchor_negative_delay_and_nav_fixture_details(self):
        all_events = [event for batch in self.g2["batches"]
                      if batch["role"] != "duplicate" for event in batch["envelope"]["events"]]
        g2_09 = [event for event in all_events if event["turnId"] == "G2-09"]
        self.assertFalse(any(event["stage"] in ("vad", "vad_start", "vad_end") for event in g2_09))
        start = next(event for event in g2_09 if event["stage"] == "utterance_start")
        ff = next(event for event in g2_09 if event["stage"] == "first_feedback")
        play = next(event for event in g2_09 if event["stage"] == "tts_play_start")
        self.assertEqual(610, ff["deviceMonoMs"] - start["deviceMonoMs"])
        self.assertEqual(840, play["deviceMonoMs"] - start["deviceMonoMs"])
        g2_10 = [event for event in all_events if event["turnId"] == "G2-10"]
        anchor = next(event for event in g2_10 if event["stage"] == "vad_end")
        bad = next(event for event in g2_10 if event.get("payloadJson") is not None)
        self.assertEqual(-50, bad["deviceMonoMs"] - anchor["deviceMonoMs"])
        self.assertEqual("{not-json", bad["payloadJson"])
        self.assertTrue(bad["payload"]["bad_payload"])
        self.assertFalse(any(event["stage"] == "tts_play_start" for event in g2_10))
        # Navigation details: three G2-02 operations + G2-03 search + G2-10 plan.
        nav_ops = [event for event in all_events if event["stage"] == "navigation_operation"]
        names = Counter(event["payload"]["operationName"] for event in nav_ops)
        self.assertEqual({"search": 2, "trip_request": 1, "plan": 2}, dict(names))
        search = next(event for event in nav_ops if event["turnId"] == "G2-02"
                      and event["payload"]["operationName"] == "search")
        self.assertTrue(search["payload"]["rateLimited"])
        self.assertEqual("failed", search["payload"]["outcome"])
        self.assertEqual("G2-02", search["payload"]["turnId"])
        plan02 = next(event for event in nav_ops if event["turnId"] == "G2-02"
                      and event["payload"]["operationName"] == "plan")
        self.assertEqual("succeeded", plan02["payload"]["outcome"])
        self.assertEqual(210, plan02["durationMs"])
        self.assertEqual("succeeded", next(event for event in nav_ops if event["turnId"] == "G2-03")["payload"]["outcome"])
        trip = next(event for event in nav_ops if event["payload"]["operationName"] == "trip_request")
        self.assertEqual("handed_off", trip["payload"]["outcome"])
        # Check the main fixture replay identifiers remain deterministic and expected.
        self.assertEqual(["G2-10:client:0004"], self.g2["replay"]["badPayload"]["eventUids"])
        self.assertEqual(1, len(self.g2["replay"]["late"]["eventUids"]))
        self.assertEqual(15, len(self.g2["replay"]["duplicate"]["eventUids"]))
        # Window is exactly 7 UTC days in December 2026.
        self.assertEqual(7 * 86400000, self.g2["window"]["to"] - self.g2["window"]["from"])


if __name__ == "__main__":
    unittest.main()
