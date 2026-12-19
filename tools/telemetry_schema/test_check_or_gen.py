"""Tests for the zero-dependency telemetry schema generator."""
from pathlib import Path
import subprocess
import sys
import unittest

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(Path(__file__).resolve().parent))
import check_or_gen  # noqa: E402


class TelemetrySchemaTest(unittest.TestCase):
    def test_schema_covers_documented_contract(self):
        schema = check_or_gen.parse_yaml(check_or_gen.SCHEMA_PATH.read_text(encoding="utf-8"))
        check_or_gen.validate(schema)
        self.assertEqual(schema["schemaVersion"], 2)
        self.assertEqual(len(schema["navigationOperations"]), 13)
        self.assertEqual(len(schema["navigationOutcomes"]), 11)
        self.assertIn("handed_off", schema["navigationOutcomes"])
        self.assertIn("trip_request", schema["navigationOperations"])
        ids = {stage["id"] for stage in schema["stages"]}
        for required in (
            "local_nlu", "llm_phase", "turn_finished", "local_admission_pressure",
            "first_feedback", "navigation_operation", "tts_play_interrupted", "vad",
        ):
            self.assertIn(required, ids)
        for stage in schema["stages"]:
            self.assertIn(stage["lane"], range(6))
        self.assertEqual(schema["laneLabels"][0], "采集与 VAD")
        self.assertEqual(schema["laneLabels"][5], "TTS 与播放")

    def test_generated_bindings_are_current(self):
        result = subprocess.run(
            [sys.executable, "-B", str(ROOT / "tools/telemetry_schema/check_or_gen.py"), "--check"],
            cwd=ROOT, capture_output=True, text=True, encoding="utf-8",
        )
        self.assertEqual(result.returncode, 0, result.stderr + result.stdout)
        self.assertIn('"mode": "check"', result.stdout)

    def test_invalid_duplicate_stage_is_rejected(self):
        schema = check_or_gen.parse_yaml(check_or_gen.SCHEMA_PATH.read_text(encoding="utf-8"))
        schema["stages"].append(dict(schema["stages"][0]))
        with self.assertRaises(ValueError):
            check_or_gen.validate(schema)

    def test_generation_is_deterministic(self):
        schema = check_or_gen.parse_yaml(check_or_gen.SCHEMA_PATH.read_text(encoding="utf-8"))
        first = check_or_gen.emit_java(schema)
        second = check_or_gen.emit_java(schema)
        self.assertEqual(first, second)
        self.assertIn("public static final int SCHEMA_VERSION = 2;", first)
        self.assertTrue(check_or_gen.emit_kotlin(schema).startswith("// GENERATED FILE - DO NOT EDIT."))


if __name__ == "__main__":
    unittest.main()
