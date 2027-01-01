#!/usr/bin/env bash
# Checks the four APKs in the given folder: the expected key, and the package and version that the names promise.
# Needs ANDROID_HOME, OMNI_CERT_SHA256 and OMNI_VERSION_CODE. OMNI_VERSION_NAME is checked when it is set.
set -euo pipefail
folder="$1"
fail() { echo "::error::$1"; exit 1; }
hex() { tr -d ':[:space:]' | tr 'A-F' 'a-f'; }

expected="$(printf '%s' "${OMNI_CERT_SHA256:-}" | hex)"
[[ "$expected" =~ ^[0-9a-f]{64}$ ]] || fail "OMNI_CERT_SHA256 must be the SHA-256 fingerprint of the release certificate."
tools="$(ls -d "$ANDROID_HOME"/build-tools/*/ | sort -V | tail -1)"

check() { # file, package
  local apk="$folder/$1" badging certs
  [ -f "$apk" ] || fail "$1 is missing."
  "$tools/apksigner" verify --print-certs "$apk" > /dev/null || fail "$1 has no valid signature."
  # The start of these lines differs: "Signer #1 certificate" before build-tools 37, "V3.0 Signer: certificate" since.
  certs="$("$tools/apksigner" verify --print-certs "$apk" | sed -n 's/^.*certificate SHA-256 digest: //p' | sort -u)"
  [ "$certs" = "$expected" ] || fail "$1 is signed with another key ($certs). Installed apps would refuse the update."
  badging="$("$tools/aapt2" dump badging "$apk")"
  grep "^package: name='$2' versionCode='$OMNI_VERSION_CODE' versionName='${OMNI_VERSION_NAME:-}" <<< "$badging" > /dev/null ||
    fail "$1 is not $2 with version ${OMNI_VERSION_NAME:-*} ($OMNI_VERSION_CODE): $(head -1 <<< "$badging")"
  echo "$1: $2 ${OMNI_VERSION_NAME:-} ($OMNI_VERSION_CODE), signed with the expected key"
}

# AppUpdateManager.apkAssetName expects exactly these app-guard names.
check app-guard-sharedPhone-release.apk com.omniguard.shared
check app-guard-family-release.apk com.omniguard.app
check app-release.apk com.omnimonitor.app
check app-sentinel-release.apk com.omnimonitor.sentinel
