package com.omnimonitor.app.feature.lockout

import android.view.accessibility.AccessibilityNodeInfo

/** Web addresses the way browsers really show them: shortened, marked with invisible characters, or with a warning behind. */
object WebAddress {
    private val INVISIBLE = Regex("[\\u200B-\\u200F\\u202A-\\u202E\\u2060-\\u2069\\uFEFF]")
    private val SPACE = Regex("[\\s\\u00A0]+")
    private val ADDRESS = Regex(
        "^([a-z][a-z0-9+.-]*://)?([^\\s/?#@]*@)?([\\p{L}\\p{N}_-]+\\.)+(\\p{L}{2,}|xn--[a-z0-9-]+)\\.?(:\\d{1,5})?([/?#]\\S*)?$",
        RegexOption.IGNORE_CASE
    )

    fun looksLikeAddress(text: CharSequence?): Boolean =
        text != null && text.length in 4..4_000 && ADDRESS.matches(text.replace(INVISIBLE, "").trim())

    /**
     * The address [text] starts with, or null. Chrome appends its security warning ("poki.com. Not secure") and
     * Firefox its hint ("poki.com. Search or enter address").
     */
    fun leadingAddress(text: CharSequence?): String? =
        text?.replace(INVISIBLE, "")?.trim()?.split(SPACE, limit = 2)?.first()?.trimEnd('.', '…', ',')?.takeIf(::looksLikeAddress)

    /** Only the host, in lower case, of an address or of a text that starts with one. */
    fun hostOf(hostOrUrl: String): String? {
        val host = hostOrUrl.replace(INVISIBLE, "").trim().lowercase()
            .split(SPACE, limit = 2).first()
            .substringAfter("://")
            .split('/', '?', '#', limit = 2).first()
            .substringAfterLast('@')
            .substringBefore(':')
            .trim('.')
        if (host.isBlank()) return null
        if (!host.endsWith(".translate.goog")) return host
        // Google Translate writes "." as "-" and "-" as "--".
        return host.removeSuffix(".translate.goog").replace("--", "\u0000").replace('-', '.').replace('\u0000', '-')
    }
}

/** What the address bar of one browser window shows. */
internal sealed interface AddressReading {
    /** No address bar on screen, for example in a full-screen video. The page behind it is still the same. */
    data object Hidden : AddressReading

    /** The user is typing in it, so it does not say which page is open. */
    data object Editing : AddressReading

    /** It shows its hint: a new tab. */
    data object Empty : AddressReading

    /** [text] is an address, or something else such as the search words of a results page. */
    data class Shown(val text: String) : AddressReading
}

/**
 * Finds the address in the tree a browser really builds. Containers and icons around the address have similar names and
 * their own descriptions ("Connection is secure"), so the address field itself is looked for first. The web page is
 * never searched, because Chromium reports the HTML ids of a page as if they were view ids.
 */
internal object BrowserAddressReader {
    /** The view that holds the address, per browser. Checked against Chromium, Firefox and Bitwarden's browser list. */
    private val ADDRESS_FIELDS = setOf(
        "url_bar", // Chrome, its custom tabs, Brave, Edge, Vivaldi, Kiwi
        "mozac_browser_toolbar_url_view", "mozac_browser_toolbar_edit_url_view", "display_url", "url_bar_title", // Mozilla, Tor
        "ADDRESSBAR_URL", "ADDRESSBAR_URL_BOX", // Firefox with the Compose toolbar
        "location_bar_edit_text", // Samsung Internet
        "omnibarTextInput", // DuckDuckGo
        "url_field", "addressbarEdit", // Opera
        "bro_omnibar_address_title_text", "bro_omnibox_collapsed_title", // Yandex
        "url" // AOSP browser
    )
    private val SIMILAR_NAMES = listOf("url_bar", "url_field", "address", "omnibox", "omnibar", "location_bar", "toolbar_title", "toolbar_url")
    private const val GOOGLE_APP = "com.google.android.googlequicksearchbox"

