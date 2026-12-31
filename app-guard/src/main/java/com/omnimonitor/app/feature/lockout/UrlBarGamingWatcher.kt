package com.omnimonitor.app.feature.lockout

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class UrlMatchObservation(
    val browserPackage: String,
    val matchedDomain: String,
    val observedAtUtc: Long,
    val observedAtElapsedMs: Long = safeElapsedRealtime()
) {
    companion object {
        internal fun safeElapsedRealtime(): Long =
            runCatching { android.os.SystemClock.elapsedRealtime() }.getOrDefault(0L)
    }
}

object UrlBarGamingWatcher {
    val BROWSER_PACKAGES = setOf(
        "com.android.chrome",
        "com.chrome.beta",
        "com.chrome.dev",
        "org.mozilla.firefox",
        "org.mozilla.fenix",
        "org.mozilla.focus",
        "com.brave.browser",
        "com.microsoft.emmx",
        "com.opera.browser",
        "com.opera.gx",
        "com.sec.android.app.sbrowser",
        "com.sec.android.app.sbrowser.beta",
        "com.duckduckgo.mobile.android",
        "com.mi.globalbrowser",
        "com.android.browser",
        "com.vivaldi.browser",
        "com.kiwibrowser.browser",
        "com.yandex.browser",
        "org.torproject.torbrowser",
        "com.google.android.googlequicksearchbox"
    )

    private val DOMAIN_OR_URL_REGEX = Regex("^(https?://)?[a-z0-9-]+(\\.[a-z]{2,})+(/.*)?$", RegexOption.IGNORE_CASE)

    private val _lastMatch = MutableStateFlow<UrlMatchObservation?>(null)
    val lastMatch: StateFlow<UrlMatchObservation?> = _lastMatch.asStateFlow()

    @Volatile
    var interactiveWindowPackages: Set<String> = emptySet()

    @Volatile
    var blockYoutubeShortsEnabled: Boolean = false

    fun loadShortsBlockingPref(context: android.content.Context): Boolean {
        val enabled = context.getSharedPreferences("omni_url_watcher_prefs", android.content.Context.MODE_PRIVATE)
            .getBoolean("block_youtube_shorts", false)
        blockYoutubeShortsEnabled = enabled
        return enabled
    }

    fun setShortsBlockingEnabled(context: android.content.Context, enabled: Boolean) {
        blockYoutubeShortsEnabled = enabled
        context.getSharedPreferences("omni_url_watcher_prefs", android.content.Context.MODE_PRIVATE)
            .edit().putBoolean("block_youtube_shorts", enabled).apply()
    }

    fun inspectUrlText(
        browserPackage: String,
        text: CharSequence?,
        customDomains: Set<String> = emptySet(),
        elapsedMs: Long = UrlMatchObservation.safeElapsedRealtime()
    ): UrlMatchObservation? {
        if (browserPackage !in BROWSER_PACKAGES || text.isNullOrBlank()) return null
        val matched = GamingDomainPack.matchesGamingDomain(text.toString(), customDomains)
            ?: SharedAppSessionManager.matchesSharedWebDomain(text.toString())
        if (matched == null) {
            val prev = _lastMatch.value
            if (prev?.browserPackage == browserPackage) {
                val trimmed = text.toString().trim()
                val looksLikeNavigatedUrl = !trimmed.contains(' ') && DOMAIN_OR_URL_REGEX.matches(trimmed)
                val graceExpired = elapsedMs - prev.observedAtElapsedMs > 15_000L
                if (looksLikeNavigatedUrl || graceExpired) {
                    _lastMatch.value = null
                }
            }
            return null
        }
        return UrlMatchObservation(
            browserPackage = browserPackage,
            matchedDomain = matched,
            observedAtUtc = System.currentTimeMillis(),
            observedAtElapsedMs = elapsedMs
        ).also { _lastMatch.value = it }
    }
    fun shouldInterceptPackage(
        pkg: String,
        lockedPackages: Set<String>,
        drillMode: Boolean,
        selfPackage: String = "com.omniguard.app"
    ): Boolean {
        if (drillMode || pkg !in lockedPackages) return false
        return !ProtectedPackageGuard.isProtectedStatic(pkg, selfPackage = selfPackage).isProtected
    }

