package com.omnimonitor.sentinel

import android.Manifest
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class AppUpdaterTest {
    private val context: android.app.Application = ApplicationProvider.getApplicationContext()

    /** Without one of these, the app could find an update and never install it. */
    @Test
    fun theUpdaterFitsThisAppAndItsRelease() {
        val config = AppUpdater.config
        assertEquals("app-sentinel-release.apk", config.apkName)
        assertTrue(config.apkName in File("../.github/workflows/release.yml").readText())
        val pm = context.packageManager
        val info = pm.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS or PackageManager.GET_RECEIVERS)
        assertTrue(Manifest.permission.REQUEST_INSTALL_PACKAGES in info.requestedPermissions!!)
        assertTrue(info.receivers!!.any { it.name == config.receiver.name && !it.exported })
        assertTrue(config.openApp(context).resolveActivity(pm) != null)
    }
}
