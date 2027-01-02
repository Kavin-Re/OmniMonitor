package com.omnimonitor.app.feature.lockout

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import java.util.concurrent.ConcurrentHashMap

/**
 * Parts of Android that open a page of their own in the middle of something: Play Protect during an update, the
 * fingerprint check, a maker's battery page. Whoever comes back from there never left.
 */
class SystemHelpers(private val context: Context) {
    private val known = ConcurrentHashMap<String, Boolean>()

    fun isHelper(packageName: String, className: CharSequence?): Boolean = when (packageName) {
        // The store is also an app that people open, and its front page is no part of an update.
        in STORE -> STORE_FRONT.none { className?.contains(it) == true }
        in MAKER_PAGES -> true
        else -> known.getOrPut(packageName) { isHiddenSystemApp(packageName) }
    }

    /** It came with the phone and has no icon to open it with. The home screen has none either, but it is a place to go. */
    private fun isHiddenSystemApp(packageName: String): Boolean = runCatching {
        val packages = context.packageManager
        val isSystem = packages.getApplicationInfo(packageName, 0).flags and ApplicationInfo.FLAG_SYSTEM != 0
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).setPackage(packageName)
        isSystem && packages.getLaunchIntentForPackage(packageName) == null && packages.queryIntentActivities(home, 0).isEmpty()
    }.getOrDefault(false)

    private companion object {
        val STORE = setOf("com.android.vending")
        val STORE_FRONT = listOf("AssetBrowser", "MainActivity")
        val MAKER_PAGES = setOf(
            "com.google.android.gms", "com.samsung.android.biometrics.app.setting", "com.miui.powerkeeper",
            "com.oplus.battery", "com.iqoo.secure", "com.vivo.permissionmanager"
        )
    }
}