    fun isServiceEnabled(context: android.content.Context): Boolean {
        val am = context.getSystemService(android.content.Context.ACCESSIBILITY_SERVICE)
            as? android.view.accessibility.AccessibilityManager
        val enabledList = runCatching {
            am?.getEnabledAccessibilityServiceList(android.accessibilityservice.AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
        }.getOrNull().orEmpty()
        if (enabledList.any { it.resolveInfo?.serviceInfo?.packageName == context.packageName }) {
            return true
        }
        val flat = runCatching {
            android.provider.Settings.Secure.getString(
                context.contentResolver,
                android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            )
        }.getOrNull().orEmpty()
        return flat.contains("${context.packageName}/")
    }
}

class UrlBarGamingWatcherService : AccessibilityService() {
    companion object {
        @Volatile
        private var activeInstance: UrlBarGamingWatcherService? = null

        fun launchOrGoHome(intent: android.content.Intent): Boolean {
            val svc = activeInstance ?: return false
            val started = runCatching {
                if (android.os.Build.VERSION.SDK_INT >= 34) {
                    val opts = android.app.ActivityOptions.makeBasic().apply {
                        setPendingIntentBackgroundActivityStartMode(
                            android.app.ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                        )
                    }.toBundle()
                    svc.startActivity(intent, opts)
                } else {
                    svc.startActivity(intent)
                }
                true
            }.getOrDefault(false)
            if (!started) {
                svc.showAccessibilityOverlayShield(
                    intent.getStringExtra(LockedAppActivity.EXTRA_REASON) ?: "App paused by OmniGuard"
                )
                svc.performGlobalAction(GLOBAL_ACTION_HOME)
            }
            return true
        }
    }

    private var accessibilityShieldView: android.view.View? = null

    private fun showAccessibilityOverlayShield(reasonText: String) {
        val wm = getSystemService(WINDOW_SERVICE) as? android.view.WindowManager ?: return
        val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
        mainHandler.post {
            runCatching {
                accessibilityShieldView?.let { existing ->
                    runCatching { wm.removeViewImmediate(existing) }
                    accessibilityShieldView = null
                }
                val container = android.widget.LinearLayout(this).apply {
                    orientation = android.widget.LinearLayout.VERTICAL
                    gravity = android.view.Gravity.CENTER
                    setBackgroundColor(android.graphics.Color.parseColor("#EE10141C"))
                    setPadding(64, 64, 64, 64)
                }
                val title = android.widget.TextView(this).apply {
                    text = "OmniGuard Focus Pause"
                    setTextColor(android.graphics.Color.WHITE)
                    textSize = 20f
                    gravity = android.view.Gravity.CENTER
                }
                val body = android.widget.TextView(this).apply {
                    text = reasonText
                    setTextColor(android.graphics.Color.LTGRAY)
                    textSize = 14f
                    gravity = android.view.Gravity.CENTER
                    setPadding(0, 24, 0, 36)
                }
                val homeBtn = android.widget.Button(this).apply {
                    text = "Return Home"
                    setOnClickListener {
                        performGlobalAction(GLOBAL_ACTION_HOME)
                        runCatching { wm.removeViewImmediate(container) }
                        if (accessibilityShieldView === container) accessibilityShieldView = null
                    }
                }
                container.addView(title)
                container.addView(body)
                container.addView(homeBtn)
                val params = android.view.WindowManager.LayoutParams(
                    android.view.WindowManager.LayoutParams.MATCH_PARENT,
                    android.view.WindowManager.LayoutParams.MATCH_PARENT,
                    android.view.WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    android.view.WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                    android.graphics.PixelFormat.TRANSLUCENT
                )
                wm.addView(container, params)
                accessibilityShieldView = container
                mainHandler.postDelayed({
                    if (accessibilityShieldView === container) {
                        runCatching { wm.removeViewImmediate(container) }
                        accessibilityShieldView = null
                    }
                }, 2_800L)
            }
        }
    }

