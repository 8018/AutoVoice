import json
import unittest
from pathlib import Path


class Fixtures(unittest.TestCase):
    def test_g1_contract(self):
        root = Path(__file__).parent
        sample = json.loads((root / "g1.json").read_text())
        expected = json.loads((root / "expected.json").read_text())
        self.assertEqual(6, len(sample["rounds"]))
        self.assertEqual(expected["abnormalIds"], ["A", "B", "C"])
        self.assertEqual(expected["percentilesMs"], [300, 500, 500])
        self.assertEqual(expected["beforeLateIds"], ["A", "C"])
