#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
MOD_DIR="$ROOT_DIR/magisk-omniguard"
APK_SRC="$ROOT_DIR/app-guard/build/outputs/apk/debug/app-guard-debug.apk"
OUT_ZIP="$ROOT_DIR/magisk-omniguard/omniguard-magisk.zip"

cd "$ROOT_DIR"
./gradlew :app-guard:assembleDebug --no-daemon

mkdir -p "$MOD_DIR/system/priv-app/OmniGuard"
cp "$APK_SRC" "$MOD_DIR/system/priv-app/OmniGuard/OmniGuard.apk"
chmod +x "$MOD_DIR/service.sh"

cd "$MOD_DIR"
rm -f "$OUT_ZIP"
zip -r "$OUT_ZIP" module.prop service.sh system/
echo "Built Magisk/KernelSU module: $OUT_ZIP"