    /** Browsers whose address field is not known for certain. For these any address outside the page counts. */
    private val UNKNOWN_LAYOUT = setOf(GOOGLE_APP, "com.mi.globalbrowser", "com.android.browser")

    private const val MAX_DEPTH = 40
    private const val MAX_NODES = 1_500
    private val cachedFieldIdByBrowser = java.util.concurrent.ConcurrentHashMap<String, String>()

    fun read(browserPackage: String, root: AccessibilityNodeInfo): AddressReading {
        cachedFieldIdByBrowser[browserPackage]?.let { fullId ->
            val hits = runCatching { root.findAccessibilityNodeInfosByViewId(fullId) }.getOrNull().orEmpty()
            try {
                for (node in hits) {
                    val reading = readFieldStatic(node)
                    if (reading != null) return reading
                }
            } finally {
                @Suppress("DEPRECATION")
                hits.forEach { runCatching { it.recycle() } }
            }
        }
        val search = Search(browserPackage, UrlBarGamingWatcher.BROWSER_PACKAGES.let { browserPackage !in it } || browserPackage in UNKNOWN_LAYOUT)
        search.visit(root, 0)
        return search.field ?: (search.similar ?: search.loose)?.let(AddressReading::Shown) ?: AddressReading.Hidden
    }

    private fun readFieldStatic(node: AccessibilityNodeInfo): AddressReading? {
        if (node.isFocused) return AddressReading.Editing
        if (node.isShowingHintText) return AddressReading.Empty
        val addr = WebAddress.leadingAddress(node.text) ?: WebAddress.leadingAddress(node.contentDescription)
        if (addr != null) return AddressReading.Shown(addr)
        val other = node.text?.takeIf { it.isNotBlank() } ?: return null
        return AddressReading.Shown(other.toString())
    }

    private class Search(private val browserPackage: String, private val acceptAnyAddress: Boolean) {
        var field: AddressReading? = null
        var similar: String? = null
        var loose: String? = null
        private var visited = 0

        fun visit(node: AccessibilityNodeInfo, depth: Int) {
            if (depth > MAX_DEPTH || visited++ >= MAX_NODES || field is AddressReading.Shown || field == AddressReading.Editing) return
            if (node.className?.contains("WebView") == true) return
            val id = node.viewIdResourceName.orEmpty().substringAfterLast('/')
            // The Google app keeps the last search in its box. "chess.com" there is a question, not an open page.
            val isSearchBox = browserPackage == GOOGLE_APP && "search" in id
            if (id in ADDRESS_FIELDS) {
                readField(node)?.let { found ->
                    if (field == null || found != AddressReading.Empty) {
                        field = found
                        node.viewIdResourceName?.let { fullId -> cachedFieldIdByBrowser[browserPackage] = fullId }
                    }
                }
            } else if (!isSearchBox && !node.isFocused) {
                if (similar == null && SIMILAR_NAMES.any { it in id.lowercase() }) similar = addressOn(node)
                if (loose == null && acceptAnyAddress) {
                    loose = listOf(node.text, node.contentDescription).firstOrNull(WebAddress::looksLikeAddress)?.toString()
                }
            }
            // Lists hold bookmarks and suggestions, never the address bar.
            if (node.isScrollable && node.className?.let { "RecyclerView" in it || "ListView" in it } == true) return
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                visit(child, depth + 1)
                @Suppress("DEPRECATION")
                child.recycle()
            }
        }

        private fun addressOn(node: AccessibilityNodeInfo): String? =
            WebAddress.leadingAddress(node.text) ?: WebAddress.leadingAddress(node.contentDescription)

        /** Null when the field is only a frame around the one that has the text. */
        private fun readField(node: AccessibilityNodeInfo): AddressReading? {
            if (node.isFocused) return AddressReading.Editing
            if (node.isShowingHintText) return AddressReading.Empty
            addressOn(node)?.let { return AddressReading.Shown(it) }
            val other = node.text?.takeIf { it.isNotBlank() } ?: return null
            return AddressReading.Shown(other.toString())
        }
    }
}
