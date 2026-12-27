"""Exercise dev activation in a disposable tree without contacting systemd or SSH."""
from contextlib import closing
import json
from pathlib import Path
import sqlite3
import tempfile
import unittest
from unittest.mock import patch
import zipfile

import deploy_invite as release


class ReleaseTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        root = Path(tmp.name).resolve()
        self.sha = 'a' * 40
        self.host = release.Host(root)
        self.live = root / 'opt/av-invite/c26c9720'
        self.stage = root / 'opt/av-invite/incoming' / self.sha
        self.live.mkdir(parents=True)
        self.stage.mkdir(parents=True)
        self.host.config.mkdir(parents=True)
        (self.host.config / 'active').touch()
        for unit, jar, port in release.SERVICES:
            (self.live / jar).write_bytes(b'previous')
            with zipfile.ZipFile(self.stage / jar, 'w') as archive:
                archive.writestr('BOOT-INF/classes/Demo.class', b'new')
            (self.host.config / (unit + '.properties')).write_text(
                ''.join(k + '=' + v + '\n' for k, v in release.EXPECTED[unit].items()))
        self.host.checkpoint.parent.mkdir(parents=True)
        self.state = dict(sequence=19, releaseId='r19', hash='1' * 64,
                          revokedThrough={'sample': 4}, bindings={})
        self.host.checkpoint.write_text(json.dumps(self.state))
        self.host.checkpoint.chmod(0o600)
        for db in self.host.databases():
            db.parent.mkdir(parents=True, exist_ok=True)
            with closing(sqlite3.connect(db)) as con, con:
                con.execute('create table sample (n integer)')
                con.execute('insert into sample values (42)')
        self.calls = []
        for name, value in [('current', self.live), ('ready', True), ('capacity', None)]:
            mock = patch.object(self.host, name, return_value=value)
            mock.start()
            self.addCleanup(mock.stop)
        self.host.restart = self.calls.append
        self.manifest = self.stage / 'release.json'
        self.manifest.write_text(json.dumps(release.manifest(self.sha, self.stage)))

    def run_release(self):
        return self.host.activate(self.sha, self.stage)

    def test_success_and_consistent_backups(self):
        backup = self.run_release()
        self.assertEqual(self.calls, ['skills', 'gateway', 'tts'])
        for _, jar, _ in release.SERVICES:
            self.assertEqual((backup / jar).read_bytes(), b'previous')
            self.assertEqual((self.live / jar).read_bytes(), (self.stage / jar).read_bytes())
        for db in self.host.databases():
            with closing(sqlite3.connect(backup / db.name)) as con:
                self.assertEqual(con.execute('select n from sample').fetchone(), (42,))
        self.assertEqual(backup.stat().st_mode & 0o777, 0o700)
        self.assertEqual(json.loads((backup / 'before.json').read_text()), self.state)

    def test_online_backup_preserves_committed_wal(self):
        db = self.host.databases()[0]
        with closing(sqlite3.connect(db)) as writer:
            writer.execute('PRAGMA journal_mode=WAL')
            writer.execute('insert into sample values (43)')
            writer.commit()
            backup = self.run_release()
            with closing(sqlite3.connect(backup / db.name)) as con:
                self.assertEqual(con.execute('select sum(n) from sample').fetchone(), (85,))

    def test_refuse_wrong_stack_or_missing_marker(self):
        for path in (self.host.config / 'active', self.live / 'tts-server.jar'):
            saved = path.read_bytes()
            path.unlink()
            with self.assertRaises(RuntimeError):
                self.run_release()
            path.write_bytes(saved)
        with self.assertRaises(RuntimeError):
            self.host.activate(self.sha, self.live)
        self.assertFalse(self.calls)

    def test_refuse_cross_environment_or_duplicate_route(self):
        conf = self.host.config / 'gateway.properties'
        key = 'autovoice.skill-manager.url'
        original = conf.read_text()
        for bad in (original.replace('8093', '8083'), original + key + '=http://127.0.0.1:8083\n'):
            conf.write_text(bad)
            with self.assertRaises(RuntimeError):
                self.run_release()
        self.assertFalse(self.calls)

    def test_reject_wrong_commit_and_tampered_package(self):
        self.manifest.write_text(json.dumps(release.manifest('b' * 40, self.stage)))
        with self.assertRaises(RuntimeError):
            self.run_release()
        self.manifest.write_text(json.dumps(release.manifest(self.sha, self.stage)))
        (self.stage / 'app.jar').write_bytes(b'incomplete')
        with self.assertRaises(RuntimeError):
            self.run_release()
        self.assertFalse(self.calls)

    def test_failed_restart_restores_only_binaries(self):
        def restart(unit):
            self.calls.append(unit)
            if len(self.calls) == 2:
                self.host.checkpoint.write_text(json.dumps(dict(self.state, sequence=20)))
                raise RuntimeError('failed readiness')
        self.host.restart = restart
        with self.assertRaisesRegex(RuntimeError, 'failed readiness'):
            self.run_release()
        self.assertEqual(self.calls, ['skills', 'gateway', 'skills', 'gateway'])
        self.assertEqual(json.loads(self.host.checkpoint.read_text())['sequence'], 20)
        for _, jar, _ in release.SERVICES:
            self.assertEqual((self.live / jar).read_bytes(), b'previous')

    def test_regressing_revocation_is_rejected(self):
        def restart(unit):
            if unit == 'gateway':
                self.host.checkpoint.write_text(json.dumps(dict(self.state, revokedThrough={})))
        self.host.restart = restart
        with self.assertRaisesRegex(RuntimeError, 'checkpoint'):
            self.run_release()
        self.assertEqual((self.live / 'app.jar').read_bytes(), b'previous')

    def test_default_branch_staging_cannot_change_destination(self):
        stage = self.host.root / 'opt/autovoice-dev/incoming' / self.sha
        stage.parent.mkdir(parents=True)
        self.stage.rename(stage)
        self.host.activate(self.sha, stage)
        self.assertEqual(self.calls, ['skills', 'gateway', 'tts'])
        self.assertEqual((self.live / 'app.jar').read_bytes(), (stage / 'app.jar').read_bytes())
        self.assertFalse((self.host.root / 'opt/autovoice-dev/app.jar').exists())

    def test_failed_database_backup_never_activates(self):
        with patch.object(release.subprocess, 'run', side_effect=RuntimeError('backup failed')):
            with self.assertRaisesRegex(RuntimeError, 'backup failed'):
                self.run_release()
        self.assertFalse(self.calls)
        self.assertEqual((self.live / 'app.jar').read_bytes(), b'previous')

    def test_active_service_resolves_only_its_own_invite_jar(self):
        cmd = self.host.root / 'proc/123/cmdline'
        cmd.parent.mkdir(parents=True)
        with patch.object(release.subprocess, 'check_output',
                          side_effect=lambda cmd: b'autovoice.slice' if 'Slice' in cmd else b'123'):
            cmd.write_bytes(b'java\0-jar\0' + bytes(self.live / 'app.jar') + b'\0')
            self.assertEqual(release.Host.current(self.host, 'gateway', 'app.jar'), self.live)
            cmd.write_bytes(b'java\0-jar\0/opt/autovoice/app.jar\0')
            with self.assertRaises(RuntimeError):
                release.Host.current(self.host, 'gateway', 'app.jar')

    def test_gateway_redirect_is_not_readiness(self):
        with patch.object(release.subprocess, 'call', return_value=0), patch.object(
                release.http.client, 'HTTPConnection') as http:
            response = http.return_value.getresponse.return_value
            response.status = 302
            self.assertFalse(release.Host.ready(self.host, 'gateway'))
            response.status = 200
            self.assertTrue(release.Host.ready(self.host, 'gateway'))
            http.assert_called_with('127.0.0.1', 8090, timeout=2)

    def test_incomplete_bundle_fails_before_upload(self):
        with self.assertRaises(RuntimeError):
            release.verify_bundle(self.stage / 'app.jar', self.stage / 'skill-manager.jar')


if __name__ == '__main__':
    unittest.main()
