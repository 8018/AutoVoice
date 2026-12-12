#!/usr/bin/env bash
# Run from nlu-server on the build host (Python 3.13), never on the ECS.
set -euo pipefail
base=https://www.modelscope.cn/api/v1/models/iic/nlp_deberta_rex-uninlu_chinese-base/repo
mkdir -p snapshot
while read -r digest path; do
  if ! echo "$digest  snapshot/$path" | sha256sum -c --status 2>/dev/null; then
    curl -fsSL --retry 3 --create-dirs "$base?Revision=master&FilePath=$path" -o "snapshot/$path"
  fi
done < snapshot.sha256
(cd snapshot && sha256sum -c ../snapshot.sha256)
python -m pip install --index-url https://download.pytorch.org/whl/cpu torch==2.9.1
python -m pip install -r requirements.txt transformers==4.48.3 einops==0.8.2 onnx==1.23.2 psutil
PYTHONPATH="$PWD/snapshot" python export_model.py snapshot
python -m unittest -v
python benchmark.py rex.ort
tar czf rex-runtime.tar.gz rex.ort tokenizer.json serve.py classifier.py climate.py requirements.txt
