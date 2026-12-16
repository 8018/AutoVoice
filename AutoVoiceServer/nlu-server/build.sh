#!/usr/bin/env bash
# Run from nlu-server on the build host (Python 3.13), never on the ECS.
set -euo pipefail
base=https://www.modelscope.cn/api/v1/models/iic/nlp_deberta_rex-uninlu_chinese-base/repo
mkdir -p snapshot
download_weights() {
  # Long single transfers from ModelScope can be cut short on hosted runners.
  local size=393038241 chunk=8388608 start end
  local tmp
  tmp=$(mktemp -d)
  for ((start=0; start<size; start+=chunk)); do
    end=$((start+chunk-1))
    if ((end>=size)); then end=$((size-1)); fi
    printf '%012d %d %d\n' "$start" "$start" "$end"
  done | xargs -P 4 -n 3 bash -ec '
    url=$1 dir=$2 part=$3 first=$4 last=$5
    for attempt in 1 2 3 4; do
      if curl -fsSL --connect-timeout 20 --max-time 180 \
           --range "$first-$last" --max-filesize "$((last-first+1))" \
           "$url" -o "$dir/$part" && [[ $(wc -c < "$dir/$part") == "$((last-first+1))" ]]; then
        exit 0
      fi
      sleep "$((attempt*2))"
    done
    exit 1
  ' _ "$1" "$tmp"
  LC_ALL=C cat "$tmp"/[0-9]* > snapshot/pytorch_model.bin
}
while read -r digest path; do
  if ! echo "$digest  snapshot/$path" | sha256sum -c --status 2>/dev/null; then
    url="$base?Revision=master&FilePath=$path"
    if [[ "$path" == pytorch_model.bin ]]; then
      download_weights "$url"
    else
      curl -fsSL --retry 4 --retry-all-errors --max-time 90 --create-dirs "$url" -o "snapshot/$path"
    fi
  fi
done < snapshot.sha256
(cd snapshot && sha256sum -c ../snapshot.sha256)
python -m pip install --index-url https://download.pytorch.org/whl/cpu torch==2.9.1
python -m pip install -r requirements.txt transformers==4.48.3 einops==0.8.2 onnx==1.23.2 psutil
PYTHONPATH="$PWD/snapshot" python export_model.py snapshot
python -m unittest -v
python benchmark.py rex.ort
# Include a relocatable interpreter. ECS needs neither pip nor a system Python upgrade.
python -m pip install uv==0.9.18
export UV_PYTHON_INSTALL_DIR="$PWD/managed"
uv python install 3.13 --no-bin
runtime=$(uv python find --managed-python 3.13)
mkdir -p bundle
cp -a "$(dirname "$(dirname "$runtime")")" bundle/python
cp rex.ort tokenizer.json serve.py classifier.py climate.py check_runtime.py bundle/
python -m pip install --no-compile --only-binary=:all: --target bundle/python/lib/python3.13/site-packages -r requirements.txt
(
  cd bundle
  python/bin/python3.13 -B - <<'PY'
from threading import Thread
from classifier import Classifier
from serve import Handler, NluServer, SerialModel
from check_runtime import check

with NluServer(("127.0.0.1", 0), Handler) as server:
    server.model = SerialModel(Classifier())
    Thread(target=server.serve_forever, daemon=True).start()
    try:
        check(f"http://127.0.0.1:{server.server_port}")
    finally:
        server.shutdown()
PY
  tar czf ../rex-runtime.tar.gz python rex.ort tokenizer.json serve.py classifier.py climate.py check_runtime.py
)
