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
        installedBrowsers = runCatching {
            // No app claims these addresses for itself, as a shop or a video app does with its own.
            listOf("https://example.com/", "http://example.com/").map { address ->
                android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(address))
                    .addCategory(android.content.Intent.CATEGORY_BROWSABLE)
            }.flatMap { context.packageManager.queryIntentActivities(it, android.content.pm.PackageManager.MATCH_ALL) }
                .map { it.activityInfo.packageName }
                .filterTo(mutableSetOf()) { it != context.packageName && it != "android" }
        }.getOrDefault(installedBrowsers)
    }

    fun looksLikeAddress(text: CharSequence?): Boolean = WebAddress.looksLikeAddress(text)

    private val _lastMatch = MutableStateFlow<UrlMatchObservation?>(null)
    val lastMatch: StateFlow<UrlMatchObservation?> = _lastMatch.asStateFlow()

    @Volatile
    var interactiveWindowPackages: Set<String> = emptySet()

    /** Apps that only have a small floating video window. */
    @Volatile
    var pictureInPicturePackages: Set<String> = emptySet()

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

    fun isLimitedPage(address: String): Boolean =
        GamingDomainPack.matchesGamingDomain(address) != null || SharedAppSessionManager.matchesSharedWebDomain(address) != null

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
            if (heldBack?.browserPackage == browserPackage && WebAddress.leadingAddress(text) != null) heldBack = null
            val prev = _lastMatch.value
            if (prev?.browserPackage == browserPackage) {
                val looksLikeNavigatedUrl = WebAddress.leadingAddress(text) != null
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
        ).also {
            if (elapsedMs < leavingUntilElapsedMs && browserPackage == leavingBrowser) heldBack = it else _lastMatch.value = it
            BlockedPage.remember(browserPackage, text, elapsedMs)
        }
    }

    /** How long the old page may still be on screen after "Use Browser Normally", before the new tab covers it. */
    internal const val LEAVE_SETTLE_MS = 2_000L

    @Volatile
    private var leavingBrowser: String? = null

    @Volatile
    private var leavingUntilElapsedMs = 0L

    /** The limited page was seen again while it was being left. It counts as open if nothing else came instead. */
    @Volatile
    private var heldBack: UrlMatchObservation? = null

    /** The limited page that is open now. */
    fun openPage(nowElapsedMs: Long = UrlMatchObservation.safeElapsedRealtime()): UrlMatchObservation? {
        val held = heldBack
        if (held != null && nowElapsedMs >= leavingUntilElapsedMs) {
            heldBack = null
            _lastMatch.value = held
        }
        return _lastMatch.value
    }

    /** The user chose a normal tab instead of the limited page. Otherwise its last moments on screen would lock again. */
    fun onPageLeft(browserPackage: String, nowElapsedMs: Long = UrlMatchObservation.safeElapsedRealtime()) {
        onAddressCleared(browserPackage)
        leavingBrowser = browserPackage
        leavingUntilElapsedMs = nowElapsedMs + LEAVE_SETTLE_MS
    }

    /** The browser shows an empty address bar, so the page seen before is gone. */
    fun onAddressCleared(browserPackage: String) {
        if (heldBack?.browserPackage == browserPackage) heldBack = null
        if (_lastMatch.value?.browserPackage == browserPackage) _lastMatch.value = null
    }

    private val _isRunning = MutableStateFlow(false)

    /** True while Android really runs the service, not merely while its switch is on. */
    val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    internal fun onServiceStarted() {
        _isRunning.value = true
    }

    /**
     * The switch in Settings stays on after a crash, or after a maker's battery manager ended the service. The service
     * lives in this process, so a switch that is on without it means that nothing is watched. Android gets
     * [BIND_GRACE_MS] to start it after the process began.
     */
    fun isWorking(context: android.content.Context, processAgeMs: Long = processAgeMs()): Boolean =
        _isRunning.value || (processAgeMs < BIND_GRACE_MS && isServiceEnabled(context))

    private const val BIND_GRACE_MS = 30_000L

    private fun processAgeMs(): Long =
        android.os.SystemClock.elapsedRealtime() - android.os.Process.getStartElapsedRealtime()

    /** Without the service nothing updates these any more, so an app or page seen last would stay "open" forever. */
    fun onServiceStopped() {
        _isRunning.value = false
        interactiveWindowPackages = emptySet()
        pictureInPicturePackages = emptySet()
        heldBack = null
        leavingUntilElapsedMs = 0L
        _lastMatch.value = null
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

/**
 * The limited page that was open last. While names are filtered, the browser shows an error in its place, and that error
 * stays when a parent opens the limits. So the page is opened again after an unlock.
 */
object BlockedPage {
    private const val KEEP_MS = 2 * 60_000L

    private data class Page(val browser: String, val address: String, val atElapsedMs: Long)

    @Volatile
    private var last: Page? = null

    internal fun remember(browser: String, text: CharSequence, nowElapsedMs: Long) {
        last = WebAddress.leadingAddress(text)?.let { Page(browser, it, nowElapsedMs) }
    }

    /** The browser that showed the page of [lockedPackage], such as "webgame:poki.com". */
    fun browserOf(lockedPackage: String, nowElapsedMs: Long = UrlMatchObservation.safeElapsedRealtime()): String? {
        val domain = lockedPackage.removePrefix("webgame:")
        UrlBarGamingWatcher.lastMatch.value?.let { if (it.matchedDomain == domain) return it.browserPackage }
        return last?.takeIf {
            nowElapsedMs - it.atElapsedMs in 0..KEEP_MS && (
                GamingDomainPack.matchesGamingDomain(it.address) == domain ||
                    SharedAppSessionManager.matchesSharedWebDomain(it.address) == domain
                )
        }?.browser
    }

    /** A new tab in [browser], or in the phone's main browser when it is not known. */
    fun normalTabIntent(browser: String?): android.content.Intent =
        android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse("https://www.google.com/"))
            .addCategory(android.content.Intent.CATEGORY_BROWSABLE)
            .setPackage(browser)
            .putExtra(android.provider.Browser.EXTRA_CREATE_NEW_TAB, true)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)

    /** Null when the lock was not for this page, or when it is too long ago to still be wanted. */
    fun reopenIntent(
        lockedPackage: String,
        namesAreFiltered: Boolean,
        nowElapsedMs: Long = UrlMatchObservation.safeElapsedRealtime()
    ): android.content.Intent? {
        val page = last ?: return null
        if (!namesAreFiltered || nowElapsedMs - page.atElapsedMs !in 0..KEEP_MS) return null
        if (!lockedPackage.startsWith("webgame:") ||
            GamingDomainPack.matchesGamingDomain(page.address) != lockedPackage.removePrefix("webgame:")
        ) return null
        val url = if ("://" in page.address) page.address else "https://${page.address}"
        if (!url.startsWith("http://") && !url.startsWith("https://")) return null
        last = null
        return android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url))
            .setPackage(page.browser).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}

