package com.omnimonitor.app.feature.lockout

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The trees that real browsers build, with their frames, icons and web page, given to the real service. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class BrowserTreeTest {
    @get:Rule val state = GuardStateRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var service: UrlBarGamingWatcherService
    private val chrome = "com.android.chrome"
    private val matched get() = UrlBarGamingWatcher.lastMatch.value?.matchedDomain

    @Before
    fun setUp() {
        service = Robolectric.buildService(UrlBarGamingWatcherService::class.java).create().get()
        service.stopBackgroundTicksForTest()
        UrlBarGamingWatcherService::class.java.getDeclaredField("activeInstance").apply { isAccessible = true }.set(null, service)
        UrlBarGamingWatcher.onServiceStopped()
        UrlBarGamingWatcher.onServiceStarted()
    }

    @After
    fun tearDown() {
        UrlBarGamingWatcher.blockYoutubeShortsEnabled = false
        service.onDestroy()
    }

    private fun node(
        pkg: String, id: String? = null, text: String? = null, description: String? = null, cls: String = "android.widget.FrameLayout",
        hint: Boolean = false, focused: Boolean = false, rawId: String? = null, vararg children: AccessibilityNodeInfo
    ): AccessibilityNodeInfo = AccessibilityNodeInfo.obtain().apply {
        packageName = pkg
        className = cls
        viewIdResourceName = rawId ?: id?.let { "$pkg:id/$it" }
        this.text = text
        contentDescription = description
        isShowingHintText = hint
        isFocused = focused
        children.forEach { shadowOf(this).addChild(it) }
    }

    private fun show(vararg roots: AccessibilityNodeInfo, eventFrom: String = roots.first().packageName.toString()) {
        shadowOf(service).setWindows(roots.map { root -> AccessibilityWindowInfo.obtain().also { shadowOf(it).setRoot(root) } })
        service.onAccessibilityEvent(
            AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED).apply { packageName = eventFrom; className = "android.view.View" }
        )
        // Past the pause after which the same browser is read again.
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(UrlBarGamingWatcherService.READ_GAP_MS))
    }

    private fun contentChanged(pkg: String) = service.onAccessibilityEvent(
        AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED).apply { packageName = pkg; className = "android.view.View" }
    )

    private fun setWindows(vararg roots: AccessibilityNodeInfo) =
        shadowOf(service).setWindows(roots.map { root -> AccessibilityWindowInfo.obtain().also { shadowOf(it).setRoot(root) } })

    @Test
    fun aBrowserNobodyKnows_isReadByAnyAddressOutsideThePage() {
        val browser = "com.example.freshbrowser"
        fun page(address: String) = node(
            browser, children = arrayOf(
                node(browser, rawId = "", cls = "android.webkit.WebView", children = arrayOf(node(browser, text = "chess.com"))),
                node(browser, id = "title_view", text = address, cls = "android.widget.TextView")
            )
        )
        show(page("poki.com"))
        assertNull("not installed as a browser", matched)
        val component = android.content.ComponentName(browser, "$browser.Main")
        shadowOf(context.packageManager).apply {
            addActivityIfNotPresent(component)
            addIntentFilterForActivity(component, android.content.IntentFilter(android.content.Intent.ACTION_VIEW).apply {
                addCategory(android.content.Intent.CATEGORY_BROWSABLE)
                addCategory(android.content.Intent.CATEGORY_DEFAULT)
                addDataScheme("https")
            })
        }
        UrlBarGamingWatcher.refreshBrowsers(context)
        show(page("wikipedia.org"))
        assertNull("the page itself is never read", matched)
        show(page("poki.com"))
        assertEquals("poki.com", matched)
    }

    @Test
    fun aPageThatIsOpenWhenTheServiceStarts_isReadWithoutAnEvent() {
        setWindows(chromePage("poki.com"))
        UrlBarGamingWatcherService::class.java.getDeclaredMethod("onServiceConnected").apply { isAccessible = true }.invoke(service)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals("poki.com", matched)
    }

    @Test
    fun manyEventsAreReadOnce_andTheLastOneIsNotLost() {
        setWindows(chromePage("wikipedia.org"))
        contentChanged(chrome)
        setWindows(chromePage("poki.com"))
        repeat(10) { contentChanged(chrome) }
        assertNull("still inside the pause", matched)
        shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(UrlBarGamingWatcherService.READ_GAP_MS))
        assertEquals("poki.com", matched)
        // Another window is always read at once.
        setWindows(chromePage("wikipedia.org"))
        service.onAccessibilityEvent(
            AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED).apply { packageName = chrome; className = "x" }
        )
        assertNull(matched)
    }

    @Test
    fun aBlockedPageIsOpenedAgainOnlyWhenItWasTheOneThatIsLocked() {
        fun remember() = show(chromePage("poki.com/en/g/subway-surfers"))
        remember()
        assertNull("without the name filter the page is still there", BlockedPage.reopenIntent("webgame:poki.com", namesAreFiltered = false))
        assertNull(BlockedPage.reopenIntent("com.example.game", namesAreFiltered = true))
        assertNull(BlockedPage.reopenIntent("webgame:crazygames.com", namesAreFiltered = true))
        val intent = BlockedPage.reopenIntent("webgame:poki.com", namesAreFiltered = true)!!
        assertEquals("https://poki.com/en/g/subway-surfers" to chrome, intent.dataString to intent.`package`)
        assertNull("only once", BlockedPage.reopenIntent("webgame:poki.com", namesAreFiltered = true))
        remember()
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMinutes(3))
        assertNull(BlockedPage.reopenIntent("webgame:poki.com", namesAreFiltered = true))
    }

    private fun webPage(pkg: String, vararg content: AccessibilityNodeInfo) =
        node(pkg, cls = "android.webkit.WebView", text = "Page title", children = content)

    /** content > coordinator > control_container > toolbar > location_bar (described) > status icon + url_bar */
    private fun chromePage(
        url: String?, focused: Boolean = false, page: AccessibilityNodeInfo = webPage(chrome), barDescription: String? = "Address bar", pkg: String = chrome
    ) = node(pkg, children = arrayOf(
        node(pkg, "coordinator", children = arrayOf(
            page,
            node(pkg, "control_container", children = arrayOf(
                node(pkg, "toolbar", children = arrayOf(
                    node(pkg, "home_button", description = "Open the home page", cls = "android.widget.ImageButton"),
                    node(pkg, "location_bar", description = barDescription, children = arrayOf(
                        node(pkg, "location_bar_status", description = "Connection is secure", children = arrayOf(
                            node(pkg, "location_bar_status_icon", description = "View site information", cls = "android.widget.ImageView")
                        )),
                        node(pkg, "url_bar", text = url ?: "Search or type URL", hint = url == null, focused = focused, cls = "android.widget.EditText")
                    ))
                ))
            ))
        ))
    ))

    @Test
    fun chrome_describedFrameAndIconBeforeTheField() {
        show(chromePage("poki.com/en/g/subway-surfers"))
        assertEquals("poki.com", matched)
    }

    @Test
    fun chrome_warningBehindTheAddress_andInvisibleMarks() {
        show(chromePage("poki.com. Not secure, the connection to this site is not private"))
        assertEquals("poki.com", matched)
        show(chromePage("wikipedia.org"))
        assertNull(matched)
        show(chromePage("\u200Epoki.com/en\u200E"))
        assertEquals("poki.com", matched)
    }

    @Test
    fun chrome_idsOfTheWebPageAreNotTheAddressBar() {
        val page = webPage(
            chrome,
            node(chrome, rawId = "address", text = "poki.com"),
            node(chrome, rawId = "url_bar", text = "poki.com", cls = "android.widget.EditText")
        )
        show(chromePage("wikipedia.org/wiki/Game", page = page))
        assertNull(matched)
        val shop = webPage(chrome, node(chrome, rawId = "url_bar", text = "example.com"))
        show(chromePage("poki.com", page = shop))
        assertEquals("poki.com", matched)
    }

    @Test
    fun chrome_newTabEndsTheMatch_butTypingAndFullScreenDoNot() {
        show(chromePage("poki.com"))
        show(chromePage("wiki", focused = true))
        assertEquals("poki.com", matched)
        show(node(chrome, children = arrayOf(webPage(chrome))))
        assertEquals("poki.com", matched)
        show(chromePage(null))
        assertNull(matched)
    }

    @Test
    fun chrome_shortsPathGoesBack_andACustomTabShowsOnlyTheHost() {
        UrlBarGamingWatcher.blockYoutubeShortsEnabled = true
        show(chromePage("m.youtube.com/watch?v=1"))
        assertFalse(AccessibilityService.GLOBAL_ACTION_BACK in shadowOf(service).globalActionsPerformed)
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(5))
        show(chromePage("m.youtube.com/shorts/abc"))
        assertTrue(AccessibilityService.GLOBAL_ACTION_BACK in shadowOf(service).globalActionsPerformed)
        show(node(chrome, children = arrayOf(
            webPage(chrome),
            node(chrome, "location_bar_frame_layout", children = arrayOf(
                node(chrome, "security_icon", description = "Connection is secure", cls = "android.widget.ImageButton"),
                node(chrome, "title_bar", text = "Funny cats - YouTube", cls = "android.widget.TextView"),
                node(chrome, "url_bar", text = "m.youtube.com", cls = "android.widget.TextView")
            ))
        )))
        assertEquals(SharedAppSessionManager.matchesSharedWebDomain("m.youtube.com"), matched)
        assertTrue(matched != null)
    }

    @Test
    fun firefox_addressIsInTheDescription() {
        val ff = "org.mozilla.firefox"
        fun page(description: String) = node(ff, children = arrayOf(
            node(ff, "engineView", children = arrayOf(webPage(ff))),
            node(ff, "toolbar", children = arrayOf(
                node(ff, "mozac_browser_toolbar_security_indicator", description = "Secure connection", cls = "android.widget.ImageView"),
                node(ff, "mozac_browser_toolbar_origin_view", children = arrayOf(
                    node(ff, "mozac_browser_toolbar_title_view", text = "Poki", cls = "android.widget.TextView"),
                    node(ff, "mozac_browser_toolbar_url_view", description = description, cls = "android.widget.TextView")
                ))
            ))
        ))
        show(page("https://poki.com/en. Search or enter address"))
        assertEquals("poki.com", matched)
        show(page("wikipedia.org. Search or enter address"))
        assertNull(matched)
        show(node(ff, children = arrayOf(node(ff, rawId = "ADDRESSBAR_URL_BOX", description = "crazygames.com. Search or enter address"))))
        assertEquals("crazygames.com", matched)
    }

    @Test
    fun otherBrowsers_fieldNames() {
        val fields = mapOf(
            "com.sec.android.app.sbrowser" to "location_bar_edit_text", "com.duckduckgo.mobile.android" to "omnibarTextInput",
            "com.opera.browser" to "url_field", "com.opera.gx" to "addressbarEdit", "com.microsoft.emmx" to "url_bar",
            "com.brave.browser" to "url_bar", "com.yandex.browser" to "bro_omnibar_address_title_text", "org.torproject.torbrowser" to "mozac_browser_toolbar_url_view"
        )
        for ((pkg, field) in fields) {
            UrlBarGamingWatcher.onServiceStopped()
            show(node(pkg, children = arrayOf(node(pkg, "toolbar", description = "Toolbar", children = arrayOf(node(pkg, field, text = "poki.com"))))))
            assertEquals(pkg, "poki.com", matched)
        }
    }

    @Test
    fun googleApp_searchWordsAreNotAPage() {
        val app = "com.google.android.googlequicksearchbox"
        show(node(app, children = arrayOf(node(app, "search_box", text = "chess.com", children = arrayOf(node(app, "search_text", text = "chess.com"))))))
        assertNull(matched)
        show(node(app, children = arrayOf(node(app, "toolbar", children = arrayOf(node(app, "host", text = "chess.com"))))))
        assertEquals("chess.com", matched)
    }

    @Test
    fun splitScreen_theOtherAppIsNotReadAsTheBrowser() {
        show(
            node("com.example.notes", children = arrayOf(node("com.example.notes", "url_bar", text = "poki.com"))),
            chromePage("wikipedia.org"), eventFrom = chrome
        )
        assertNull(matched)
        show(chromePage("wikipedia.org"), chromePage("poki.com"))
        assertEquals("poki.com", matched)
    }

    @Test
    fun visibleApps_areReadAgain_andForgottenWithTheService() {
        show(chromePage("poki.com"), node("com.google.android.youtube"))
        assertTrue("com.google.android.youtube" in UrlBarGamingWatcher.interactiveWindowPackages)
        // Home: the launcher's event is not looked at, so the next tick asks for the windows itself.
        shadowOf(service).setWindows(listOf(AccessibilityWindowInfo.obtain().also { shadowOf(it).setRoot(node("com.motorola.launcher3")) }))
        service.refreshVisiblePackages()
        assertEquals(setOf("com.motorola.launcher3"), UrlBarGamingWatcher.interactiveWindowPackages)
        service.onUnbind(null)
        assertEquals(emptySet<String>(), UrlBarGamingWatcher.interactiveWindowPackages)
        assertNull(matched)
        assertFalse(UrlBarGamingWatcher.isRunning.value)
    }

    @Test
    fun addressesAreRecognised() {
        for (text in listOf("play.web3.com", "m.1v1.lol", "poki.com:8080/x", "poki.com?x=1", "poki.com#a", "https://poki.com", "bücher.de")) {
            assertTrue(text, WebAddress.looksLikeAddress(text))
        }
        for (text in listOf("poki", "How to win at chess", "3.14", "Version 1.2")) assertFalse(text, WebAddress.looksLikeAddress(text))
        assertEquals("poki.com", GamingDomainPack.matchesGamingDomain("poki.com."))
        assertEquals("poki.com", GamingDomainPack.matchesGamingDomain("https://user@www.poki.com:443#x"))
        assertNull(GamingDomainPack.matchesGamingDomain("notpoki.com"))
    }
}
