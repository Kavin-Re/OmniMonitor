#!/system/bin/sh
# Keeps Usage Access, overlay and the accessibility watcher granted for OmniGuard after every boot.
# late_start services run before the package manager and user storage are ready, so wait and then retry.
MODDIR="${0%/*}"
LOG="${OMNI_LOG:-$MODDIR/service.log}"
WAIT="${OMNI_WAIT:-2}"
TRIES="${OMNI_TRIES:-150}"

log() { echo "$(date '+%Y-%m-%d %H:%M:%S') $*" >>"$LOG"; }

retry() {
  n=0
  until "$@" >/dev/null 2>>"$LOG"; do
    n=$((n + 1))
    if [ "$n" -ge 20 ]; then
      log "gave up: $*"
      return 1
    fi
    sleep "$WAIT"
  done
}

: >"$LOG"
n=0
until [ "$(getprop sys.boot_completed)" = "1" ] && [ "$(getprop sys.user.0.ce_available)" = "true" ]; do
  n=$((n + 1))
  if [ "$n" -ge "$TRIES" ]; then
    # The phone may still be locked after a reboot. The package manager works by now, so go on.
    log "user storage still locked after waiting"
    [ "$(getprop sys.boot_completed)" = "1" ] && break
    exit 1
  fi
  sleep "$WAIT"
done

# "pm list" answers only once the package manager is up. A missing package is then a real answer.
retry pm list packages android

for PKG in com.omniguard.shared com.omniguard.app; do
  pm path "$PKG" >/dev/null 2>&1 || continue
  A11Y="$PKG/com.omnimonitor.app.feature.lockout.UrlBarGamingWatcherService"
  retry appops set "$PKG" GET_USAGE_STATS allow
  retry appops set "$PKG" SYSTEM_ALERT_WINDOW allow

  if CUR="$(settings get secure enabled_accessibility_services 2>>"$LOG")"; then
    case ":$CUR:" in
      "::" | ":null:") retry settings put secure enabled_accessibility_services "$A11Y" ;;
      *":$A11Y:"*) ;;
      *) retry settings put secure enabled_accessibility_services "$CUR:$A11Y" ;;
    esac
    retry settings put secure accessibility_enabled 1
  else
    # Never write a list we could not read: that would switch off the user's other services.
    log "could not read accessibility services for $PKG"
  fi
  log "applied to $PKG"
done