/** One window on screen and the top of its tree. */
internal class ShownWindow(val root: AccessibilityNodeInfo, val title: CharSequence?)

class UrlBarGamingWatcherService : AccessibilityService() {
    companion object {
        internal const val READ_GAP_MS = 500L

        /** Everything [ChildModePolicy] and [SelfProtectionPolicy] judge. */
        private val WATCHED_SYSTEM_PACKAGES = SelfProtectionPolicy.WATCHED +
            setOf("com.samsung.android.securefolder", "com.miui.apppredict")

        /** How long the PIN page waits for the home screen at most. The cover stays up for longer. */
        private const val HOME_WAIT_MS = 800L

        /** How often a page that has to close is looked at again. */
        private const val CLOSE_STEP_MS = 80L

        /** A page that is gone is watched a little longer, because the recent apps can bring it back at once. */
        private const val CLOSE_LINGER_MS = 1_500L

        /** A PIN page that did not appear is asked for again after this time. */
        private const val ASK_AGAIN_MS = 1_000L

        /** The cover keeps itself up while a page is closing. Otherwise it ends by itself. */
        private const val SHIELD_MS = 2_800L

        /** "Cancel" in a dialog of Android, and on the device admin page. */
        private val CANCEL_BUTTONS = listOf("android:id/button2", "com.android.settings:id/cancel_button")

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

        /**
         * Somebody tapped Deactivate. Locks the phone in a way that keeps the fingerprint, and closes the page after
         * unlocking. Returns false when the service is off or Android refused.
         */
        fun lockAndCloseLater(): Boolean {
            val svc = activeInstance ?: return false
            svc.closesAfterUnlock = true
            svc.showAccessibilityOverlayShield(GuardSurface.DEVICE_ADMIN.explanation, SHIELD_TITLE)
            return svc.performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN).also { locked -> if (!locked) svc.startWatching() }
        }

