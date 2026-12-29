#!/system/bin/sh
# Ensure OmniGuard (sharedPhone or family) UsageStats, Overlay, and Accessibility watcher remain active at boot
for PKG in com.omniguard.shared com.omniguard.app; do
  if pm path "$PKG" >/dev/null 2>&1; then
    A11Y="$PKG/com.omnimonitor.app.feature.lockout.UrlBarGamingWatcherService"
    appops set "$PKG" GET_USAGE_STATS allow 2>/dev/null
    appops set "$PKG" SYSTEM_ALERT_WINDOW allow 2>/dev/null

    CUR=$(settings get secure enabled_accessibility_services 2>/dev/null)
    if [ -z "$CUR" ] || [ "$CUR" = "null" ]; then
      settings put secure enabled_accessibility_services "$A11Y" 2>/dev/null
    elif ! echo "$CUR" | grep -q "$A11Y"; then
      settings put secure enabled_accessibility_services "$CUR:$A11Y" 2>/dev/null
    fi
    settings put secure accessibility_enabled 1 2>/dev/null
  fi
done
