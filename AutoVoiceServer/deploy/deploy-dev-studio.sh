#!/usr/bin/env bash
# Run locally from Git Bash or WSL. Only the dev Skill Manager is replaced.
set -euo pipefail
cd "$(dirname "$0")/.."
jar=skill-manager/build/libs/skill-manager.jar
test -s "$jar"
sha=$(sha256sum "$jar" | cut -d' ' -f1)
asset=$(unzip -p "$jar" BOOT-INF/classes/static/skill-manager/index.html | grep -oE 'assets/index-[a-zA-Z0-9_-]+\.js')
[[ $asset =~ ^assets/index-[a-zA-Z0-9_-]+\.js$ ]]
target="${DEV_SSH_USER:-root}@8.153.153.77"
opts=(-o BatchMode=yes -o StrictHostKeyChecking=yes -o ConnectTimeout=12 -o ServerAliveInterval=15 -o ServerAliveCountMax=3)
if [[ -n ${DEV_SSH_IDENTITY:-} ]]; then opts+=(-o IdentitiesOnly=yes -i "$DEV_SSH_IDENTITY"); fi
stage=$(ssh "${opts[@]}" "$target" 'set -e
  grep -Fxq SKILL_MANAGER_URL=http://127.0.0.1:8093 /etc/autovoice-dev/.env
  systemctl is-active --quiet autovoice-dev-skill-manager
  test -s /opt/autovoice-dev/skill-manager/skill-manager.jar
  mkdir -p /opt/autovoice-dev/incoming
  mktemp -d /opt/autovoice-dev/incoming/studio.XXXXXXXX')
[[ $stage =~ ^/opt/autovoice-dev/incoming/studio\.[a-zA-Z0-9]+$ ]]
scp "${opts[@]}" "$jar" "$target:$stage/skill-manager.jar"
ssh "${opts[@]}" "$target" bash -s -- "$stage" "$sha" "$asset" <<'REMOTE'
set -euo pipefail
root=/opt/autovoice-dev
svc=autovoice-dev-skill-manager
live=$root/skill-manager/skill-manager.jar
url=http://127.0.0.1:8093
stage=$1
exec 9>"$root/.studio-deploy.lock"
flock -n 9
grep -Fxq SKILL_MANAGER_URL=http://127.0.0.1:8093 /etc/autovoice-dev/.env
grep -Fxq SKILL_MANAGER_PORT=8093 /etc/autovoice-dev/.env
systemctl show -p ExecStart --value "$svc" | grep -Fq "$live"
test "$(readlink -f "$live")" = "$live"
test "$(df -Pk "$root" | awk 'NR==2 {print $4}')" -gt 1048576
test "$(awk '/^MemAvailable:/ {print $2}' /proc/meminfo)" -gt 262144
printf '%s  %s\n' "$2" "$stage/skill-manager.jar" | sha256sum -c -
curl -fsS --max-time 4 -o /dev/null "$url/skill-manager/index.html"
mkdir -p "$root/backups"
backup=$(mktemp -d "$root/backups/studio-$(date -u +%Y%m%dT%H%M%SZ).XXXXXX")
cp -p "$live" "$backup/skill-manager.jar"
echo "Backup: $backup"
ready() {
  for i in {1..60}; do
    if systemctl is-active --quiet "$svc" && curl -fs --max-time 2 "$url/skill-manager/index.html" -o "$stage/index.html"; then return 0; fi
    sleep 1
  done
  return 1
}
rollback() {
  rc=$?
  trap - EXIT
  if ((rc!=0)); then
    echo "Deployment failed. Restoring $backup" >&2
    cp -p "$backup/skill-manager.jar" "$stage/restore.jar"
    mv -f "$stage/restore.jar" "$live"
    systemctl restart "$svc"
    ready
  fi
  exit "$rc"
}
chmod --reference="$live" "$stage/skill-manager.jar"
chown --reference="$live" "$stage/skill-manager.jar"
trap rollback EXIT
mv -f "$stage/skill-manager.jar" "$live"
systemctl restart "$svc"
ready
grep -Fq "$3" "$stage/index.html"
curl -fsS --max-time 5 "$url/skill-manager/$3" -o "$stage/studio.js"
grep -Fq '#studio' "$stage/studio.js"
test "$(curl -sS --max-time 4 -o /dev/null -w '%{http_code}' "$url/api/admin/studio")" = 401
printf '%s  %s\n' "$2" "$live" | sha256sum -c -
trap - EXIT
echo "Verified $svc $3, admin API protected"
REMOTE
