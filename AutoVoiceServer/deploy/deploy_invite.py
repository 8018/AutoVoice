"""Stage and activate an existing invite-only dev installation. Python 3.6+ on host."""
import fcntl
import hashlib
import http.client
import io
import json
import os
from pathlib import Path
import re
import shutil
import signal
import socket
import subprocess
import sys
import tempfile
import time
import zipfile


SERVICES = (('skills', 'skill-manager.jar', 8093), ('gateway', 'app.jar', 8090),
            ('tts', 'tts-server.jar', 8092))
EXPECTED = {name: {'server.address': '127.0.0.1', 'server.port': str(port)}
            for name, _, port in SERVICES}
EXPECTED['gateway'].update({
    'autovoice.invite.enabled': 'true',
    'autovoice.skill-manager.url': 'http://127.0.0.1:8093',
    'autovoice.tts.remote-url': 'http://127.0.0.1:8092/tts',
    'autovoice.invite.db-path': '/var/lib/av-invite/auth/invites.sqlite',
    'autovoice.telemetry.db-path': '/var/lib/av-invite/telemetry/telemetry.sqlite',
})
EXPECTED['skills'].update({
    'autovoice.skill-manager.db-path': '/var/lib/av-invite/skills/skills-r4.sqlite',
    'autovoice.skill-manager.gateway-webhook-url': 'http://127.0.0.1:8090',
})
EXPECTED['tts']['autovoice.invite.enabled'] = 'true'


def require(ok, message):
    if not ok:
        raise RuntimeError(message)


def digest(path):
    result = hashlib.sha256()
    with path.open('rb') as src:
        for block in iter(lambda: src.read(1024 * 1024), b''):
            result.update(block)
    return result.hexdigest()


def verify_bundle(app, manager):
    with zipfile.ZipFile(app) as gateway, zipfile.ZipFile(manager) as skills:
        for module in ('speech-classic', 'speech-qwen-omni', 'llm', 'asr-gateway'):
            require('BOOT-INF/lib/' + module + '.jar' in gateway.namelist(), 'Missing ' + module)
        with zipfile.ZipFile(io.BytesIO(gateway.read('BOOT-INF/lib/telemetry-plain.jar'))) as web:
            for jar, prefix in ((web, 'static/telemetry/'), (skills, 'BOOT-INF/classes/static/skill-manager/')):
                require(jar.read(prefix + 'index.html') and any(
                    name.startswith(prefix + 'assets/') and name.endswith('.js') for name in jar.namelist()),
                    'Missing embedded Web application')


def manifest(sha, directory):
    return {'commit': sha, 'sha256': {jar: digest(directory / jar) for _, jar, _ in SERVICES}}


def prepare(sha, files):
    require(len(files) == len(SERVICES) and re.fullmatch('[0-9a-f]{40}', sha), 'Invalid dev build inputs')
    paths = {path.name: path for path in files}
    require(set(paths) == {jar for _, jar, _ in SERVICES}, 'Expected all three dev JARs')
    verify_bundle(paths['app.jar'], paths['skill-manager.jar'])
    print(json.dumps({'commit': sha, 'sha256': {name: digest(path) for name, path in paths.items()}}))


def replace(source, target):
    # Never truncate an open JAR. A JVM may still be loading classes from the old inode.
    with tempfile.NamedTemporaryFile(dir=str(target.parent), delete=False) as tmp:
        temp = Path(tmp.name)
    try:
        shutil.copyfile(source, temp)
        temp.chmod(0o644)
        require(digest(source) == digest(temp), 'Copy verification failed')
        os.replace(temp, target)
    finally:
        if temp.exists():
            temp.unlink()


