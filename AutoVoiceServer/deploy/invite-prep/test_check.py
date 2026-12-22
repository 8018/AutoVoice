import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

import check

GW = "gateway.properties"
TTS = "tts-server.properties"
SKILL = "skill-manager.properties"
EDGE = "boundary.properties"


class SecurityTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory(dir=check.TEMPLATES.parent)
        self.addCleanup(tmp.cleanup)
        self.folder = Path(tmp.name)
        for f in check.TEMPLATES.iterdir():
            value = f.read_text("ascii").replace(".example.invalid", ".example.test")
            (self.folder / f.name).write_text(value, "ascii")

    def cli(self):
        return subprocess.run(
            [sys.executable, "-B", str(Path(check.__file__)), "--candidate", str(self.folder)],
            capture_output=True, text=True, timeout=10)

    def test_template_and_candidate_modes(self):
        check.check(check.TEMPLATES, True)
        with self.assertRaises(check.Rejected):
            check.check(check.TEMPLATES)
        snapshot = lambda: {f.name: (f.stat().st_mtime_ns, f.read_bytes()) for f in self.folder.iterdir()}
        before = snapshot()
        self.assertEqual(0, self.cli().returncode)
        self.assertEqual(before, snapshot())

    def test_missing_extra_and_override(self):
        extra = self.folder / "application.yml"
        extra.touch()
        with self.assertRaises(check.Rejected):
            check.check(self.folder)
        extra.unlink()
        (self.folder / TTS).unlink()
        with self.assertRaises(check.Rejected):
            check.check(self.folder)

    def test_every_required_line(self):
        for f in self.folder.iterdir():
            value = f.read_text("ascii")
            for line in value.splitlines(keepends=True):
                with self.subTest(file=f.name, key=line.partition("=")[0]):
                    for mutation in (value.replace(line, ""), value + line):
                        f.write_text(mutation, "ascii")
                        with self.assertRaises(check.Rejected):
                            check.check(self.folder)
            f.write_text(value, "ascii")

    def test_denied_values(self):
        for filename, original, changed in (
            (GW, "production", "dev"), (GW, "classic", "omni"),
            (GW, "realtime.enabled=true", "realtime.enabled=false"),
            (GW, "127.0.0.1", "0.0.0.0"), (GW, "strategy=none", "strategy=native"),
            (GW, "auth-enabled=true", "auth-enabled=false"),
            (GW, "invite.enabled=true", "invite.enabled=false"),
            (GW, "connections=8", "connections=9"), (GW, "per-device=2", "per-device=4"),
            (GW, "900000", "900001"), (GW, "100", "101"),
            (GW, "3600000", "3600001"), (GW, "400", "401"),
            (GW, "retention-days=7", "retention-days=30"),
            (GW, "capture-enabled=false", "capture-enabled=true"),
            (GW, "persist-enabled=false", "persist-enabled=true"),
            (GW, "auth/invites.sqlite", "telemetry/telemetry.sqlite"),
            (GW, "/audio", "/telemetry"), (GW, "VIEWER_TOKEN", "ADMIN_TOKEN"),
            (GW, "voice.example.test", "other.example.test"),
            (SKILL, "INVITE_INTERNAL_SECRET", "SKILL_SERVICE_TOKEN"),
            (SKILL, "cookie-secure=true", "cookie-secure=false"),
            (TTS, "invite.enabled=true", "invite.enabled=false"),
            (TTS, "telemetry.url=", "telemetry.url=http://localhost"),
            (TTS, "telemetry-url=", "telemetry-url=http://localhost"),
            (EDGE, "instances=1", "instances=2"), (EDGE, "wss://", "ws://"),
            (EDGE, "admin.example.test", "voice.example.test"),
            (EDGE, "https://", "http://"), (EDGE, "private-only", "public"),
            (EDGE, "/ticket", "/ticket,/internal/invite/v1/members"),
            (EDGE, "/events", "/events,/api/telemetry/audio"),
            (EDGE, "120", "0"), (EDGE, "0700", "0777"),
            (EDGE, "/var/lib/av-legacy", "/var/lib/av-invite/auth"),
            (EDGE, "/var/lib/av-legacy", "/var/lib"),
            (EDGE, "/var/lib/av-legacy", "/var/lib/x/../av-invite"),
        ):
            with self.subTest(file=filename, original=original):
                f = self.folder / filename
                value = f.read_text("ascii")
                self.assertIn(original, value)
                f.write_text(value.replace(original, changed), "ascii")
                with self.assertRaises(check.Rejected):
                    check.check(self.folder)
                f.write_text(value, "ascii")

    def test_redaction_and_exit(self):
        f = self.folder / GW
        f.write_text(f.read_text("ascii").replace("$" + "{INVITE_INTERNAL_SECRET}", "synthetic-marker"), "ascii")
        result = self.cli()
        self.assertEqual(1, result.returncode)
        self.assertNotIn("synthetic-marker", result.stderr + result.stdout)
        self.assertIn("DENY", result.stderr)


if __name__ == "__main__":
    unittest.main()
