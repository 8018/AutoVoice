#!/usr/bin/env bash
# Sourced by the dev environment job only. No secrets in SSH command lines.
set -euo pipefail
[[ "$HOST" == 8.153.153.77 && "$GITHUB_REF" == refs/heads/dev ]]
client="$(printf '%s' "$CLIENT_IP" | tr -d '\r\n')"
hash="$(printf '%s' "$NEO_HASH" | tr -d '\r\n')"
unset NEO_HASH CLIENT_IP
[[ "$client" =~ ^[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+$ ]]
[[ "$hash" =~ ^\$argon2id\$v=19\$m=[0-9]+,t=[0-9]+,p=[0-9]+\$[A-Za-z0-9+/]+\$[A-Za-z0-9+/]+$ ]]
stage=/opt/autovoice-dev/quality-proxy/incoming
target="$LOGIN@$HOST"
common=(-o BatchMode=yes -o IdentitiesOnly=yes -o StrictHostKeyChecking=yes -o ConnectTimeout=20
        -o ServerAliveInterval=20 -o "UserKnownHostsFile=$dir/hosts" -i "$dir/key")
SSH_ARGS=("${common[@]}" -p "$PORT")
SCP_ARGS=("${common[@]}" -P "$PORT")
source AutoVoiceServer/deploy/ssh-retry.sh
source AutoVoiceServer/deploy/upload-release-chunks.sh
mkdir -p "$RUNNER_TEMP/autovoice-ssh"
if ! "${remote[@]}" "test -x /opt/autovoice-dev/quality-proxy/caddy-2.11.9"; then
  curl -fLsS --retry 3 --max-time 150 -o "$RUNNER_TEMP/caddy.tar.gz" \
    https://github.com/caddyserver/caddy/releases/download/v2.11.9/caddy_2.11.9_linux_amd64.tar.gz
  echo "5b8cb7faf8726a2028ad96a66e54e6e81e8f361bc6175e5d22bbd997cc5177fb  $RUNNER_TEMP/caddy.tar.gz" | sha256sum -c -
  upload_release_chunks "$target" "$stage" "$RUNNER_TEMP/caddy.tar.gz"
fi
upload_release_chunks "$target" "$stage" AutoVoiceServer/deploy/quality.Caddyfile AutoVoiceServer/deploy/install-quality-https.sh
printf '%s\n%s\n' "$client" "$hash" | "${remote[@]}" "bash '$stage/install-quality-https.sh'"
# The hosted runner is deliberately outside the operator's IP allowlist.
status="$(curl -sS --max-time 20 -o /dev/null -w '%{http_code}' "https://$HOST/telemetry/")"
test "$status" = 404
peer="$(curl -fsS --max-time 15 -H 'X-Forwarded-For: 192.0.2.1' "https://$HOST/dev-client-ip")"
python3 -c 'import ipaddress,sys; ip=ipaddress.IPv4Address(sys.stdin.read().strip()); sys.exit(0 if ip.is_global else 1)' <<< "$peer"
echo "Public IP TLS certificate trusted, non-operator access denied."
