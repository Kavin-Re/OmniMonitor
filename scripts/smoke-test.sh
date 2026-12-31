#!/usr/bin/env bash
# Installs the four release APKs in the given folder on the connected emulator, starts each one, and fails on a crash.
# R8 problems show up only here, because the unit tests run without R8.
set -euo pipefail
folder="$1"
failed=0

smoke() { # file, package
  echo "== $2"
  adb install -r "$folder/$1" > /dev/null
  adb logcat -b all -c || true
  adb shell monkey -p "$2" -c android.intent.category.LAUNCHER 1 > /dev/null
  sleep 20
  adb logcat -b crash -d > crash.txt
  if grep -F "$2" crash.txt > /dev/null || [ -z "$(adb shell pidof "$2" | tr -d '\r')" ]; then
    echo "::error::$2 crashed or stopped after its start"
    cat crash.txt
    adb logcat -d -t 300
    failed=1
  fi
  adb uninstall "$2" > /dev/null
}

smoke app-guard-sharedPhone-release.apk com.omniguard.shared
smoke app-guard-family-release.apk com.omniguard.app
smoke app-release.apk com.omnimonitor.app
smoke app-sentinel-release.apk com.omnimonitor.sentinel
exit "$failed"
