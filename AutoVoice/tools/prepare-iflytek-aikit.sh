#!/usr/bin/env bash
set -euo pipefail

if [[ $# -ne 2 || ( $1 != open && $1 != iflytek ) ]]; then
  echo "Usage: $0 {open|iflytek} <vendor-AIKit.aar>" >&2
  exit 2
fi

libs_dir="$(cd "$(dirname "$0")/.." && pwd)/engine/adapter-iflytek/libs"
case "$1" in
  open) target="$libs_dir/AIKit-wake.aar" ;;
  iflytek) target="$libs_dir/AIKit.aar" ;;
esac

mkdir -p "$libs_dir"
staged="$(mktemp "$libs_dir/.aikit.XXXXXX")"
trap 'rm -f -- "$staged"' EXIT
cp -- "$2" "$staged"
entries="$(unzip -Z1 "$staged")"
prefix=jni/arm64-v8a
wake="$prefix/libef7d69542_v10260_aee.so"
command="$prefix/libeabb2f029_v10170_aee.so"
expected=("$wake")
if [[ $1 == iflytek ]]; then expected+=("$command"); fi

for entry in classes.jar "$prefix/libAIKIT.so" "${expected[@]}"; do
  count="$(grep -Fxc "$entry" <<< "$entries" || true)"
  if [[ $count != 1 ]]; then
    echo "Expected exactly one $entry in $2 (found $count)." >&2
    exit 1
  fi
done
cores="$(grep -Eic '^jni/arm64-v8a/libaikit[^/]*\.so$' <<< "$entries" || true)"
if [[ $cores != 1 ]]; then
  echo "Expected a single arm64 AIKit core in $2 (found $cores)." >&2
  exit 1
fi
plugins="$(grep -Ec '^jni/arm64-v8a/[^/]+_aee\.so$' <<< "$entries" || true)"
if [[ $plugins != ${#expected[@]} ]]; then
  echo "Unexpected arm64 ability plugins for the $1 channel in $2." >&2
  exit 1
fi

mv -f -- "$staged" "$target"
echo "Installed $target. Verify the channel capabilities on the device."
