import sqlite3
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch
from zipfile import ZipFile

import dev_quality as qa


class TestDevQuality(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.conf = self.root / "unit.d" / "quality.conf"
        paths = patch.multiple(qa, ROOT=self.root, CONF=self.conf)
        paths.start()
        self.addCleanup(paths.stop)

    def test_reject_old_release(self):
        jar = self.root / "app.jar"
        with ZipFile(jar, "w") as out:
            out.writestr("stale", b"")
        with self.assertRaises(RuntimeError):
            qa.check_artifact(jar)

    @unittest.skipUnless(sys.platform.startswith("linux"), "Dev Linux SQLite library")
    def test_python36_online_backup(self):
        source = self.root / "source.db"
        db = sqlite3.connect(source)
        self.addCleanup(db.close)
        db.execute("pragma journal_mode=wal")
        db.execute("create table rounds(id)")
        db.execute("insert into rounds values(123)")
        db.commit()
        target = self.root / "target.db"
        qa.legacy_backup(source,target)
        check = sqlite3.connect(target)
        self.addCleanup(check.close)
        self.assertEqual(check.execute("select * from rounds").fetchall(),[(123,)])

    def test_online_backup_includes_wal(self):
        path = self.root / "test.db"
        db = sqlite3.connect(path)
        self.addCleanup(db.close)
        db.execute("pragma journal_mode=wal")
        db.executescript("create table rounds(utterance_id); create table events(stage);")
        db.execute("insert into rounds values ('test')")
        db.commit()
        qa.backup(path)
        backup = sqlite3.connect(self.root / "quality-backup/telemetry.db")
        self.addCleanup(backup.close)
        self.assertEqual(backup.execute("select * from rounds").fetchall(), [("test",)])

    def test_bad_smoke_test_restores_prior_settings(self):
        before = b"# AutoVoice managed quality\n[Service]\nEnvironment=AUTOVOICE_TELEMETRY_QUALITY_ENABLED=false\n"
        qa.write_conf(before)
        with patch.object(qa, "service",return_value=str(self.root)), patch.object(qa,"check_artifact"), \
             patch.object(qa,"get"), patch.object(qa,"database"), patch.object(qa,"backup"), \
             patch.object(qa,"restart") as restart, patch.object(qa,"verify",side_effect=RuntimeError("mock")):
            with self.assertRaisesRegex(RuntimeError, "mock"):
                qa.main("enable")
            self.assertEqual(restart.call_count, 2)
        self.assertEqual(self.conf.read_bytes(),before)


if __name__ == "__main__":
    unittest.main()
