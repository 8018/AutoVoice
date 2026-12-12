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
test -x "$target/python/bin/python3.13"
install -m 644 autovoice-dev-nlu.service /etc/systemd/system/
systemctl daemon-reload
old=
if systemctl is-active --quiet autovoice-dev-nlu; then
  old=$(readlink "$root/current")
fi
ln -sfn "$target" "$root/current"
if systemctl enable autovoice-dev-nlu && systemctl restart autovoice-dev-nlu; then
  for i in {1..12}; do
    if "$target/python/bin/python3.13" -I -B "$target/check_runtime.py"; then
      echo "RexUniNLU ready: $version"
      exit 0
    fi
    sleep 2
  done
fi
systemctl show autovoice-dev-nlu -p ActiveState -p MemoryCurrent -p MemoryPeak -p NRestarts || true
grep -m1 '^flags' /proc/cpuinfo | grep -oE 'avx[^ ]*' || true
systemctl stop autovoice-dev-nlu
if [[ -n "$old" ]]; then
  ln -sfn "$old" "$root/current"
  systemctl start autovoice-dev-nlu
else
  systemctl disable autovoice-dev-nlu
fi
exit 1
