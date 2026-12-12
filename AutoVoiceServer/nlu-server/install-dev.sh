#!/usr/bin/env bash
# Called by dev deployment with a checksum-verified runtime archive.
set -euo pipefail
cd "$(dirname "$0")"
umask 022
root=/opt/autovoice-dev/nlu
archive=rex-runtime.tar.gz
version=$(sha256sum "$archive" | cut -d' ' -f1)
target="$root/$version"
install -d -m 755 "$root" "$target"
tar -xzf "$archive" -C "$target" --no-same-owner
python3.13 -m venv "$root/venv"
"$root/venv/bin/python" -m pip install --no-cache-dir --only-binary=:all: -r "$target/requirements.txt"
install -m 644 autovoice-dev-nlu.service /etc/systemd/system/
systemctl daemon-reload
old=$(readlink "$root/current" || true)
ln -sfn "$target" "$root/current"
if systemctl enable autovoice-dev-nlu && systemctl restart autovoice-dev-nlu; then
  for i in {1..25}; do
    if curl -fsS --max-time 3 -d '{"text":"打开空调"}' http://127.0.0.1:8094/infer | grep -q '"power"'; then
      echo "RexUniNLU ready: $version"
      exit 0
    fi
    sleep 1
  done
fi
systemctl stop autovoice-dev-nlu
if [[ -n "$old" ]]; then
  ln -sfn "$old" "$root/current"
  systemctl start autovoice-dev-nlu
fi
exit 1
