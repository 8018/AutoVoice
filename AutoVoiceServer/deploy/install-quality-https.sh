#!/usr/bin/env bash
# Run on the dev host with the two protected environment values on stdin.
set -euo pipefail
umask 077
base=/opt/autovoice-dev/quality-proxy
unit=autovoice-dev-quality-https.service
unitfile="/etc/systemd/system/$unit"
conf=/etc/autovoice-dev/quality-https
bin="$base/caddy-2.11.9"
[[ "$(systemctl show autovoice-dev-gateway.service -p WorkingDirectory --value)" == /opt/autovoice-dev ]]
[[ "$(uname -m)" == x86_64 ]]
IFS= read -r client
IFS= read -r hash
[[ "$client" =~ ^[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+$ ]]
[[ "$hash" =~ ^\$argon2id\$v=19\$m=[0-9]+,t=[0-9]+,p=[0-9]+\$[A-Za-z0-9+/]+\$[A-Za-z0-9+/]+$ ]]
if [[ ! -x "$bin" ]]; then
  cd "$base/incoming"
  echo '5b8cb7faf8726a2028ad96a66e54e6e81e8f361bc6175e5d22bbd997cc5177fb  caddy.tar.gz' | sha256sum -c -
  tar -xOzf caddy.tar.gz caddy > "$bin.new"
  chmod 0755 "$bin.new"
  mv -f "$bin.new" "$bin"
fi
chmod 0755 "$base"
install -d -m 0700 "$conf"
[[ ! -f "$unitfile" ]] || grep -qx '# Managed AutoVoice dev HTTPS' "$unitfile"
install -m 0644 "$base/incoming/quality.Caddyfile" "$base/Caddyfile.next"
QUALITY_CLIENT="$client" QUALITY_HASH="$hash" "$bin" validate --adapter caddyfile --config "$base/Caddyfile.next" >/dev/null 2>&1
printf 'QUALITY_CLIENT=%s\nQUALITY_HASH=%s\n' "$client" "$hash" > "$conf/access.next"
unset client hash
cat > "$conf/service.next" <<'UNIT'
# Managed AutoVoice dev HTTPS
[Unit]
Description=AutoVoice dev private telemetry HTTPS
Wants=network-online.target
After=network-online.target

[Service]
DynamicUser=yes
StateDirectory=autovoice-dev-https
Environment=HOME=/var/lib/autovoice-dev-https
Environment=XDG_DATA_HOME=/var/lib/autovoice-dev-https/data
Environment=XDG_CONFIG_HOME=/var/lib/autovoice-dev-https/config
EnvironmentFile=/etc/autovoice-dev/quality-https/access
ExecStart=/opt/autovoice-dev/quality-proxy/caddy-2.11.9 run --adapter caddyfile --config /opt/autovoice-dev/quality-proxy/Caddyfile
Restart=on-failure
RestartSec=10
AmbientCapabilities=CAP_NET_BIND_SERVICE
CapabilityBoundingSet=CAP_NET_BIND_SERVICE
NoNewPrivileges=true
PrivateTmp=true
ProtectHome=true
ProtectSystem=strict
UMask=0077

[Install]
WantedBy=multi-user.target
UNIT
rollback() {
  trap - ERR
  if [[ -f "$conf/service.previous" ]]; then
    install -m 0644 "$conf/service.previous" "$unitfile"
    install -m 0600 "$conf/access.previous" "$conf/access"
    install -m 0644 "$conf/config.previous" "$base/Caddyfile"
    systemctl daemon-reload
    systemctl restart "$unit"
  else
    systemctl disable --now "$unit" || true
  fi
  echo "HTTPS activation failed; gateway was not modified." >&2
  exit 1
}
if [[ -f "$unitfile" ]] && systemctl is-active -q "$unit"; then
  cp "$unitfile" "$conf/service.previous"
  cp "$conf/access" "$conf/access.previous"
  cp "$base/Caddyfile" "$conf/config.previous"
fi
trap rollback ERR
install -m 0644 "$conf/service.next" "$unitfile"
mv -f "$conf/access.next" "$conf/access"
mv -f "$base/Caddyfile.next" "$base/Caddyfile"
systemctl daemon-reload
systemctl enable "$unit"
systemctl restart "$unit"
# IP literals send no SNI. Validate both the certificate and the login challenge.
for i in {1..60}; do
  code="$(curl --noproxy '*' --connect-to 8.153.153.77:443:127.0.0.1:443 --max-time 4 -s -o /dev/null -w '%{http_code}' https://8.153.153.77/telemetry/ || true)"
  if [[ "$code" == 401 ]]; then
    echo "Local HTTPS login challenge and certificate verified."
    exit 0
  fi
  sleep 4
done
echo "Certificate or login challenge not ready (HTTP $code)." >&2
journalctl --no-pager -u "$unit" -n 60 -o cat | python3 -c '
import json,sys
for line in sys.stdin:
    try: event=json.loads(line)
    except ValueError: continue
    if event.get("level") in ("error","warn"):
        print(event.get("msg","")[:80],event.get("status",""),str(event.get("error","")).split(" - ")[0][:100])
' || true
rollback
