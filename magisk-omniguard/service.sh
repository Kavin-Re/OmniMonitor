#!/system/bin/sh
# Ensure OmniGuard UsageStats, Overlay, and Accessibility watcher remain active at boot
PKG="com.omniguard.app"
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
