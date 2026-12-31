package com.omnimonitor.sentinel

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build

/** Where an app came from. Anything that is not a store we know is treated as sideloaded. */
object AppSource {
    private const val PLAY = "com.android.vending"

    /** Trusted only when the store came with the phone, because any app can take a free package name. */
    private val MAKER_STORES = setOf(
        "com.sec.android.app.samsungapps", "com.xiaomi.mipicks", "com.xiaomi.market", "com.huawei.appmarket",
        "com.hihonor.appmarket", "com.heytap.market", "com.oppo.market", "com.vivo.appstore", "com.bbk.appstore"
    )

    fun isTrusted(context: Context, installer: String?): Boolean =
        installer == PLAY || (installer in MAKER_STORES && isSystemApp(context.packageManager, installer!!))

    fun installerOf(pm: PackageManager, pkg: String): String? = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val info = pm.getInstallSourceInfo(pkg)
            val fromFile = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                (info.packageSource == PackageInstaller.PACKAGE_SOURCE_LOCAL_FILE ||
                    info.packageSource == PackageInstaller.PACKAGE_SOURCE_DOWNLOADED_FILE)
            if (fromFile) "com.android.packageinstaller" else info.initiatingPackageName ?: info.installingPackageName
        } else {
            @Suppress("DEPRECATION")
            pm.getInstallerPackageName(pkg)
        }
    }.getOrNull()

    private fun isSystemApp(pm: PackageManager, pkg: String): Boolean =
        runCatching { (pm.getApplicationInfo(pkg, 0).flags and ApplicationInfo.FLAG_SYSTEM) != 0 }.getOrDefault(false)
}
