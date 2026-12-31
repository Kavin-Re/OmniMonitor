#!/usr/bin/env bash
# Copies the four release APKs into the given folder. Unsigned builds lose the "-unsigned" part of their names.
set -euo pipefail
cd "$(dirname "$0")/.."
mkdir -p "$1"
for outputs in app/build/outputs/apk/release app-guard/build/outputs/apk/sharedPhone/release \
  app-guard/build/outputs/apk/family/release app-sentinel/build/outputs/apk/release; do
  for apk in "$outputs"/*.apk; do
    cp "$apk" "$1/$(basename "$apk" | sed 's/-unsigned//')"
  done
done
[ "$(ls "$1"/*.apk | wc -l)" -eq 4 ]
