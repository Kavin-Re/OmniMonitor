#!/usr/bin/env bash
set -euo pipefail

FLAVOR="${1:-sharedPhone}"
ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
MOD_DIR="$ROOT_DIR/magisk-omniguard"
# A debug build is debuggable: anyone with ADB could enter it with run-as. Ship the signed release build only.
for VAR in OMNI_KEYSTORE OMNI_KEYSTORE_PASSWORD OMNI_KEY_ALIAS OMNI_KEY_PASSWORD; do
  if [ -z "${!VAR:-}" ]; then
    echo "Set OMNI_KEYSTORE, OMNI_KEYSTORE_PASSWORD, OMNI_KEY_ALIAS and OMNI_KEY_PASSWORD to sign the release." >&2
    exit 1
  fi
done
if [ "$FLAVOR" = "family" ]; then
  GRADLE_TASK=":app-guard:assembleFamilyRelease"
  APK_SRC="$ROOT_DIR/app-guard/build/outputs/apk/family/release/app-guard-family-release.apk"
else
  GRADLE_TASK=":app-guard:assembleSharedPhoneRelease"
  APK_SRC="$ROOT_DIR/app-guard/build/outputs/apk/sharedPhone/release/app-guard-sharedPhone-release.apk"
fi
OUT_ZIP="$ROOT_DIR/magisk-omniguard/omniguard-magisk.zip"

cd "$ROOT_DIR"
./gradlew "$GRADLE_TASK" --no-daemon

mkdir -p "$MOD_DIR/system/priv-app/OmniGuard"
cp "$APK_SRC" "$MOD_DIR/system/priv-app/OmniGuard/OmniGuard.apk"
chmod +x "$MOD_DIR/service.sh"

cd "$MOD_DIR"
rm -f "$OUT_ZIP"
zip -r "$OUT_ZIP" module.prop service.sh system/
echo "Built Magisk/KernelSU module: $OUT_ZIP"
