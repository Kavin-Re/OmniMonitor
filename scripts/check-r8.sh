#!/usr/bin/env bash
# PrivilegedRunner finds Shizuku.newProcess by name, so R8 must not rename it in any release build.
set -euo pipefail
cd "$(dirname "$0")/.."
failed=0
for mapping in \
  app/build/outputs/mapping/release/mapping.txt \
  app-guard/build/outputs/mapping/sharedPhoneRelease/mapping.txt \
  app-guard/build/outputs/mapping/familyRelease/mapping.txt \
  app-sentinel/build/outputs/mapping/release/mapping.txt; do
  if [ ! -s "$mapping" ]; then
    echo "::error::$mapping is missing. Build the release variants first."
    failed=1
  elif ! sed -n '/^rikka.shizuku.Shizuku -> rikka.shizuku.Shizuku:/,/^[^ #]/p' "$mapping" | grep ' newProcess(.* -> newProcess$' > /dev/null; then
    echo "::error::R8 renamed or removed Shizuku.newProcess in $mapping"
    failed=1
  fi
done
[ "$failed" -eq 0 ] && echo "Shizuku.newProcess is kept in all release builds."
