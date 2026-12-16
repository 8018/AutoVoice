import unittest
from audit import differences


class Audit(unittest.TestCase):
    def test_detects_missing_b(self):
        self.assertEqual(["playback.failed"], differences(
            {"playback": {"failed": 1}}, {"playback": {"failed": 0}}))
