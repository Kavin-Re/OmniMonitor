#!/bin/sh
# Runs service.sh against stub Android tools. The first calls fail, as they do early in boot.
set -eu
HERE="$(cd "$(dirname "$0")" && pwd)"
T="$(mktemp -d)"
trap 'rm -rf "$T"' EXIT
mkdir "$T/bin" "$T/count"

cat >"$T/lib.sh" <<'STUB'
# later NAME LIMIT: fails for the first LIMIT calls
later() {
  f="$T/count/$1"; n=$(cat "$f" 2>/dev/null || echo 0); echo $((n + 1)) >"$f"; [ "$n" -ge "$2" ]
}
STUB
stub() { { echo '#!/bin/sh'; echo ". $T/lib.sh"; cat; } >"$T/bin/$1"; chmod +x "$T/bin/$1"; }
stub getprop <<'STUB'
later boot 3 || exit 0
case "$1" in sys.boot_completed) echo 1 ;; sys.user.0.ce_available) echo true ;; esac
STUB
stub pm <<'STUB'
later pm 5 || exit 1
[ "$1" = list ] && exit 0
[ "$2" = com.omniguard.shared ]
STUB
stub appops <<'STUB'
later appops 5 || exit 1
echo "$*" >>"$T/appops.log"
STUB
stub settings <<'STUB'
if [ "$1" = get ]; then cat "$T/a11y"; exit; fi
later put 5 || exit 1
[ "$3" = enabled_accessibility_services ] && echo "$4" >"$T/a11y"
exit 0
STUB

export T PATH="$T/bin:$PATH" OMNI_LOG="$T/log" OMNI_WAIT=0
GUARD="com.omniguard.shared/com.omnimonitor.app.feature.lockout.UrlBarGamingWatcherService"
check() { [ "$2" = "$3" ] || { echo "FAIL $1: got '$2', want '$3'"; cat "$T/log"; exit 1; }; }

echo "com.other/.Reader" >"$T/a11y"
sh "$HERE/../service.sh"
check "keeps other services" "$(cat "$T/a11y")" "com.other/.Reader:$GUARD"
check "grants after failures" "$(grep -c 'com.omniguard.shared' "$T/appops.log")" 2

sh "$HERE/../service.sh"
check "adds the watcher once" "$(cat "$T/a11y")" "com.other/.Reader:$GUARD"

echo null >"$T/a11y"
sh "$HERE/../service.sh"
check "starts an empty list" "$(cat "$T/a11y")" "$GUARD"
echo "service.sh: all checks passed"