class Host:
    def __init__(self, root):
        self.root = root
        self.base = root / 'opt/av-invite'
        self.config = root / 'etc/av-invite'
        self.checkpoint = root / 'var/lib/av-invite/gateway/gateway-state/skill-checkpoint.json'

    def databases(self):
        return [self.root / value.lstrip('/') for props in EXPECTED.values()
                for key, value in props.items() if key.endswith('.db-path')]

    def current(self, unit, jar):
        service = 'av-invite-' + unit
        require(subprocess.check_output(['systemctl', 'show', '-p', 'Slice', '--value', service]).strip()
                == b'autovoice.slice', 'Missing resource isolation for ' + service)
        pid = int(subprocess.check_output(['systemctl', 'show', '-p', 'MainPID', '--value', service]))
        require(pid > 0, 'Inactive ' + service)
        args = (self.root / 'proc' / str(pid) / 'cmdline').read_bytes().split(b'\0')
        path = Path(os.fsdecode(args[args.index(b'-jar') + 1]))
        require(path.name == jar and path.parent.parent == self.base and path.resolve() == path
                and path.parent.name not in ('backups', 'incoming'), 'Unexpected JAR for ' + service)
        return path.parent

    def capacity(self):
        mem = (self.root / 'proc/meminfo').read_text()
        kib = int(re.search(r'^MemAvailable:\s+(\d+)', mem, re.M).group(1))
        required = 1024 ** 3 + sum(db.stat().st_size for db in self.databases())
        require(kib >= 262144 and shutil.disk_usage(self.base).free >= required, 'Insufficient host capacity')

    def ready(self, unit):
        service = 'av-invite-' + unit
        if subprocess.call(['systemctl', 'is-active', '--quiet', service]):
            return False
        port = next(p for name, _, p in SERVICES if name == unit)
        try:
            if unit == 'gateway':
                conn = http.client.HTTPConnection('127.0.0.1', port, timeout=2)
                try:
                    conn.request('GET', '/health/ready')
                    return conn.getresponse().status == 200
                finally:
                    conn.close()
            with socket.create_connection(('127.0.0.1', port), timeout=1):
                return True
        except (OSError, http.client.HTTPException):
            return False

    def restart(self, unit):
        subprocess.run(['systemctl', 'restart', 'av-invite-' + unit], check=True, timeout=45)
        deadline = time.monotonic() + 60
        while time.monotonic() < deadline:
            if self.ready(unit):
                return
            time.sleep(1)
        raise RuntimeError('Readiness timeout for ' + unit)

    def check_config(self):
        require((self.config / 'active').is_file(), 'Missing invite installation marker')
        for unit, props in EXPECTED.items():
            lines = (self.config / (unit + '.properties')).read_text(encoding='utf-8').splitlines()
            for key, value in props.items():
                entries = [s.strip() for s in lines if re.match(r'^\s*' + re.escape(key) + r'[\s:=]', s)]
                require(entries == [key + '=' + value], 'Unexpected {} setting {}'.format(unit, key))

    def snapshot(self):
        require(not self.checkpoint.is_symlink() and self.checkpoint.stat().st_mode & 0o777 == 0o600, 'Unexpected checkpoint permissions')
        state = json.loads(self.checkpoint.read_text())
        require(isinstance(state['sequence'], int) and isinstance(state['revokedThrough'], dict),
                'Invalid checkpoint')
        return state

    def backup(self, sha, live, before):
        directory = self.base / 'backups'
        directory.mkdir(mode=0o700, exist_ok=True)
        backup = Path(tempfile.mkdtemp(prefix='pre-' + sha + '-', dir=str(directory)))
        for _, jar, _ in SERVICES:
            shutil.copyfile(live / jar, backup / jar)
        require(manifest(sha, live) == manifest(sha, backup), 'JAR backup mismatch')
        (backup / 'before.json').write_text(json.dumps(before))
        for db in self.databases():
            target = backup / db.name
            subprocess.run(['sqlite3', '-readonly', str(db), '.timeout 5000', ".backup '{}'".format(target)],
                           check=True, timeout=30)
            # A completed online backup is standalone. Validate that copy without
            # creating WAL sidecars or treating a missing destination as an empty DB.
            require(target.is_file() and target.stat().st_size, 'Missing SQLite backup')
            result = subprocess.check_output(['sqlite3', '-readonly', target.as_uri() + '?immutable=1',
                                              'PRAGMA quick_check;'], timeout=30)
            require(result.strip() == b'ok', 'SQLite backup failed verification')
        print('Verified backup', backup, flush=True)
        return backup

    def activate(self, sha, stage):
        # The default-branch workflow may still upload under the previous staging root.
        allowed = (self.base / 'incoming' / sha, self.root / 'opt/autovoice-dev/incoming' / sha)
        require(re.fullmatch('[0-9a-f]{40}', sha) and stage in allowed and stage.resolve() == stage,
                'Unexpected staging directory')
        self.check_config()
        paths = {self.current(unit, jar) for unit, jar, _ in SERVICES}
        require(len(paths) == 1, 'Mixed installations')
        live = paths.pop()
        for path in self.databases() + [base / jar for base in (stage, live) for _, jar, _ in SERVICES]:
            require(path.is_file() and not path.is_symlink() and path.stat().st_size, 'Missing ' + path.name)
        for unit, _, _ in SERVICES:
            require(self.ready(unit), 'Unhealthy ' + unit)
        expected = json.loads((stage / 'release.json').read_text())
        require(manifest(sha, stage) == expected, 'Wrong commit or corrupt release')
        self.capacity()
        before = self.snapshot()
        backup = self.backup(sha, live, before)
        attempted = []
        try:
            for unit, jar, _ in SERVICES:
                replace(stage / jar, live / jar)
                attempted.append((unit, jar))
                self.restart(unit)
            require(manifest(sha, live) == expected, 'Installed JAR mismatch')
            for unit, jar, _ in SERVICES:
                require(self.ready(unit) and self.current(unit, jar) == live, 'Unhealthy ' + unit)
            self.check_config()
            after = self.snapshot()
            require(after['sequence'] >= before['sequence'] and all(
                after['revokedThrough'].get(key, -1) >= rev for key, rev in before['revokedThrough'].items())
                and (after['sequence'] != before['sequence'] or all(
                    after[key] == before[key] for key in ('hash', 'bindings', 'releaseId'))),
                'Gateway checkpoint regressed or changed identity')
            (backup / 'after.json').write_text(json.dumps(after))
            (backup / 'release.json').write_text(json.dumps(expected))
        except BaseException:
            # Keep SQLite writes and revocations. Never copy the previous checkpoint back.
            failed = []
            for unit, jar in attempted:
                try:
                    replace(backup / jar, live / jar)
                    self.restart(unit)
                except Exception:
                    failed.append(unit)
            require(not failed, 'Manual rollback required for ' + ', '.join(failed))
            raise
        return backup


if __name__ == '__main__':
    mode, commit, *args = sys.argv[1:]
    if mode == 'prepare':
        prepare(commit, list(map(Path, args)))
    else:
        require(mode == 'activate' and os.geteuid() == 0 and len(args) == 1, 'Invalid activation')
        os.umask(0o077)
        host = Host(Path('/'))
        with (host.base / '.deploy.lock').open('a') as lock:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            # Complete activation or rollback even if the SSH channel disappears.
            signal.signal(signal.SIGHUP, signal.SIG_IGN)
            stage = Path(args[0])
            host.activate(commit, stage)
            # Only remove this upload after successful verification. Keep backups.
            shutil.rmtree(stage)
            print('Activated av-invite', commit)
