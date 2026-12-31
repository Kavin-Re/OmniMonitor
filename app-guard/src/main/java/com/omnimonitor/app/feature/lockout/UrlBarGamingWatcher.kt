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

    @Volatile
    private var installedBrowsers: Set<String> = emptySet()

    fun isBrowser(packageName: String): Boolean = packageName in BROWSER_PACKAGES || packageName in installedBrowsers

    /** Any app that opens every web address is a browser, whether or not we know its name. */
    fun refreshBrowsers(context: android.content.Context) {
        val anyWebPage = android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse("https://omniguard.invalid/"))
            .addCategory(android.content.Intent.CATEGORY_BROWSABLE)
        installedBrowsers = runCatching {
            context.packageManager.queryIntentActivities(anyWebPage, android.content.pm.PackageManager.MATCH_ALL)
                .map { it.activityInfo.packageName }
                .filterTo(mutableSetOf()) { it != context.packageName && it != "android" }
        }.getOrDefault(installedBrowsers)
    }

    fun looksLikeAddress(text: CharSequence?): Boolean =
        text != null && text.length in 4..2_000 && DOMAIN_OR_URL_REGEX.matches(text.trim())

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
        if (!isBrowser(browserPackage) || text.isNullOrBlank()) return null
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
        private val ADDRESS_BAR_IDS =
            listOf("url_bar", "url_field", "address", "omnibox", "location_bar", "search_box", "toolbar_title")

        /** Everything [ChildModePolicy] and [SelfProtectionPolicy] judge. */
        private val WATCHED_SYSTEM_PACKAGES = SelfProtectionPolicy.WATCHED +
            setOf("com.samsung.android.securefolder", "com.miui.apppredict")

        /** Their windows open on top of a system page while the owner is still on it. */
        private val PAGE_COMPANIONS = setOf(
            "com.android.systemui", "com.android.permissioncontroller", "com.google.android.permissioncontroller",
            "com.google.android.settings.intelligence"
        )

        @Volatile
        private var activeInstance: UrlBarGamingWatcherService? = null

        internal val instance: UrlBarGamingWatcherService? get() = activeInstance

        /** Covers the screen for a moment and goes Home. Returns false when the service is off. */
        fun shieldAndGoHome(reason: String): Boolean {
            val svc = activeInstance ?: return false
            svc.showAccessibilityOverlayShield(reason)
            svc.performGlobalAction(GLOBAL_ACTION_HOME)
            return true
        }

        /** Takes the shield away once the lock screen is there. */
        fun hideShield() {
            activeInstance?.removeShield()
        }
    }

    private var accessibilityShieldView: android.view.View? = null

    private fun removeShield() {
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            val view = accessibilityShieldView ?: return@post
            accessibilityShieldView = null
            runCatching { (getSystemService(WINDOW_SERVICE) as android.view.WindowManager).removeViewImmediate(view) }
        }
    }

    private fun showAccessibilityOverlayShield(reasonText: String, title: String = "OmniGuard Focus Pause") {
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
                val heading = android.widget.TextView(this).apply {
                    text = title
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
                container.addView(heading)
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
    private val tickGate = TickGate(serviceScope) {
        // A resting monitor loop also has to return to its fast pace, so wake it instead of ticking beside it.
        val monitorRests = com.omniguard.app.GuardMonitorService.isRunning.value &&
            GameLockoutCoordinator.nextTickDelayMs(applicationContext, wokenByWindows = true) == GameLockoutCoordinator.SLOW_TICK_MS
        if (monitorRests) {
            com.omniguard.app.GuardMonitorService.wake()
        } else {
            runCatching { GameLockoutCoordinator.tickEnforcement(applicationContext) }
        }
    }
    private var lastTamperLogMs: Long = 0L
    private val windowClassByPackage = mutableMapOf<String, String>()
    private val windowTitleByPackage = mutableMapOf<String, String>()
    private val settingsLabelCache = mutableMapOf<String, Set<String>>()
    private val termsCache = mutableMapOf<String, SystemTerms>()

    /** Read when system pages are entered: a page must not close because its switch was just turned on there. */
    private var heldOnEntry: HeldAccess? = null
    private var lastSurface: GuardSurface? = null
    private var lastSurfaceAtMs: Long = 0L
    private var lastInterceptedPkg: String? = null
    private var lastInterceptedAtMs: Long = 0L
    private var lastShortsBackAtMs: Long = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        activeInstance = this
        AccessibilityKeeper.onServiceStarted(applicationContext)
        UrlBarGamingWatcher.loadShortsBlockingPref(applicationContext)
        startWatchdog()
    }

    /** Android restarts this service by itself, so it steps in when the main monitor has stopped ticking. */
    private fun startWatchdog() {
        serviceScope.launch {
            UrlBarGamingWatcher.refreshBrowsers(applicationContext)
            val power = getSystemService(android.os.PowerManager::class.java)
            while (true) {
                kotlinx.coroutines.delay(10_000L)
                if (!power.isInteractive || ProtectionHeartbeat.ageMs() < GameLockoutCoordinator.SLOW_TICK_MS + 10_000L) continue
                runCatching { com.omniguard.app.GuardServiceStarter.ensureRunning(applicationContext) }
                runCatching { GameLockoutCoordinator.tickEnforcement(applicationContext) }
            }
        }
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        AccessibilityKeeper.onServiceStopped(applicationContext)
        // The monitor notices the change at its next tick, which this brings forward.
        com.omniguard.app.GuardMonitorService.wake()
        return super.onUnbind(intent)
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
        if (pkg == applicationContext.packageName) {
            heldOnEntry = null
            return
        }
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            tickGate.request()
            if (isAnotherApp(pkg, event.className)) {
                OwnerWindow.onLeftForAnotherApp()
                heldOnEntry = null
            }
        }

        // Green-team guard: skip Binder `windows` IPC on high-frequency content changes for unrelated apps.
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
            !UrlBarGamingWatcher.isBrowser(pkg) &&
            pkg !in WATCHED_SYSTEM_PACKAGES &&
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

        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && pkg in WATCHED_SYSTEM_PACKAGES) {
            // Content-changed events carry the class of a view, so only window changes update this.
            windowClassByPackage[pkg] = event.className?.toString().orEmpty()
            windowTitleByPackage[pkg] = event.text.firstOrNull()?.toString().orEmpty()
        }
        if (guardSystemPages(event, pkg)) return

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
            BlockerLauncher.launch(this, intent)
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

        val activeBrowser = if (UrlBarGamingWatcher.isBrowser(pkg)) {
            pkg
        } else {
            UrlBarGamingWatcher.interactiveWindowPackages.firstOrNull(UrlBarGamingWatcher::isBrowser)
        }
        if (activeBrowser != null) {
            rootInActiveWindow?.let { root ->
                // A browser we do not know may name its address bar differently, so look for the address itself.
                if (!scanNodeForUrl(activeBrowser, root, depth = 0) && activeBrowser !in UrlBarGamingWatcher.BROWSER_PACKAGES) {
                    findAddressText(root, depth = 0)?.let { onAddressText(activeBrowser, it) }
                }
            }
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

    /** Closes a system page that could weaken the guard. Returns true when one was closed. */
    private fun guardSystemPages(event: AccessibilityEvent, pkg: String): Boolean {
        val watchedVisible = (UrlBarGamingWatcher.interactiveWindowPackages + pkg).filter { it in WATCHED_SYSTEM_PACKAGES }
        if (watchedVisible.isEmpty()) return false
        val isChildDevice = SelfProtection.isChildPhone(applicationContext)
        val protectsItself = isChildDevice || SelfProtection.isEnabled(applicationContext)
        if (!protectsItself && GameLockoutCoordinator.currentlyLockedPackages.isEmpty()) return false
        // The home screen changes all the time, and its uninstall dialog announces itself with a window change.
        if (!isChildDevice && event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
            pkg in SelfProtectionPolicy.LAUNCHERS_WITH_DIALOG
        ) return false

        val pages = systemPages(watchedVisible, event)
        val held = heldOnEntry ?: heldAccess().also { heldOnEntry = it }
        val ownPage = if (protectsItself) pages.firstNotNullOfOrNull { page ->
            SelfProtectionPolicy.surfaceOf(page, ownLabels, termsOf(page.packageName), held)?.let { it to page.packageName }
        } else null
        // On an adult's phone the wider rules only leave a trace, and only while something is locked.
        if (ownPage == null && !isChildDevice && GameLockoutCoordinator.currentlyLockedPackages.isEmpty()) return false
        val text = pages.joinToString(" ") { it.text }
        val viewIds = pages.flatMapTo(mutableSetOf()) { it.viewIds }
        val sensitivePkg = ownPage?.second ?: watchedVisible.firstOrNull {
            ChildModePolicy.isSensitiveSettingsPage(
                packageName = it,
                windowText = text,
                activityClass = windowClassByPackage[it],
                viewIds = viewIds,
                localizedDestructiveTerms = settingsLabels(it, ChildModePolicy.DESTRUCTIVE_STRING_RESOURCES),
                screenTitle = windowTitleByPackage[it],
                localizedSensitiveTitles = settingsLabels(it, ChildModePolicy.SENSITIVE_TITLE_RESOURCES)
            )
        } ?: return false
        if (OwnerWindow.isOpen()) return false
        logTamperAttempt(sensitivePkg, ownPage?.first?.name ?: "Sensitive Settings opened")
        val surface = ownPage?.first ?: GuardSurface.CHILD_SETTINGS.takeIf { isChildDevice } ?: return false
        closePage(surface, sensitivePkg)
        return true
    }

    private fun closePage(surface: GuardSurface, pkg: String) {
        val nowMs = android.os.SystemClock.elapsedRealtime()
        if (surface == lastSurface && nowMs - lastSurfaceAtMs < 600L) return
        lastSurface = surface
        lastSurfaceAtMs = nowMs
        // Covers the buttons at once. The lock screen needs a moment, and Android refuses it on the device admin page.
        showAccessibilityOverlayShield(surface.explanation, title = "OmniGuard is protected")
        if (surface == GuardSurface.SAFE_MODE) {
            performGlobalAction(GLOBAL_ACTION_BACK)
            return
        }
        BlockerLauncher.launch(this, LockedAppActivity.ownerPageIntent(this, surface, pkg))
    }

    /** One entry for each visible window of a watched app. */
    private fun systemPages(watched: List<String>, event: AccessibilityEvent): List<SystemPage> {
        val eventPkg = event.packageName?.toString().orEmpty()
        fun page(root: AccessibilityNodeInfo, title: CharSequence?): SystemPage? {
            val pkg = root.packageName?.toString() ?: return null
            if (pkg !in watched) return null
            val text = StringBuilder()
            val ids = mutableSetOf<String>()
            collectWindowText(root, text, ids, depth = 0, limit = 60)
            return SystemPage(
                pkg, text.toString(), title?.toString()?.takeIf { it.isNotBlank() } ?: windowTitleByPackage[pkg].orEmpty(),
                windowClassByPackage[pkg].orEmpty(), ids
            )
        }
        val fromWindows = runCatching {
            windows.orEmpty().mapNotNull { win -> win.root?.let { page(it, win.title) } }
        }.getOrDefault(emptyList())
        val pages = fromWindows.ifEmpty { listOfNotNull(rootInActiveWindow?.let { page(it, null) }) }
        // The event itself names a dialog whose window cannot be read yet.
        val announced = if (eventPkg in watched && event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            SystemPage(
                eventPkg, event.text.joinToString(" "), windowTitleByPackage[eventPkg].orEmpty(),
                windowClassByPackage[eventPkg].orEmpty()
            )
        } else null
        return pages + listOfNotNull(announced)
    }

    private fun logTamperAttempt(pkg: String, what: String) {
        val now = System.currentTimeMillis()
        if (now - lastTamperLogMs <= 60_000L) return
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
                        packageName = pkg,
                        userSerial = 0,
                        eventType = "TAMPER_ATTEMPT_DETECTED",
                        // Never the text of the page: Settings also shows account names and other people's apps.
                        detail = what,
                        metadataJson = null
                    )
                )
            }
        }
    }

    /** Dialogs, the keyboard and the shade belong to the page below them. The home screen does not. */
    private fun isAnotherApp(pkg: String, className: CharSequence?): Boolean =
        pkg !in SelfProtectionPolicy.WATCHED - SelfProtectionPolicy.LAUNCHERS_WITH_DIALOG &&
            pkg !in PAGE_COMPANIONS && className?.startsWith("android.inputmethodservice") != true

    private val ownLabels by lazy {
        OwnLabels(
            app = applicationInfo.loadLabel(packageManager).toString(),
            accessibilityService = serviceLabel(javaClass),
            notificationListener = serviceLabel(com.omniguard.app.GuardNotificationListenerService::class.java)
        )
    }

    private fun serviceLabel(service: Class<*>): String = runCatching {
        packageManager.getServiceInfo(android.content.ComponentName(this, service), 0).loadLabel(packageManager).toString()
    }.getOrDefault("")

    private fun termsOf(pkg: String): SystemTerms =
        termsCache.getOrPut("$pkg|${resources.configuration.locales.toLanguageTags()}") {
            SystemTermsReader(::readString).termsFor(pkg, ownLabels.accessibilityService)
        }

    private fun readString(pkg: String, name: String): String? = runCatching {
        val res = if (pkg == SelfProtectionPolicy.SYSTEM) android.content.res.Resources.getSystem()
        else packageManager.getResourcesForApplication(pkg)
        res.getIdentifier(name, "string", pkg).takeIf { it != 0 }?.let(res::getString)
    }.getOrNull()

    private fun heldAccess() = HeldAccess(
        deviceOwner = DeviceOwnerEnforcer.isDeviceOwner(this),
        admin = SelfProtection.isAdminActive(this),
        usage = com.omnimonitor.app.core.PermissionChecker.hasUsageStatsPermission(this),
        overlay = android.provider.Settings.canDrawOverlays(this),
        listener = androidx.core.app.NotificationManagerCompat.getEnabledListenerPackages(this).contains(packageName),
        unrestrictedBattery = getSystemService(android.os.PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
    )

    /** Labels such as "Force stop" in the phone's current language, read from the Settings app itself. */
    private fun settingsLabels(settingsPackage: String, names: List<String>): Set<String> {
        val locale = resources.configuration.locales.toLanguageTags()
        val key = "$settingsPackage|$locale|${names.first()}"
        return settingsLabelCache.getOrPut(key) {
            runCatching {
                val res = packageManager.getResourcesForApplication(settingsPackage)
                names.mapNotNull { name ->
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

    /** Returns true when the address bar was found, whatever it shows. */
    private fun scanNodeForUrl(pkg: String, node: AccessibilityNodeInfo, depth: Int = 0): Boolean {
        if (depth > 18) return false
        val viewId = node.viewIdResourceName.orEmpty().lowercase()
        if (ADDRESS_BAR_IDS.any { it in viewId } &&
            (!node.text.isNullOrBlank() || !node.contentDescription.isNullOrBlank())
        ) {
            if (!node.isFocused) onAddressText(pkg, node.text, node.contentDescription)
            return true
        }
        var found = false
        val count = node.childCount.coerceAtMost(40)
        for (i in 0 until count) {
            val child = node.getChild(i) ?: continue
            if (scanNodeForUrl(pkg, child, depth + 1)) found = true
            @Suppress("DEPRECATION")
            child.recycle()
        }
        return found
    }

    /** The first text outside the web page itself that is a web address. */
    private fun findAddressText(node: AccessibilityNodeInfo, depth: Int): CharSequence? {
        if (depth > 18 || node.className?.contains("WebView") == true) return null
        if (!node.isFocused) {
            listOf(node.text, node.contentDescription).firstOrNull(UrlBarGamingWatcher::looksLikeAddress)?.let { return it }
        }
        for (i in 0 until node.childCount.coerceAtMost(40)) {
            val child = node.getChild(i) ?: continue
            findAddressText(child, depth + 1)?.let { return it }
        }
        return null
    }

    private fun onAddressText(pkg: String, text: CharSequence?, description: CharSequence? = null) {
        val address = (text ?: description)?.toString()
        if (UrlBarGamingWatcher.blockYoutubeShortsEnabled && address?.contains("youtube.com/shorts/", ignoreCase = true) == true) {
            val nowMs = android.os.SystemClock.elapsedRealtime()
            if (nowMs - lastShortsBackAtMs >= 1200L) {
                lastShortsBackAtMs = nowMs
                performGlobalAction(GLOBAL_ACTION_BACK)
            }
            return
        }
        val matched = UrlBarGamingWatcher.inspectUrlText(pkg, text) ?: UrlBarGamingWatcher.inspectUrlText(pkg, description)
        if (matched != null) {
            tickGate.request()
        }
    }

    override fun onInterrupt() {}
}
