#!/usr/bin/env bash
# Signs every APK of the first folder into the second one, under the same name.
# Needs ANDROID_HOME, OMNI_KEYSTORE, OMNI_KEYSTORE_PASSWORD, OMNI_KEY_ALIAS and OMNI_KEY_PASSWORD.
set -euo pipefail
from="$1"
to="$2"
tools="$(ls -d "$ANDROID_HOME"/build-tools/*/ | sort -V | tail -1)"
work="$(mktemp -d)"
mkdir -p "$to"
for apk in "$from"/*.apk; do
  name="$(basename "$apk")"
  # Phones with 16 KB memory pages need native libraries to start on such a page.
  "$tools/zipalign" -f -P 16 4 "$apk" "$work/$name"
  "$tools/apksigner" sign --ks "$OMNI_KEYSTORE" --ks-pass env:OMNI_KEYSTORE_PASSWORD \
    --ks-key-alias "$OMNI_KEY_ALIAS" --key-pass env:OMNI_KEY_PASSWORD \
    --v4-signing-enabled false --out "$to/$name" "$work/$name"
done
