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

    /** What the windows on screen are called, by app. */
    @Volatile
    internal var windowTitles: Map<String, Set<String>> = emptyMap()

    /** An address or an empty address bar was read since the service started, so nothing has to be remembered. */
    @Volatile
    internal var addressSeen = false
        private set

    /** The page of [OpenPageMemory], unless the service has read another one in the meantime. */
    internal fun restorePage(page: UrlMatchObservation) {
        if (!addressSeen) _lastMatch.compareAndSet(null, page)
    }

    /** Takes back what [restorePage] did, without claiming that an address was read. */
    internal fun dropRestoredPage(page: UrlMatchObservation) {
        _lastMatch.compareAndSet(page, null)
    }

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
        if (matched != null || WebAddress.leadingAddress(text) != null) addressSeen = true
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
        addressSeen = true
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
        windowTitles = emptyMap()
        addressSeen = false
        OpenPageMemory.onServiceStopped()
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

/** What an event said. Android may use the event itself again before it is looked at on the reading thread. */
internal class SeenEvent(val type: Int, val packageName: String, val texts: List<String>)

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

        /** When nothing proves that the home screen or the PIN page is there, the cover ends after this time. */
        private const val PINNED_MS = 5_000L

        /** How long a tap that leads to a protected page covers the screen, and how long a page may take to be read. */
        private const val TAP_COVER_MS = 700L
        private const val UNREAD_COVER_MS = 1_500L

        /** An app that hangs holds up the reading for 5 seconds. */
        private const val READ_HANG_MS = 6_000L

        /** Faster presses could count as a double press, which opens the recent apps on some phones. */
        private const val HOME_GAP_MS = 400L

        /** A page that was away for less than this only flickered. */
        private const val REOPENED_AFTER_MS = 500L
        private const val LOCK_GAP_MS = 10_000L

        /** How long and how often the name of a page is looked up while its content is hidden. */
        private const val HIDDEN_LOOK_MS = 3_000L
        private const val HIDDEN_STEP_MS = 100L
        private const val HIDDEN_LAST_LOOK_MS = 300L
        private const val NAMED_FRESH_MS = 10_000L

        private const val WINDOWS = "windows"
        private const val YOUTUBE = "com.google.android.youtube"
        private const val SHORTS_STEP_MS = 250L
        private const val SHORTS_BACK_GAP_MS = 500L
        private const val SHORTS_GONE_MS = 400L
        private const val SHORTS_BACKS = 3
        private const val SHORTS_TITLE = "No Shorts here"
        private const val SHORTS_TEXT = "Shorts are turned off on this phone."
        private const val SHORTS_BREAK_TEXT = "YouTube is taking a 2-minute break, because Shorts were opened again and again."
        private val SHORTS_VIEWS = listOf(
            "shorts_player_view", "reel_player_page_container", "reel_watch_fragment_root", "shorts_container", "reel_recycler"
        ).map { "$YOUTUBE:id/$it" }

        /** Tests look at the result right after an event. */
        @androidx.annotation.VisibleForTesting
        internal var readsAtOnce = false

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
            TamperTimeout.onAttempt()
            svc.closesAfterUnlock = true
            svc.showAccessibilityOverlayShield(GuardSurface.DEVICE_ADMIN.explanation, SHIELD_TITLE)
            val locked = svc.performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
            svc.lastLockAtMs = android.os.SystemClock.elapsedRealtime()
            // Android's "OK" dialog comes after this answer. It is cancelled while the screen still goes off.
            svc.closeHandler.post(svc::startWatching)
            return locked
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
            activeInstance?.let { svc -> 
                svc.closeHandler.post {
                    if (!svc.closesAfterUnlock || !SelfProtection.mustBlock(svc.applicationContext)) return@post
                    // Before anything is read: whoever unlocked may already tap where the button is.
                    svc.showAccessibilityOverlayShield(GuardSurface.DEVICE_ADMIN.explanation, SHIELD_TITLE)
                    val run = svc.closing ?: svc.newClosing()
                    run.coverUntilMs = android.os.SystemClock.elapsedRealtime() + TAP_COVER_MS
                    svc.startWatching()
                }
            }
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

    /** Lets a cover that is up stay up. One that the PIN page took away stays away. */
    private fun keepShield() {
        if (accessibilityShieldView == null) return
        mainHandler.removeCallbacks(shieldTimeout)
        mainHandler.postDelayed(shieldTimeout, SHIELD_MS)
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
                        if (closing == null && shortsRun == null) removeShield()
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
    /**
     * Pages of other apps are read here and never on the main thread. Reading waits for the other app, up to 5 seconds
     * when it hangs, and Settings removes device admin when the main thread does not answer it within 2 seconds.
     */
    private val reading = lazy { android.os.HandlerThread("page-reader").apply { start() } }
    private val readingHandler by lazy { android.os.Handler(reading.value.looper) }

    private fun onReader(work: () -> Unit) {
        if (readsAtOnce) work() else readingHandler.post { runCatching(work) }
    }

    /** Apps whose page is going to be read anyway. */
    private val waitingToBeRead = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    @Volatile
    private var lastTamperLogMs: Long = 0L
    private val windowClassByPackage = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val windowTitleByPackage = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** The last activity of each app. A dialog on top of it reports a class that says nothing. */
    private val hostClassByPackage = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val settingsLabelCache = java.util.concurrent.ConcurrentHashMap<String, Set<String>>()
    private val termsCache = java.util.concurrent.ConcurrentHashMap<String, SystemTerms>()

    /** Read when system pages are entered: a page must not close because its switch was just turned on there. */
    @Volatile
    private var heldOnEntry: HeldAccess? = null
    private var lastInterceptedPkg: String? = null
    private var lastInterceptedAtMs: Long = 0L

    /** A page that loads or scrolls sends many events. Each browser is read once per [READ_GAP_MS] and once at the end. */
    private val lastReadAtMs = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val readHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val trailingRead = Runnable { onReader(::readApps) }

    private fun readApps() {
        val nowMs = android.os.SystemClock.elapsedRealtime()
        val shown = refreshVisiblePackages()
        shown.forEach { lastReadAtMs[it.root.packageName?.toString().orEmpty()] = nowMs }
        readApps(shown)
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
        // A page that is open already sends no event until something on it changes. The second look comes when the
        // less known browsers of this phone are found.
        readHandler.post(trailingRead)
        readHandler.postDelayed(trailingRead, READ_GAP_MS)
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
        readHandler.removeCallbacks(hiddenLook)
        closeHandler.removeCallbacksAndMessages(null)
        if (reading.isInitialized()) reading.value.quitSafely()
        ownerPageHandler.removeCallbacksAndMessages(null)
        shortsHandler.removeCallbacksAndMessages(null)
        removeShield()
        serviceScope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event ?: return
        if (event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            onWindowsChanged()
            return
        }
        val pkg = event.packageName?.toString() ?: return
        if (pkg == applicationContext.packageName) {
            heldOnEntry = null
            // The cover over a page is a window of this app too, but no activity.
            if (event.className?.startsWith("com.omni") == true) hostClassByPackage.clear()
            return
        }
        val eventType = event.eventType
        IdlePauseDetector.recordUiInteraction(pkg)
        if (eventType == AccessibilityEvent.TYPE_VIEW_CLICKED ||
            eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED
        ) {
            if (eventType == AccessibilityEvent.TYPE_VIEW_CLICKED) coverBeforeThePageOpens(pkg, event)
            return
        }
        if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            tickGate.request()
            if (isAnotherApp(pkg, event.className)) {
                OwnerWindow.onLeftForAnotherApp()
                heldOnEntry = null
                hostClassByPackage.clear()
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
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED && (UrlBarGamingWatcher.isBrowser(pkg) || pkg == YOUTUBE) &&
            pkg !in GameLockoutCoordinator.currentlyLockedPackages && waitsForNextRead(pkg)
        ) {
            return
        }

        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && pkg in WATCHED_SYSTEM_PACKAGES) {
            // Content-changed events carry the class of a view, so only window changes update this.
            val className = event.className?.toString().orEmpty()
            windowClassByPackage[pkg] = className
            // Going on from Settings to the installer starts something new there.
            if (pkg in SelfProtectionPolicy.SETTINGS_APPS && pkg !in PAGE_COMPANIONS) hostClassByPackage.keys.retainAll(setOf(pkg))
            if (className.isNotEmpty() && !className.startsWith("android")) hostClassByPackage[pkg] = className
            windowTitleByPackage[pkg] = event.text.firstOrNull()?.toString().orEmpty()
            coverBeforeReading(pkg)
        }
        if (UrlBarGamingWatcher.isBrowser(pkg) || pkg == YOUTUBE) lastReadAtMs[pkg] = android.os.SystemClock.elapsedRealtime()
        val seen = SeenEvent(eventType, pkg, event.text.map { it?.toString().orEmpty() })
        // A window change may carry the only text of a dialog. Of the many content changes one is enough.
        if (eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) onReader { read(seen) }
        else if (waitingToBeRead.add(pkg)) onReader {
            waitingToBeRead.remove(pkg)
            read(seen)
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
                putExtra(LockedAppActivity.EXTRA_REASON, "This app is taking a break.")
            }
            BlockerLauncher.launch(this, intent)
            return
        }
    }

    private fun read(seen: SeenEvent) {
        val shown = refreshVisiblePackages()
        if (guardSystemPages(seen, shown)) return
        if (UrlBarGamingWatcher.shouldInterceptPackage(
                seen.packageName, GameLockoutCoordinator.currentlyLockedPackages, GameLockoutCoordinator.drillModeEnabled,
                selfPackage = applicationContext.packageName
            ) && seen.type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        ) return
        readApps(shown)
    }

    /** Android's own report. It does not depend on the app that opened the window. */
    private fun onWindowsChanged() {
        if (!SelfProtection.mustBlock(applicationContext) || !waitingToBeRead.add(WINDOWS)) return
        onReader {
            waitingToBeRead.remove(WINDOWS)
            val shown = refreshVisiblePackages()
            if (guardSystemPages(null, shown)) return@onReader
            hiddenUntilMs = android.os.SystemClock.elapsedRealtime() + HIDDEN_LOOK_MS
            looksAgain = true
            findHiddenPage()
        }
    }

    /** True while an app's window is on screen whose content Android does not show to this service. */
    @Volatile
    private var hasHiddenWindow = false
    private val namedPages = PagesInFront()

    @Volatile
    private var hiddenUntilMs = 0L

    /** Android writes down the name of a page a moment after its window. */
    @Volatile
    private var looksAgain = false
    private val hiddenLook = Runnable {
        onReader {
            refreshVisiblePackages()
            findHiddenPage()
        }
    }

    /** No event tells about a hidden page, so its name is looked up whenever the windows change, and while one is there. */
    private fun findHiddenPage() {
        readHandler.removeCallbacks(hiddenLook)
        val found = hiddenPage()
        if (found != null) {
            onMain { closePage(found) }
            return
        }
        if (hasHiddenWindow && android.os.SystemClock.elapsedRealtime() < hiddenUntilMs) {
            readHandler.postDelayed(hiddenLook, HIDDEN_STEP_MS)
        } else if (looksAgain) {
            looksAgain = false
            readHandler.postDelayed(hiddenLook, HIDDEN_LAST_LOOK_MS)
        }
    }

    private fun hiddenPage(): FoundPage? {
        if (!SelfProtection.mustBlock(applicationContext)) return null
        val surface = if (SelfProtection.isLockedDown(applicationContext)) GuardSurface.LOCKDOWN else GuardSurface.PARENT_PAGE
        val now = System.currentTimeMillis()
        val isOwner = DeviceOwnerEnforcer.isDeviceOwner(this)
        val named = namedPages.look(applicationContext).lastOrNull {
            SelfProtectionPolicy.isClosedUnread(it.page) &&
                !(isOwner && it.page.packageName !in SelfProtectionPolicy.PERMISSION_APPS) &&
                // A page whose app was ended may never be reported as closed. Then there is no window either.
                (now - it.resumedAtUtc < NAMED_FRESH_MS || hasHiddenWindow || it.page.packageName in UrlBarGamingWatcher.interactiveWindowPackages)
        }
        // Up to Android 13 the page can be read, and then only the one about OmniGuard is closed.
        if (named != null && (surface == GuardSurface.LOCKDOWN || !canBeRead(named.page))) {
            return FoundPage(surface, named.page.packageName, isOwnPage = true)
        }
        // Without Usage Access nothing has a name, and it is only gone when somebody took it away.
        if (surface == GuardSurface.LOCKDOWN && hasHiddenWindow &&
            !com.omnimonitor.app.core.PermissionChecker.hasUsageStatsPermission(this)
        ) return FoundPage(surface, SelfProtectionPolicy.PERMISSION_CONTROLLER, isOwnPage = true)
        return null
    }

    private fun canBeRead(page: SystemPage) =
        page.packageName in SelfProtectionPolicy.PERMISSION_APPS && page.packageName in UrlBarGamingWatcher.interactiveWindowPackages

    /** One tap before the protected page. */
    private fun coverBeforeThePageOpens(pkg: String, event: AccessibilityEvent) {
        if (pkg !in SelfProtectionPolicy.SETTINGS_APPS || !SelfProtection.mustBlock(applicationContext)) return
        val texts = event.text.mapNotNull { it?.toString() } + listOfNotNull(event.contentDescription?.toString())
        if (SelfProtectionPolicy.leadsToProtectedPage(texts, ownLabels, termsOf(pkg))) {
            expectPage { coverUntilMs = android.os.SystemClock.elapsedRealtime() + TAP_COVER_MS }
        }
    }

    /** Only the name of the page is known yet. */
    private fun coverBeforeReading(pkg: String) {
        if (!SelfProtection.mustBlock(applicationContext)) return
        val page = pageOf(pkg, "", windowTitleByPackage[pkg].orEmpty(), emptySet())
        // Pages that have to be left need more than the PIN page on top, so those are read first.
        if (SelfProtectionPolicy.isCoveredWhileRead(pkg, page.activityClass)) {
            expectPage { unreadUntilMs = android.os.SystemClock.elapsedRealtime() + UNREAD_COVER_MS }
        } else closedByName(page)?.let { closePage(FoundPage(it, pkg, isOwnPage = true)) }
    }

    private fun expectPage(until: Closing.() -> Unit) {
        val run = closing ?: newClosing()
        run.until()
        if (!run.wasFound) showAccessibilityOverlayShield("One moment…", "OmniGuard")
        nextCloseStep()
    }

    private fun closedByName(page: SystemPage): GuardSurface? = when {
        !SelfProtectionPolicy.isClosedByName(page) -> null
        SelfProtection.isLockedDown(applicationContext) -> GuardSurface.LOCKDOWN
        TamperTimeout.isActive() -> GuardSurface.TIME_OUT
        page.packageName !in SelfProtectionPolicy.INSTALLERS && SelfProtection.settingsNeedPin(applicationContext) &&
            !OwnerWindow.isSettingsOpen() -> GuardSurface.SETTINGS_PIN
        else -> null
    }

    /**
     * Asks Android which windows are on screen now, and returns their roots. Events alone are not enough: going Home
     * from an app sends one from the launcher, which this service does not always look at.
     */
    internal fun refreshVisiblePackages(): List<ShownWindow> = runCatching {
        val all = windows.map { it to it.root }
        hasHiddenWindow = all.any { (window, root) ->
            root == null && window.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION
        }
        val shown = all.mapNotNull { (window, root) -> root?.let { window.isInPictureInPictureMode to ShownWindow(it, window.title) } }
        fun packagesOf(floating: Boolean) =
            shown.filter { it.first == floating }.mapNotNullTo(mutableSetOf()) { it.second.root.packageName?.toString() }
        val fullSize = packagesOf(floating = false)
        val floating = packagesOf(floating = true)
        UrlBarGamingWatcher.interactiveWindowPackages = fullSize + floating
        UrlBarGamingWatcher.pictureInPicturePackages = floating - fullSize
        UrlBarGamingWatcher.windowTitles = shown.groupBy({ it.second.root.packageName?.toString().orEmpty() }, { it.second.title?.toString() })
            .mapValues { (_, titles) -> titles.filterNotNullTo(mutableSetOf()) }
        shown.map { it.second }
    }.getOrDefault(emptyList())

    private fun readApps(shown: List<ShownWindow>) {
        val roots = shown.map { it.root }.ifEmpty { listOfNotNull(rootInActiveWindow) }
        val inBrowser = readBrowsers(roots)
        if (!UrlBarGamingWatcher.blockYoutubeShortsEnabled || ParentModeManager.isActive(this)) {
            if (shortsRun != null) onMain(::endShorts)
            return
        }
        val youtube = roots.filter { it.packageName?.toString() == YOUTUBE }
        val isOpen = inBrowser.shorts || youtube.any(::showsShorts) ||
            ShortsBreak.isActive() && (inBrowser.youtube || youtube.isNotEmpty() && YOUTUBE !in UrlBarGamingWatcher.pictureInPicturePackages)
        if (isOpen) onMain(::closeShorts) else if (shortsRun != null) onMain(::onShortsGone)
    }

    private class InBrowser(val shorts: Boolean, val youtube: Boolean)

    /** Only the browser's own windows count: in split screen the app beside it may show an address too. */
    private fun readBrowsers(roots: List<AccessibilityNodeInfo>): InBrowser {
        var shorts = false
        var youtube = false
        val byBrowser = roots.groupBy { it.packageName?.toString().orEmpty() }.filterKeys(UrlBarGamingWatcher::isBrowser)
        for ((browser, windows) in byBrowser) {
            val readings = windows.map { BrowserAddressReader.read(browser, it) }
            val shown = readings.filterIsInstance<AddressReading.Shown>().map { it.text }
            if (shown.any(::isShorts)) shorts = true
            if (shown.any { WebAddress.leadingAddress(it)?.let(WebAddress::hostOf)?.let(::isYoutube) == true }) youtube = true
            // One browser can have two windows. A blocked page in either of them counts.
            val text = shown.firstOrNull(UrlBarGamingWatcher::isLimitedPage) ?: shown.firstOrNull()
            if (text != null) {
                if (!isShorts(text) && UrlBarGamingWatcher.inspectUrlText(browser, text) != null) tickGate.request()
            } else if (AddressReading.Empty in readings) UrlBarGamingWatcher.onAddressCleared(browser)
        }
        return InBrowser(shorts, youtube)
    }

    private fun isYoutube(host: String) = host.removePrefix("www.").removePrefix("m.") == "youtube.com"

    private fun isShorts(address: String) =
        UrlBarGamingWatcher.blockYoutubeShortsEnabled && !ParentModeManager.isActive(this) && address.contains("youtube.com/shorts", ignoreCase = true)

    /** The player fills the screen. A row of Shorts on the start page of YouTube does not. */
    private fun showsShorts(root: AccessibilityNodeInfo): Boolean = runCatching {
        val whole = android.graphics.Rect().also(root::getBoundsInScreen)
        SHORTS_VIEWS.any { id ->
            root.findAccessibilityNodeInfosByViewId(id).orEmpty().any { node ->
                val part = android.graphics.Rect().also(node::getBoundsInScreen)
                part.height() * 2 >= whole.height()
            }
        }
    }.getOrDefault(false)

    /** One Short on its way out. */
    private class ShortsRun {
        var backs = 0
        var backAtMs: Long? = null
        var homeAtMs: Long? = null
        var goneSinceMs: Long? = null
    }

    @Volatile
    private var shortsRun: ShortsRun? = null
    private val shortsHandler = android.os.Handler(android.os.Looper.getMainLooper())

    private fun nextShortsStep() {
        shortsHandler.removeCallbacksAndMessages(null)
        shortsHandler.postDelayed({ onReader(::readApps) }, SHORTS_STEP_MS)
    }

    /** Covered at once, so that no part of the video pays off. Back is repeated until the Short is gone. */
    private fun closeShorts() {
        // A protected page matters more, and its cover lies on everything.
        if (closing != null) return nextShortsStep()
        val nowMs = android.os.SystemClock.elapsedRealtime()
        val run = shortsRun ?: ShortsRun().also {
            shortsRun = it
            if (!ShortsBreak.isActive()) ShortsBreak.onOpened()
        }
        run.goneSinceMs = null
        val isBreak = ShortsBreak.isActive()
        showAccessibilityOverlayShield(if (isBreak) SHORTS_BREAK_TEXT else SHORTS_TEXT, SHORTS_TITLE)
        if (!isBreak && run.backs < SHORTS_BACKS) {
            if (run.backAtMs.let { it == null || nowMs - it >= SHORTS_BACK_GAP_MS }) {
                run.backAtMs = nowMs
                run.backs++
                performGlobalAction(GLOBAL_ACTION_BACK)
            }
        } else if (run.homeAtMs.let { it == null || nowMs - it >= ASK_AGAIN_MS }) {
            run.homeAtMs = nowMs
            performGlobalAction(GLOBAL_ACTION_HOME)
        }
        nextShortsStep()
    }

    private fun onShortsGone() {
        val run = shortsRun ?: return
        val nowMs = android.os.SystemClock.elapsedRealtime()
        val since = run.goneSinceMs ?: nowMs.also { run.goneSinceMs = it }
        if (nowMs - since >= SHORTS_GONE_MS) endShorts() else nextShortsStep()
    }

    private fun endShorts() {
        shortsHandler.removeCallbacksAndMessages(null)
        shortsRun = null
        if (closing == null) removeShield()
    }

    /** Closes a system page that could weaken the guard. Returns true when one was closed. */
    private fun guardSystemPages(seen: SeenEvent?, shown: List<ShownWindow>): Boolean {
        val watchedVisible = (UrlBarGamingWatcher.interactiveWindowPackages + listOfNotNull(seen?.packageName))
            .filter { it in WATCHED_SYSTEM_PACKAGES }
        if (watchedVisible.isEmpty()) return false
        // The home screen changes all the time, and its uninstall dialog announces itself with a window change.
        val isHomeOnly = if (seen == null) watchedVisible.all { it in SelfProtectionPolicy.LAUNCHERS_WITH_DIALOG }
        else seen.type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED && seen.packageName in SelfProtectionPolicy.LAUNCHERS_WITH_DIALOG
        if (isHomeOnly && !SelfProtection.isChildPhone(applicationContext)
        ) return false
        val found = pageToClose(watchedVisible, seen, shown) ?: return false
        if (OwnerWindow.isOpen()) return false
        // A page that is not read yet, or one that the owner opened with the PIN, is no attempt.
        if (found.surface != GuardSurface.INSTALLER_PAGE && !OwnerWindow.ranOut()) logTamperAttempt(found)
        if (found.surface == null) return false
        cancelOnPage(found, shown)
        onMain { closePage(found) }
        return true
    }

    /** [surface] is null for a page that only leaves a trace in the history. */
    private class FoundPage(val surface: GuardSurface?, val packageName: String, val isOwnPage: Boolean) {
        /** Its own Cancel button was pressed. */
        var isCancelled = false
    }

    /** Waits for the other app, so it belongs to the reading thread. The cover is there first. */
    private fun cancelOnPage(found: FoundPage, shown: List<ShownWindow>) {
        if (found.surface?.isLeftAtOnce != true || (closing?.cancels ?: 0) >= 3) return
        onMain { showAccessibilityOverlayShield(found.surface.explanation, SHIELD_TITLE) }
        found.isCancelled = pressCancel(found.packageName, shown)
    }

    private fun pageToClose(watchedVisible: List<String>, seen: SeenEvent?, shown: List<ShownWindow>): FoundPage? {
        val isChildDevice = SelfProtection.isChildPhone(applicationContext)
        val protectsItself = isChildDevice || SelfProtection.isEnabled(applicationContext)
        if (!protectsItself && GameLockoutCoordinator.currentlyLockedPackages.isEmpty()) return null

        val pages = systemPages(watchedVisible, seen, shown)
        val held = heldOnEntry ?: heldAccess().also { heldOnEntry = it }
        if (protectsItself) {
            for (page in pages) {
                val surface = SelfProtectionPolicy.surfaceOf(page, ownLabels, termsOf(page.packageName), held) ?: continue
                if (surface == GuardSurface.INSTALLER_PAGE && OwnerWindow.isUpdateExpected()) continue
                if (surface == GuardSurface.ACCESSIBILITY && OwnerWindow.isAccessibilityOpen()) continue
                return FoundPage(surface, page.packageName, isOwnPage = true)
            }
            for (page in pages) return FoundPage(closedByName(page) ?: continue, page.packageName, isOwnPage = true)
        }
        // On an adult's phone the wider rules only leave a trace, and only while something is locked.
        if (!isChildDevice && GameLockoutCoordinator.currentlyLockedPackages.isEmpty()) return null
        // One window of the installer that is no install is enough to judge the installer as before.
        val installer = pages.filter { it.packageName in SelfProtectionPolicy.INSTALLERS && it.text.isNotBlank() }
            .groupBy({ it.packageName }, { SelfProtectionPolicy.installerAction(it, termsOf(it.packageName)) })
        val updating = installer.filterValues { actions ->
            actions.all { it == InstallerAction.INSTALL || it == InstallerAction.UNKNOWN && OwnerWindow.isUpdateExpected() }
        }.keys
        val judged = pages.filter { it.packageName !in updating }
        val text = judged.joinToString(" ") { it.text }
        val viewIds = judged.flatMapTo(mutableSetOf()) { it.viewIds }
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
        val surface = when {
            !isChildDevice -> null
            installer[sensitivePkg]?.let { InstallerAction.UNINSTALL !in it } == true -> GuardSurface.INSTALLER_PAGE
            else -> GuardSurface.CHILD_SETTINGS
        }
        return FoundPage(surface, sensitivePkg, isOwnPage = false)
    }

    /** One page on its way out. It ends when nothing of it was seen for [CLOSE_LINGER_MS]. */
    private class Closing {
        /** Set for a page where one tap is enough to remove OmniGuard. */
        var leaving: GuardSurface? = null
        var askedAtMs: Long? = null
        var backAtMs: Long? = null
        var goneSinceMs: Long? = null
        var isHomeAskedFor = false
        var homeAtMs: Long? = null

        @Volatile
        var cancels = 0

        /** False while the page is only expected, because of a tap or of its name. */
        var wasFound = false
        var coverUntilMs = 0L
        var unreadUntilMs = 0L

        /** Since when the installer shows something that could not be recognised yet. */
        var unknownSinceMs: Long? = null

        /** This visit was already counted as an attempt. */
        var isCounted = false
        var readSinceMs: Long? = null
    }

    @Volatile
    private var closing: Closing? = null

    @Volatile
    private var closesAfterUnlock = false
    private var lastLockAtMs: Long? = null
    private val closeHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val closeStep: Runnable = Runnable { checkClosing() }

    /** A page that was open before the phone was locked is no new attempt. It would lock the phone for ever. */
    private fun newClosing() = Closing().also {
        it.isCounted = closesAfterUnlock || OwnerWindow.ranOut()
        closing = it
    }

    private fun closePage(found: FoundPage) {
        if (OwnerWindow.isOpen()) return
        pushOut(closing ?: newClosing(), found)
        nextCloseStep()
    }

    private fun nextCloseStep() {
        closeHandler.removeCallbacks(closeStep)
        closeHandler.postDelayed(closeStep, CLOSE_STEP_MS)
    }

    private fun startWatching() {
        if (!SelfProtection.mustBlock(applicationContext)) return
        if (closing == null) newClosing()
        checkClosing()
    }

    private fun stopClosing() {
        closeHandler.removeCallbacks(closeStep)
        closing = null
        removeShield()
    }

    /** The phone is locked or the screen is off. What is open now is closed after unlocking. */
    private fun pauseClosing() {
        if (closing?.wasFound == true) closesAfterUnlock = true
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
        val nowMs = android.os.SystemClock.elapsedRealtime()
        val readSince = run.readSinceMs
        if (readSince != null) {
            // Something on the screen hangs. What was covered stays covered meanwhile.
            if (nowMs - readSince < READ_HANG_MS) keepShield()
            nextCloseStep()
            return
        }
        run.readSinceMs = nowMs
        onReader {
            val look = runCatching(::look).getOrNull()
            onMain {
                run.readSinceMs = null
                if (closing === run) {
                    if (look != null) onLook(run, look)
                    if (closing === run) nextCloseStep()
                }
            }
        }
    }

    private class Look(val found: FoundPage?, val isReadable: Boolean, val isElsewhere: Boolean)

    private fun look(): Look {
        val shown = refreshVisiblePackages()
        val visible = UrlBarGamingWatcher.interactiveWindowPackages - UrlBarGamingWatcher.pictureInPicturePackages
        val watched = visible.filter { it in WATCHED_SYSTEM_PACKAGES }
        val found = (if (watched.isEmpty()) null else pageToClose(watched, null, shown)?.takeIf { it.surface != null }) ?: hiddenPage()
        if (found != null) cancelOnPage(found, shown)
        return Look(
            found,
            isReadable = shown.any { it.root.packageName?.toString() in watched && it.root.hasContent() },
            // Our own cover is a window too, so our package proves nothing.
            isElsewhere = visible.any {
                it != packageName && it !in PAGE_COMPANIONS && it !in SelfProtectionPolicy.WATCHED - SelfProtectionPolicy.LAUNCHERS_WITH_DIALOG
            }
        )
    }

    private fun AccessibilityNodeInfo.hasContent() = childCount > 0 || !text.isNullOrBlank()

    private fun onLook(run: Closing, look: Look) {
        if (OwnerWindow.isOpen()) {
            closesAfterUnlock = false
            return stopClosing()
        }
        val nowMs = android.os.SystemClock.elapsedRealtime()
        if (look.found != null) {
            pushOut(run, look.found)
            return
        }
        if (!run.wasFound) {
            if (nowMs < run.coverUntilMs || nowMs < run.unreadUntilMs && !look.isReadable) return keepShield()
            closesAfterUnlock = false
            return stopClosing()
        }
        if (run.leaving != null && !run.isHomeAskedFor) goHomeFor(run)
        run.cancels = 0
        val goneMs = nowMs - (run.goneSinceMs ?: nowMs.also { run.goneSinceMs = it })
        val isConfirmed = look.isElsewhere || BlockerLauncher.isLockScreenVisible
        if (goneMs >= PINNED_MS || goneMs >= CLOSE_LINGER_MS && isConfirmed) {
            closesAfterUnlock = false
            return stopClosing()
        }
        keepShield()
    }

    /** One step. It is repeated while the page can be seen, so nothing here may depend on having been done before. */
    private fun pushOut(run: Closing, found: FoundPage) {
        val surface = found.surface ?: return
        val pkg = found.packageName
        val nowMs = android.os.SystemClock.elapsedRealtime()
        if (surface == GuardSurface.INSTALLER_PAGE && !run.wasFound) {
            // Android fills its question in a moment after the dialog opened. The cover keeps taps away until then.
            val since = run.unknownSinceMs ?: nowMs.also { run.unknownSinceMs = it }
            if (nowMs - since < UNREAD_COVER_MS) return showAccessibilityOverlayShield("One moment…", "OmniGuard")
            logTamperAttempt(found)
        }
        // It was gone and came back, for example from the recent apps.
        run.goneSinceMs?.let { since ->
            run.isHomeAskedFor = false
            run.askedAtMs = null
            run.homeAtMs = null
            if (nowMs - since >= REOPENED_AFTER_MS) run.isCounted = false
        }
        run.goneSinceMs = null
        run.wasFound = true
        // Android lets this cover lie on the device admin page too. App starts are refused there.
        showAccessibilityOverlayShield(surface.explanation, SHIELD_TITLE)
        if (surface == GuardSurface.SAFE_MODE) {
            goBackOnce(run, nowMs)
            return
        }
        if (surface.isLeftAtOnce) {
            // A PIN page that was asked for before this would end up behind the home screen.
            if (run.leaving == null) run.askedAtMs = null
            run.leaving = surface
        }
        val mayAsk = run.askedAtMs.let { it == null || nowMs - it >= ASK_AGAIN_MS }
        val leaving = run.leaving
        if (leaving == null) {
            if (mayAsk) {
                run.askedAtMs = nowMs
                BlockerLauncher.launch(this, LockedAppActivity.ownerPageIntent(this, surface, pkg))
            }
        } else {
            // The PIN page waits for the home screen, which would cover it otherwise.
            if (mayAsk && waitingOwnerPage == null) {
                run.askedAtMs = nowMs
                waitingOwnerPage = LockedAppActivity.ownerPageIntent(this, leaving, pkg)
                ownerPageHandler.removeCallbacksAndMessages(null)
                ownerPageHandler.postDelayed(::showWaitingOwnerPage, HOME_WAIT_MS)
            }
            // Home alone leaves the page alive in the recent apps. Its own Cancel button ends it, and the dialog before it.
            if (found.isCancelled) run.cancels++
            else if (surface.isLeftAtOnce) goBackOnce(run, nowMs)
            if (!found.isCancelled || accessibilityShieldView == null) goHomeFor(run)
        }
        if (surface.startsTimeOut && !run.isCounted) {
            run.isCounted = true
            if (TamperTimeout.onAttempt(nowMs)) lockPhone(nowMs)
        }
    }

    private fun lockPhone(nowMs: Long) {
        if (lastLockAtMs?.let { nowMs - it < LOCK_GAP_MS } == true) return
        lastLockAtMs = nowMs
        closesAfterUnlock = true
        performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
    }

    private fun goHomeFor(run: Closing) {
        run.isHomeAskedFor = true
        val nowMs = android.os.SystemClock.elapsedRealtime()
        if (run.homeAtMs?.let { nowMs - it < HOME_GAP_MS } == true) return
        run.homeAtMs = nowMs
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

    /** All the names that are known for what [pkg] shows now. */
    private fun pageOf(pkg: String, text: String, title: String, viewIds: Set<String>) = SystemPage(
        pkg, text, title, windowClassByPackage[pkg].orEmpty(), viewIds, hostClassByPackage[pkg].orEmpty()
    )

    /** One entry for each visible window of a watched app. */
    private fun systemPages(watched: List<String>, seen: SeenEvent?, shown: List<ShownWindow>): List<SystemPage> {
        fun page(root: AccessibilityNodeInfo, title: CharSequence?): SystemPage? {
            val pkg = root.packageName?.toString() ?: return null
            if (pkg !in watched) return null
            val text = StringBuilder()
            val ids = mutableSetOf<String>()
            collectWindowText(root, text, ids, depth = 0, limit = 60)
            return pageOf(pkg, text.toString(), title?.toString()?.takeIf { it.isNotBlank() } ?: windowTitleByPackage[pkg].orEmpty(), ids)
        }
        val fromWindows = runCatching { shown.mapNotNull { page(it.root, it.title) } }.getOrDefault(emptyList())
        val pages = fromWindows.ifEmpty { listOfNotNull(rootInActiveWindow?.let { page(it, null) }) }
        // The event itself names a dialog whose window cannot be read yet.
        val announced = if (seen != null && seen.packageName in watched && seen.type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            pageOf(seen.packageName, seen.texts.joinToString(" "), windowTitleByPackage[seen.packageName].orEmpty(), emptySet())
        } else null
        return pages + listOfNotNull(announced)
    }

    private fun logTamperAttempt(found: FoundPage) =
        logTamperAttempt(found.packageName, if (found.isOwnPage) found.surface!!.name else "Sensitive Settings opened")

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
            pkg !in PAGE_COMPANIONS && className?.startsWith("android.inputmethodservice") != true &&
            !helpers.isHelper(pkg, className)

    private val helpers by lazy { SystemHelpers(applicationContext) }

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
            SystemTermsReader(::readString).termsFor(pkg, ownLabels.accessibilityService, ownLabels.app)
        }

    private fun readString(pkg: String, name: String): String? = SystemStrings.read(packageManager, pkg, name)

    private fun heldAccess() = HeldAccess(
        deviceOwner = DeviceOwnerEnforcer.isDeviceOwner(this),
        admin = SelfProtection.isAdminActive(this),
        usage = com.omnimonitor.app.core.PermissionChecker.hasUsageStatsPermission(this),
        overlay = android.provider.Settings.canDrawOverlays(this),
        listener = androidx.core.app.NotificationManagerCompat.getEnabledListenerPackages(this).contains(packageName),
        unrestrictedBattery = getSystemService(android.os.PowerManager::class.java).isIgnoringBatteryOptimizations(packageName),
        notifications = com.omnimonitor.app.core.notifications.NotificationAccess.isOn(this)
    )

    /** Labels such as "Force stop" in the phone's current language, read from the Settings app itself. */
    private fun settingsLabels(settingsPackage: String, names: List<String>): Set<String> {
        val locale = resources.configuration.locales.toLanguageTags()
        val key = "$settingsPackage|$locale|${names.first()}"
        return settingsLabelCache.getOrPut(key) {
            names.mapNotNull { readString(settingsPackage, it)?.takeIf(String::isNotBlank) }.toSet()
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

    override fun onInterrupt() {}
}