        /** Looks at the open pages now, without waiting for one of them to change. */
        fun watchPages() {
            activeInstance?.let { svc -> svc.closeHandler.post(svc::startWatching) }
        }

        /** The cover would hide Android's lock screen. */
        fun onScreenOff() {
            activeInstance?.let { svc -> svc.closeHandler.post(svc::pauseClosing) }
        }

        fun onUnlocked() {
            activeInstance?.let { svc -> svc.closeHandler.post { if (svc.closesAfterUnlock) svc.startWatching() } }
        }

        private const val SHIELD_TITLE = "OmniGuard is protected"

        /** Takes the shield away once the lock screen is there. */
        fun hideShield() {
            activeInstance?.removeShield()
        }
    }

    private var accessibilityShieldView: android.view.View? = null

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val shieldTimeout: Runnable = Runnable { removeShield() }

    /** At once when possible: between two messages of the main thread a tap could get through. */
    private fun onMain(work: () -> Unit) {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) work() else mainHandler.post(work)
    }

    private fun removeShield(): Unit = onMain {
        mainHandler.removeCallbacks(shieldTimeout)
        accessibilityShieldView?.let { view ->
            accessibilityShieldView = null
            runCatching { (getSystemService(WINDOW_SERVICE) as android.view.WindowManager).removeViewImmediate(view) }
        }
    }

    private fun showAccessibilityOverlayShield(reasonText: String, title: String = "OmniGuard Focus Pause") {
        val wm = getSystemService(WINDOW_SERVICE) as? android.view.WindowManager ?: return
        onMain {
            runCatching {
                mainHandler.removeCallbacks(shieldTimeout)
                mainHandler.postDelayed(shieldTimeout, SHIELD_MS)
                // Taking the same cover away and putting it back would leave a gap.
                val before = accessibilityShieldView
                if (before != null && before.tag == title + reasonText) return@onMain
                val container = android.widget.LinearLayout(this).apply {
                    orientation = android.widget.LinearLayout.VERTICAL
                    gravity = android.view.Gravity.CENTER
                    setBackgroundColor(android.graphics.Color.parseColor("#EE10141C"))
                    setPadding(64, 64, 64, 64)
                    tag = title + reasonText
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
                        // While a page is closing, the cover goes when that page is gone.
                        if (closing == null) removeShield()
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
                before?.let { wm.removeViewImmediate(it) }
            }
        }
    }

    private val serviceScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO
    )
    private val tickGate = TickGate(serviceScope) {
        // A resting monitor loop also has to return to its fast pace, so wake it instead of ticking beside it.
        val monitorRests = com.omniguard.app.GuardMonitorService.isRunning.value &&
            (ParentModeManager.isActive(applicationContext) ||
                GameLockoutCoordinator.nextTickDelayMs(applicationContext, wokenByWindows = true) > GameLockoutCoordinator.FAST_TICK_MS)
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
    private var lastInterceptedPkg: String? = null
    private var lastInterceptedAtMs: Long = 0L
    private var lastShortsBackAtMs: Long = 0L

    /** A page that loads or scrolls sends many events. Each browser is read once per [READ_GAP_MS] and once at the end. */
    private val lastReadAtMs = mutableMapOf<String, Long>()
    private val readHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val trailingRead = Runnable { readAllBrowsers() }

    private fun readAllBrowsers() {
        val nowMs = android.os.SystemClock.elapsedRealtime()
        val shown = refreshVisiblePackages()
        shown.forEach { lastReadAtMs[it.root.packageName?.toString().orEmpty()] = nowMs }
        readBrowsers(shown.map { it.root })
    }

    /** True when this event is left to the trailing read. */
    private fun waitsForNextRead(pkg: String): Boolean {
        val nowMs = android.os.SystemClock.elapsedRealtime()
        val waitMs = (lastReadAtMs[pkg] ?: return false) + READ_GAP_MS - nowMs
        if (waitMs !in 1..READ_GAP_MS) return false
        readHandler.removeCallbacks(trailingRead)
        readHandler.postDelayed(trailingRead, waitMs)
        return true
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        activeInstance = this
        UrlBarGamingWatcher.onServiceStarted()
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
        markStopped()
        // The monitor notices the change at its next tick, which this brings forward.
        com.omniguard.app.GuardMonitorService.wake()
        return super.onUnbind(intent)
    }

    private fun markStopped() {
        // Android may already have started a new one.
        if (activeInstance !== this) return
        activeInstance = null
        UrlBarGamingWatcher.onServiceStopped()
    }

    override fun onDestroy() {
        markStopped()
        readHandler.removeCallbacks(trailingRead)
        closeHandler.removeCallbacksAndMessages(null)
        ownerPageHandler.removeCallbacksAndMessages(null)
        removeShield()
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
        val eventType = event.eventType
        IdlePauseDetector.recordUiInteraction(pkg)
        if (eventType == AccessibilityEvent.TYPE_VIEW_CLICKED ||
            eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED
        ) {
            return
        }
        if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            tickGate.request()
            if (isAnotherApp(pkg, event.className)) {
                OwnerWindow.onLeftForAnotherApp()
                heldOnEntry = null
                // Coming back from there asks again at once.
                closing?.askedAtMs = null
                if (closing?.isHomeAskedFor != false) showWaitingOwnerPage()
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
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED && UrlBarGamingWatcher.isBrowser(pkg) &&
            pkg !in GameLockoutCoordinator.currentlyLockedPackages && waitsForNextRead(pkg)
        ) {
            return
        }

        val shown = refreshVisiblePackages()

        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && pkg in WATCHED_SYSTEM_PACKAGES) {
            // Content-changed events carry the class of a view, so only window changes update this.
            windowClassByPackage[pkg] = event.className?.toString().orEmpty()
            windowTitleByPackage[pkg] = event.text.firstOrNull()?.toString().orEmpty()
        }
        if (guardSystemPages(event, pkg, shown)) return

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
                putExtra(LockedAppActivity.EXTRA_REASON, "This app is taking a break.")
            }
            BlockerLauncher.launch(this, intent)
            return
        }

        if (UrlBarGamingWatcher.blockYoutubeShortsEnabled && !ParentModeManager.isActive(this) && pkg == "com.google.android.youtube") {
            val nowMs = android.os.SystemClock.elapsedRealtime()
            val root = rootInActiveWindow
            if (root != null) {
                val shortsIds = listOf(
                    "com.google.android.youtube:id/shorts_player_view",
                    "com.google.android.youtube:id/reel_player_page_container",
                    "com.google.android.youtube:id/reel_watch_fragment_root",
                    "com.google.android.youtube:id/shorts_container",
                    "com.google.android.youtube:id/reel_recycler"
                )
                val isShorts = runCatching {
                    shortsIds.any { id ->
                        val nodes = root.findAccessibilityNodeInfosByViewId(id).orEmpty()
                        val found = nodes.isNotEmpty()
                        @Suppress("DEPRECATION")
                        nodes.forEach { runCatching { it.recycle() } }
                        found
                    }
                }.getOrDefault(false)
                @Suppress("DEPRECATION")
                runCatching { root.recycle() }
                if (isShorts) {
                    if (nowMs - lastShortsBackAtMs >= 350L) {
                        lastShortsBackAtMs = nowMs
                        leaveShorts()
                    } else {
                        scheduleShortsRecheck()
                    }
                    return
                }
            }
        }

        if (UrlBarGamingWatcher.isBrowser(pkg)) lastReadAtMs[pkg] = android.os.SystemClock.elapsedRealtime()
        readBrowsers(shown.map { it.root }.ifEmpty { listOfNotNull(rootInActiveWindow) })
    }

    /**
     * Asks Android which windows are on screen now, and returns their roots. Events alone are not enough: going Home
     * from an app sends one from the launcher, which this service does not always look at.
     */
    internal fun refreshVisiblePackages(): List<ShownWindow> = runCatching {
        val shown = windows.mapNotNull { window ->
            window.root?.let { window.isInPictureInPictureMode to ShownWindow(it, window.title) }
        }
        fun packagesOf(floating: Boolean) =
            shown.filter { it.first == floating }.mapNotNullTo(mutableSetOf()) { it.second.root.packageName?.toString() }
        val fullSize = packagesOf(floating = false)
        val floating = packagesOf(floating = true)
        UrlBarGamingWatcher.interactiveWindowPackages = fullSize + floating
        UrlBarGamingWatcher.pictureInPicturePackages = floating - fullSize
        shown.map { it.second }
    }.getOrDefault(emptyList())

    /** Only the browser's own windows count: in split screen the app beside it may show an address too. */
    private fun readBrowsers(roots: List<AccessibilityNodeInfo>) {
        val byBrowser = roots.groupBy { it.packageName?.toString().orEmpty() }.filterKeys(UrlBarGamingWatcher::isBrowser)
        for ((browser, windows) in byBrowser) {
            val readings = windows.map { BrowserAddressReader.read(browser, it) }
            val shown = readings.filterIsInstance<AddressReading.Shown>().map { it.text }
            // One browser can have two windows. A blocked page in either of them counts.
            val text = shown.firstOrNull { isShorts(it) || UrlBarGamingWatcher.isLimitedPage(it) } ?: shown.firstOrNull()
            if (text != null) onAddressText(browser, text)
            else if (AddressReading.Empty in readings) UrlBarGamingWatcher.onAddressCleared(browser)
        }
    }

    private fun isShorts(address: String) =
        UrlBarGamingWatcher.blockYoutubeShortsEnabled && !ParentModeManager.isActive(this) && address.contains("youtube.com/shorts", ignoreCase = true)

    /** Closes a system page that could weaken the guard. Returns true when one was closed. */
    private fun guardSystemPages(event: AccessibilityEvent, pkg: String, shown: List<ShownWindow>): Boolean {
        val watchedVisible = (UrlBarGamingWatcher.interactiveWindowPackages + pkg).filter { it in WATCHED_SYSTEM_PACKAGES }
        if (watchedVisible.isEmpty()) return false
        // The home screen changes all the time, and its uninstall dialog announces itself with a window change.
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
            pkg in SelfProtectionPolicy.LAUNCHERS_WITH_DIALOG && !SelfProtection.isChildPhone(applicationContext)
        ) return false
        val found = pageToClose(watchedVisible, event, shown) ?: return false
        if (OwnerWindow.isOpen()) return false
        logTamperAttempt(found.packageName, if (found.isOwnPage) found.surface!!.name else "Sensitive Settings opened")
        closePage(found.surface ?: return false, found.packageName, shown)
        return true
    }

    /** [surface] is null for a page that only leaves a trace in the history. */
    private class FoundPage(val surface: GuardSurface?, val packageName: String, val isOwnPage: Boolean)

    private fun pageToClose(watchedVisible: List<String>, event: AccessibilityEvent?, shown: List<ShownWindow>): FoundPage? {
        val isChildDevice = SelfProtection.isChildPhone(applicationContext)
        val protectsItself = isChildDevice || SelfProtection.isEnabled(applicationContext)
        if (!protectsItself && GameLockoutCoordinator.currentlyLockedPackages.isEmpty()) return null

        val pages = systemPages(watchedVisible, event, shown)
        val held = heldOnEntry ?: heldAccess().also { heldOnEntry = it }
        if (protectsItself) {
            for (page in pages) {
                val surface = SelfProtectionPolicy.surfaceOf(page, ownLabels, termsOf(page.packageName), held) ?: continue
                return FoundPage(surface, page.packageName, isOwnPage = true)
            }
            if (SelfProtection.isLockedDown(applicationContext)) {
                pages.firstOrNull(SelfProtectionPolicy::isClosedInLockdown)
                    ?.let { return FoundPage(GuardSurface.LOCKDOWN, it.packageName, isOwnPage = true) }
            }
        }
        // On an adult's phone the wider rules only leave a trace, and only while something is locked.
        if (!isChildDevice && GameLockoutCoordinator.currentlyLockedPackages.isEmpty()) return null
        val text = pages.joinToString(" ") { it.text }
        val viewIds = pages.flatMapTo(mutableSetOf()) { it.viewIds }
        // One window of the installer that is not an update is enough to judge the installer as before.
        val updating = pages.filter { it.packageName in SelfProtectionPolicy.INSTALLERS && it.text.isNotBlank() }
            .groupBy { it.packageName }
            .filterValues { all -> all.all { SelfProtectionPolicy.isOwnUpdate(it, ownLabels, termsOf(it.packageName)) } }.keys
        val sensitivePkg = (watchedVisible - updating).firstOrNull {
            ChildModePolicy.isSensitiveSettingsPage(
                packageName = it,
                windowText = text,
                activityClass = windowClassByPackage[it],
                viewIds = viewIds,
                localizedDestructiveTerms = settingsLabels(it, ChildModePolicy.DESTRUCTIVE_STRING_RESOURCES),
                screenTitle = windowTitleByPackage[it],
                localizedSensitiveTitles = settingsLabels(it, ChildModePolicy.SENSITIVE_TITLE_RESOURCES)
            )
        } ?: return null
        return FoundPage(GuardSurface.CHILD_SETTINGS.takeIf { isChildDevice }, sensitivePkg, isOwnPage = false)
    }

    /** One page on its way out. It ends when nothing of it was seen for [CLOSE_LINGER_MS]. */
    private class Closing {
        /** Set for a page where one tap is enough to remove OmniGuard. */
        var leaving: GuardSurface? = null
        var askedAtMs: Long? = null
        var backAtMs: Long? = null
        var goneSinceMs: Long? = null
        var isHomeAskedFor = false
        var cancels = 0
    }

    private var closing: Closing? = null
    private var closesAfterUnlock = false
    private val closeHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val closeStep: Runnable = Runnable { checkClosing() }

    private fun closePage(surface: GuardSurface, pkg: String, shown: List<ShownWindow>) {
        val run = closing ?: Closing().also { closing = it }
        pushOut(run, surface, pkg, shown)
        nextCloseStep()
    }

    private fun nextCloseStep() {
        closeHandler.removeCallbacks(closeStep)
        closeHandler.postDelayed(closeStep, CLOSE_STEP_MS)
    }

    private fun startWatching() {
        if (!SelfProtection.mustBlock(applicationContext)) return
        if (closing == null) closing = Closing()
        checkClosing()
    }

    private fun stopClosing() {
        closeHandler.removeCallbacks(closeStep)
        closing = null
        removeShield()
    }

    /** The phone is locked or the screen is off. What is open now is closed after unlocking. */
    private fun pauseClosing() {
        if (closing != null) closesAfterUnlock = true
        waitingOwnerPage = null
        stopClosing()
    }

    /** Looks by itself. An event that is lost or late must not leave the page open. */
    private fun checkClosing() {
        val run = closing ?: return
        if (OwnerWindow.isOpen()) {
            closesAfterUnlock = false
            return stopClosing()
        }
        if (getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked == true) return pauseClosing()
        val shown = refreshVisiblePackages()
        val watched = UrlBarGamingWatcher.interactiveWindowPackages.filter { it in WATCHED_SYSTEM_PACKAGES }
        val found = if (watched.isEmpty()) null else pageToClose(watched, null, shown)
        val surface = found?.surface
        val nowMs = android.os.SystemClock.elapsedRealtime()
        if (surface != null) {
            pushOut(run, surface, found.packageName, shown)
        } else {
            if (run.leaving != null && !run.isHomeAskedFor) goHomeFor(run)
            run.cancels = 0
            val since = run.goneSinceMs ?: nowMs.also { run.goneSinceMs = it }
            if (nowMs - since >= CLOSE_LINGER_MS) {
                closesAfterUnlock = false
                return stopClosing()
            }
        }
        nextCloseStep()
    }

    /** One step. It is repeated while the page can be seen, so nothing here may depend on having been done before. */
    private fun pushOut(run: Closing, surface: GuardSurface, pkg: String, shown: List<ShownWindow>) {
        val nowMs = android.os.SystemClock.elapsedRealtime()
        // It was gone and came back, for example from the recent apps.
        if (run.goneSinceMs != null) {
            run.isHomeAskedFor = false
            run.askedAtMs = null
        }
        run.goneSinceMs = null
        // Android lets this cover lie on the device admin page too. App starts are refused there.
        showAccessibilityOverlayShield(surface.explanation, SHIELD_TITLE)
        if (surface == GuardSurface.SAFE_MODE) {
            goBackOnce(run, nowMs)
            return
        }
        val mayAsk = run.askedAtMs.let { it == null || nowMs - it >= ASK_AGAIN_MS }
        if (surface.isLeftAtOnce) run.leaving = surface
        val leaving = run.leaving
        if (leaving == null) {
            if (mayAsk) {
                run.askedAtMs = nowMs
                BlockerLauncher.launch(this, LockedAppActivity.ownerPageIntent(this, surface, pkg))
            }
            return
        }
        // The PIN page waits for the home screen, which would cover it otherwise.
        if (mayAsk && waitingOwnerPage == null) {
            run.askedAtMs = nowMs
            waitingOwnerPage = LockedAppActivity.ownerPageIntent(this, leaving, pkg)
            ownerPageHandler.removeCallbacksAndMessages(null)
            ownerPageHandler.postDelayed(::showWaitingOwnerPage, HOME_WAIT_MS)
        }
        // Home alone leaves the page alive in the recent apps. Its own Cancel button ends it, and the dialog before it.
        val cancelled = surface.isLeftAtOnce && run.cancels < 3 && pressCancel(pkg, shown)
        if (cancelled) run.cancels++
        if (!cancelled && surface.isLeftAtOnce) goBackOnce(run, nowMs)
        if (!cancelled || accessibilityShieldView == null) goHomeFor(run)
    }

    private fun goHomeFor(run: Closing) {
        run.isHomeAskedFor = true
        performGlobalAction(GLOBAL_ACTION_HOME)
    }

    private fun goBackOnce(run: Closing, nowMs: Long) {
        if (run.backAtMs?.let { nowMs - it < ASK_AGAIN_MS } == true) return
        run.backAtMs = nowMs
        performGlobalAction(GLOBAL_ACTION_BACK)
    }

    private fun pressCancel(pkg: String, shown: List<ShownWindow>): Boolean {
        fun find(node: AccessibilityNodeInfo, id: String, depth: Int): AccessibilityNodeInfo? {
            if (node.viewIdResourceName == id) return node
            if (depth > 14) return null
            return (0 until node.childCount.coerceAtMost(60)).firstNotNullOfOrNull { i -> node.getChild(i)?.let { find(it, id, depth + 1) } }
        }
        return runCatching {
            shown.filter { it.root.packageName?.toString() == pkg }.any { window ->
                CANCEL_BUTTONS.any { find(window.root, it, 0)?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true }
            }
        }.getOrDefault(false)
    }

    private val ownerPageHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var waitingOwnerPage: android.content.Intent? = null

    private fun showWaitingOwnerPage() {
        ownerPageHandler.removeCallbacksAndMessages(null)
        val page = waitingOwnerPage ?: return
        waitingOwnerPage = null
        if (!OwnerWindow.isOpen()) BlockerLauncher.launch(this, page)
    }

    /** One entry for each visible window of a watched app. */
    private fun systemPages(watched: List<String>, event: AccessibilityEvent?, shown: List<ShownWindow>): List<SystemPage> {
        val eventPkg = event?.packageName?.toString().orEmpty()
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
        val fromWindows = runCatching { shown.mapNotNull { page(it.root, it.title) } }.getOrDefault(emptyList())
        val pages = fromWindows.ifEmpty { listOfNotNull(rootInActiveWindow?.let { page(it, null) }) }
        // The event itself names a dialog whose window cannot be read yet.
        val announced = if (event != null && eventPkg in watched && event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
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
        // Google renames the app of the permission pages, but not the names inside it.
        listOf(pkg, SelfProtectionPolicy.PERMISSION_CONTROLLER.takeIf { pkg in SelfProtectionPolicy.PERMISSION_APPS })
            .firstNotNullOfOrNull { owner -> owner?.let { res.getIdentifier(name, "string", it) }?.takeIf { it != 0 } }
            ?.let(res::getString)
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

    private fun onAddressText(pkg: String, address: String) {
        if (isShorts(address)) {
            val nowMs = android.os.SystemClock.elapsedRealtime()
            if (nowMs - lastShortsBackAtMs >= 350L) {
                lastShortsBackAtMs = nowMs
                leaveShorts()
            } else {
                scheduleShortsRecheck()
            }
            return
        }
        if (UrlBarGamingWatcher.inspectUrlText(pkg, address) != null) tickGate.request()
    }

    private fun scheduleShortsRecheck() {
        readHandler.removeCallbacks(trailingRead)
        readHandler.postDelayed(trailingRead, 450L)
    }

    private fun leaveShorts() {
        performGlobalAction(GLOBAL_ACTION_BACK)
        runCatching {
            android.widget.Toast.makeText(applicationContext, "Shorts are turned off on this phone.", android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    override fun onInterrupt() {}
}
