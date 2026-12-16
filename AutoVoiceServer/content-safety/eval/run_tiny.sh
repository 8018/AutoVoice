#!/usr/bin/env bash
# Run from the repository root on a systemd user session with cgroup v2.
set -euo pipefail
export OPENBLAS_NUM_THREADS=1 OMP_NUM_THREADS=1 TOKENIZERS_PARALLELISM=false
run_limited() {
    systemd-run --user --scope --quiet -p MemoryMax=2G -p MemorySwapMax=0 \
        -p CPUQuota=200% taskset -c "${SAFETY_CPUS:-0,2}" python3 -u "$@"
}
for model in fp32 int8; do
    run_limited AutoVoiceServer/content-safety/eval/bench_tiny.py "$model"
done
run_limited AutoVoiceServer/content-safety/eval/contrast_tiny.py
run_limited AutoVoiceServer/content-safety/eval/paired_replay.py
python3 AutoVoiceServer/content-safety/eval/compare_tiny.py