    private val serviceScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO
    )
    private var lastTamperLogMs: Long = 0L
    private val windowClassByPackage = mutableMapOf<String, String>()
    private val destructiveTermsCache = mutableMapOf<String, Set<String>>()
    private var lastInterceptedPkg: String? = null
    private var lastInterceptedAtMs: Long = 0L
    private var lastShortsBackAtMs: Long = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        activeInstance = this
        UrlBarGamingWatcher.loadShortsBlockingPref(applicationContext)
    }

    override fun onDestroy() {
        if (activeInstance === this) activeInstance = null
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main).run { }
        serviceScope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event ?: return
        val pkg = event.packageName?.toString() ?: return
        if (pkg == applicationContext.packageName) return

        val watchedSystemPkgs = setOf(
            "com.android.settings",
            "com.android.packageinstaller",
            "com.google.android.packageinstaller",
            "com.samsung.android.packageinstaller",
            "com.samsung.android.securefolder",
            "com.sec.android.app.launcher",
            "com.samsung.android.lool",
            "com.miui.securitycenter",
            "com.miui.apppredict",
            "com.oplus.safecenter",
            "com.coloros.safecenter"
        )
        // Green-team guard: skip Binder `windows` IPC on high-frequency content changes for unrelated apps.
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
            pkg !in UrlBarGamingWatcher.BROWSER_PACKAGES &&
            pkg !in watchedSystemPkgs &&
            pkg != "com.google.android.youtube" &&
            pkg !in GameLockoutCoordinator.currentlyLockedPackages
        ) {
            return
        }

        runCatching {
            UrlBarGamingWatcher.interactiveWindowPackages = windows
                .mapNotNull { it.root?.packageName?.toString() }
                .toSet()
        }

        val isChildDevice = ChildModePolicy.isChildRestricted(
            ParentCommandEngine.getRole(applicationContext),
            DeviceOwnerEnforcer.isDeviceOwner(applicationContext)
        )
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && pkg in watchedSystemPkgs) {
            // Content-changed events carry the class of a view, so only window changes update this.
            windowClassByPackage[pkg] = event.className?.toString().orEmpty()
        }
        val watchedVisible = (UrlBarGamingWatcher.interactiveWindowPackages + pkg).filter { it in watchedSystemPkgs }
        if (watchedVisible.isNotEmpty() &&
            (isChildDevice || GameLockoutCoordinator.currentlyLockedPackages.isNotEmpty())
        ) {
            val sb = StringBuilder(event.text.joinToString(" "))
            val viewIds = mutableSetOf<String>()
            rootInActiveWindow?.let { collectWindowText(it, sb, viewIds, depth = 0, limit = 60) }
            runCatching {
                windows?.forEach { win ->
                    win?.root?.let { winRoot ->
                        val winPkg = winRoot.packageName?.toString()
                        if (winPkg == null || winPkg in watchedVisible) {
                            collectWindowText(winRoot, sb, viewIds, depth = 0, limit = 60)
                        }
                    }
                }
            }
            val text = sb.toString()
            val matchedPkg = watchedVisible.firstOrNull {
                ChildModePolicy.isSensitiveSettingsPage(
                    packageName = it,
                    windowText = text,
                    activityClass = windowClassByPackage[it],
                    viewIds = viewIds,
                    localizedDestructiveTerms = localizedDestructiveTerms(it)
                )
            }
            if (matchedPkg != null) {
                val now = System.currentTimeMillis()
                if (now - lastTamperLogMs > 60_000L) {
                    lastTamperLogMs = now
                    val appCtx = applicationContext
                    kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                        runCatching {
                            com.omnimonitor.app.core.database.AppDatabase.getInstance(appCtx).lockDao().insertLockEvent(
                                com.omnimonitor.app.core.database.entity.LockEventEntity(
                                    timestampUtc = now,
                                    elapsedRealtimeMs = android.os.SystemClock.elapsedRealtime(),
                                    bootId = "runtime",
                                    ruleId = null,
                                    packageName = matchedPkg,
                                    userSerial = 0,
                                    eventType = "TAMPER_ATTEMPT_DETECTED",
                                    detail = "Sensitive Settings opened: ${text.take(80)}",
                                    metadataJson = null
                                )
                            )
                        }
                    }
                }
                if (isChildDevice) {
                    val intent = android.content.Intent(this, LockedAppActivity::class.java).apply {
                        flags = android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                            android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP or
                            android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP
                        putExtra(LockedAppActivity.EXTRA_PACKAGE_NAME, matchedPkg)
                        putExtra(LockedAppActivity.EXTRA_REASON, "System settings protected by Parent")
                    }
                    runCatching { startActivity(intent) }
                    return
                }
            }
        }

        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            UrlBarGamingWatcher.shouldInterceptPackage(
                pkg,
                GameLockoutCoordinator.currentlyLockedPackages,
                GameLockoutCoordinator.drillModeEnabled,
                selfPackage = applicationContext.packageName
            )
        ) {
            val nowMs = android.os.SystemClock.elapsedRealtime()
            if (pkg == lastInterceptedPkg && nowMs - lastInterceptedAtMs < 600L) {
                return
            }
            lastInterceptedPkg = pkg
            lastInterceptedAtMs = nowMs
            val intent = android.content.Intent(this, LockedAppActivity::class.java).apply {
                flags = android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                    android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra(LockedAppActivity.EXTRA_PACKAGE_NAME, pkg)
                GameLockoutCoordinator.lockedRuleByPackage[pkg]?.let { putExtra(LockedAppActivity.EXTRA_RULE_ID, it) }
                putExtra(LockedAppActivity.EXTRA_REASON, "Blocked instantly (Accessibility Guard)")
            }
            runCatching { startActivity(intent) }
            return
        }

        if (UrlBarGamingWatcher.blockYoutubeShortsEnabled && pkg == "com.google.android.youtube") {
            val nowMs = android.os.SystemClock.elapsedRealtime()
            if (nowMs - lastShortsBackAtMs >= 1200L) {
                val root = rootInActiveWindow
                if (root != null) {
                    val isShorts = runCatching {
                        val shortsNodes = root.findAccessibilityNodeInfosByViewId("com.google.android.youtube:id/shorts_player_view").orEmpty()
                        val reelNodes = root.findAccessibilityNodeInfosByViewId("com.google.android.youtube:id/reel_player_page_container").orEmpty()
                        val found = shortsNodes.isNotEmpty() || reelNodes.isNotEmpty()
                        @Suppress("DEPRECATION")
                        shortsNodes.forEach { runCatching { it.recycle() } }
                        @Suppress("DEPRECATION")
                        reelNodes.forEach { runCatching { it.recycle() } }
                        found
                    }.getOrDefault(false)
                    @Suppress("DEPRECATION")
                    runCatching { root.recycle() }
                    if (isShorts) {
                        lastShortsBackAtMs = nowMs
                        performGlobalAction(GLOBAL_ACTION_BACK)
                        return
                    }
                }
            }
        }

        val activeBrowser = if (pkg in UrlBarGamingWatcher.BROWSER_PACKAGES) {
            pkg
        } else {
            UrlBarGamingWatcher.interactiveWindowPackages.firstOrNull { it in UrlBarGamingWatcher.BROWSER_PACKAGES }
        }
        if (activeBrowser != null) {
            rootInActiveWindow?.let { scanNodeForUrl(activeBrowser, it, depth = 0) }
            if (activeBrowser != pkg) {
                runCatching {
                    windows?.forEach { win ->
                        val winRoot = win?.root ?: return@forEach
                        if (winRoot.packageName?.toString() == activeBrowser) {
                            scanNodeForUrl(activeBrowser, winRoot, depth = 0)
                        }
                    }
                }
            }
        }
    }

    /** Labels such as "Force stop" in the phone's current language, read from the Settings app itself. */
    private fun localizedDestructiveTerms(settingsPackage: String): Set<String> {
        val locale = resources.configuration.locales.toLanguageTags()
        val key = "$settingsPackage|$locale"
        return destructiveTermsCache.getOrPut(key) {
            runCatching {
                val res = packageManager.getResourcesForApplication(settingsPackage)
                ChildModePolicy.DESTRUCTIVE_STRING_RESOURCES.mapNotNull { name ->
                    val id = res.getIdentifier(name, "string", settingsPackage)
                    if (id == 0) null else runCatching { res.getString(id) }.getOrNull()?.takeIf { it.isNotBlank() }
                }.toSet()
            }.getOrDefault(emptySet())
        }
    }

    private fun collectWindowText(
        node: AccessibilityNodeInfo,
        out: StringBuilder,
        viewIds: MutableSet<String>,
        depth: Int,
        limit: Int
    ) {
        if (depth > 14 || out.length > 2500) return
        node.viewIdResourceName?.let { viewIds += it }
        node.text?.let { if (it.isNotBlank()) out.append(' ').append(it) }
        node.contentDescription?.let { if (it.isNotBlank()) out.append(' ').append(it) }
        val count = node.childCount.coerceAtMost(limit)
        for (i in 0 until count) {
            val child = node.getChild(i) ?: continue
            collectWindowText(child, out, viewIds, depth + 1, limit)
            @Suppress("DEPRECATION")
            child.recycle()
        }
    }

    private fun scanNodeForUrl(pkg: String, node: AccessibilityNodeInfo, depth: Int = 0) {
        if (depth > 18) return
        val viewId = node.viewIdResourceName.orEmpty().lowercase()
        if (viewId.contains("url_bar") ||
            viewId.contains("url_field") ||
            viewId.contains("address") ||
            viewId.contains("omnibox") ||
            viewId.contains("location_bar") ||
            viewId.contains("search_box") ||
            viewId.contains("toolbar_title")
        ) {
            if (!node.isFocused) {
                val urlStr = node.text?.toString() ?: node.contentDescription?.toString()
                if (UrlBarGamingWatcher.blockYoutubeShortsEnabled &&
                    urlStr != null &&
                    urlStr.contains("youtube.com/shorts/", ignoreCase = true)
                ) {
                    val nowMs = android.os.SystemClock.elapsedRealtime()
                    if (nowMs - lastShortsBackAtMs >= 1200L) {
                        lastShortsBackAtMs = nowMs
                        performGlobalAction(GLOBAL_ACTION_BACK)
                    }
                    return
                }
                val matched = UrlBarGamingWatcher.inspectUrlText(pkg, node.text)
                    ?: UrlBarGamingWatcher.inspectUrlText(pkg, node.contentDescription)
                if (matched != null) {
                    val appCtx = applicationContext
                    serviceScope.launch {
                        runCatching { GameLockoutCoordinator.tickEnforcement(appCtx) }
                    }
                }
            }
            return
        }
        val count = node.childCount.coerceAtMost(40)
        for (i in 0 until count) {
            val child = node.getChild(i) ?: continue
            scanNodeForUrl(pkg, child, depth + 1)
            @Suppress("DEPRECATION")
            child.recycle()
        }
    }

    override fun onInterrupt() {}
}
