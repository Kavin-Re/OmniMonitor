package com.omnimonitor.app.feature.lockout

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class UrlMatchObservation(
    val browserPackage: String,
    val matchedDomain: String,
    val observedAtUtc: Long
)

object UrlBarGamingWatcher {
    private val BROWSER_PACKAGES = setOf(
        "com.android.chrome",
        "org.mozilla.firefox",
        "com.brave.browser",
        "com.microsoft.emmx",
        "com.opera.browser",
        "com.sec.android.app.sbrowser",
        "com.duckduckgo.mobile.android"
    )

    private val _lastMatch = MutableStateFlow<UrlMatchObservation?>(null)
    val lastMatch: StateFlow<UrlMatchObservation?> = _lastMatch.asStateFlow()

    fun inspectUrlText(browserPackage: String, text: CharSequence?, customDomains: Set<String> = emptySet()): UrlMatchObservation? {
        if (browserPackage !in BROWSER_PACKAGES || text.isNullOrBlank()) return null
        val matched = GamingDomainPack.matchesGamingDomain(text.toString(), customDomains) ?: return null
        return UrlMatchObservation(
            browserPackage = browserPackage,
            matchedDomain = matched,
            observedAtUtc = System.currentTimeMillis()
        ).also { _lastMatch.value = it }
    }
    fun shouldInterceptPackage(pkg: String, lockedPackages: Set<String>, drillMode: Boolean): Boolean {
        if (drillMode || pkg !in lockedPackages) return false
        return !ProtectedPackageGuard.isProtectedStatic(pkg).isProtected
    }
}

class UrlBarGamingWatcherService : AccessibilityService() {
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event ?: return
        val pkg = event.packageName?.toString() ?: return

        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            UrlBarGamingWatcher.shouldInterceptPackage(
                pkg,
                GameLockoutCoordinator.currentlyLockedPackages,
                GameLockoutCoordinator.drillModeEnabled
            )
        ) {
            val intent = android.content.Intent(this, LockedAppActivity::class.java).apply {
                flags = android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                    android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra(LockedAppActivity.EXTRA_PACKAGE_NAME, pkg)
                putExtra(LockedAppActivity.EXTRA_REASON, "Blocked instantly (Accessibility Guard)")
            }
            runCatching { startActivity(intent) }
            return
        }

        val root = rootInActiveWindow ?: return
        scanNodeForUrl(pkg, root)
    }

    private fun scanNodeForUrl(pkg: String, node: AccessibilityNodeInfo) {
        val viewId = node.viewIdResourceName.orEmpty()
        if (viewId.contains("url_bar") || viewId.contains("address") || viewId.contains("omnibox")) {
            UrlBarGamingWatcher.inspectUrlText(pkg, node.text)
            return
        }
        for (i in 0 until node.childCount) {
            node.getChild(i)?.let { scanNodeForUrl(pkg, it) }
        }
    }

    override fun onInterrupt() {}
}
