#!/usr/bin/env bash
# Uses the dev workflow's verified host key and bounded retry helper.
upload_runtime() {
  local archive=$1 digest remote path name jobs=() pid failed=0
  digest=$(sha256sum "$archive" | cut -d' ' -f1)
  [[ "$digest" =~ ^[0-9a-f]{64}$ ]] || return 1
  remote="$STAGING_DIR/.upload/rex-$digest"
  retry_ssh_operation 3 30 "Prepare NLU upload" ssh "${SSH_ARGS[@]}" "$TARGET" "install -d -m 700 '$remote'"
  local work
  work=$(mktemp -d)
  split -b 4m -d -a 3 "$archive" "$work/part."
  for path in "$work"/part.*; do
    name=$(basename "$path")
    retry_ssh_operation 4 240 "Upload NLU $name" \
      scp "${SCP_ARGS[@]}" "$path" "$TARGET:$remote/$name" &
    jobs+=("$!")
    if (( ${#jobs[@]} == 4 )); then
      for pid in "${jobs[@]}"; do wait "$pid" || failed=1; done
      (( failed == 0 )) || return 1
      echo "Uploaded through $name"
      jobs=()
    fi
  done
  for pid in "${jobs[@]}"; do wait "$pid" || failed=1; done
  (( failed == 0 )) || return 1
  retry_ssh_operation 2 180 "Verify NLU runtime" ssh "${SSH_ARGS[@]}" "$TARGET" \
    "cd '$STAGING_DIR' && cat '$remote'/part.[0-9][0-9][0-9] > rex-runtime.tar.gz && printf '%s  rex-runtime.tar.gz\n' '$digest' | sha256sum -c -"
}
