#!/usr/bin/env bash
set -euo pipefail

FLAVOR="${1:-sharedPhone}"
ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
MOD_DIR="$ROOT_DIR/magisk-omniguard"
if [ "$FLAVOR" = "family" ]; then
  GRADLE_TASK=":app-guard:assembleFamilyDebug"
  APK_SRC="$ROOT_DIR/app-guard/build/outputs/apk/family/debug/app-guard-family-debug.apk"
else
  GRADLE_TASK=":app-guard:assembleSharedPhoneDebug"
  APK_SRC="$ROOT_DIR/app-guard/build/outputs/apk/sharedPhone/debug/app-guard-sharedPhone-debug.apk"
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
