package com.omnimonitor.app.core.diagnostics

import android.content.Context
import android.content.pm.PackageManager
import com.omnimonitor.app.core.shizuku.ShellCommandExecutor
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

data class ApkSplitExportResult(
    val success: Boolean,
    val outputPath: String?,
    val apkCount: Int,
    val error: String? = null
)

object ApkExportAndFreeze {
    fun collectApkPaths(context: Context, packageName: String): List<File> {
        val appInfo = runCatching {
            context.packageManager.getApplicationInfo(packageName, PackageManager.GET_META_DATA)
        }.getOrNull() ?: return emptyList()

        val files = mutableListOf<File>()
        appInfo.sourceDir?.let { files += File(it) }
        appInfo.splitSourceDirs?.forEach { files += File(it) }
        return files.filter { it.exists() && it.canRead() }
    }

    fun exportSplitApksToZip(context: Context, packageName: String, destZip: File): ApkSplitExportResult {
        val paths = collectApkPaths(context, packageName)
        if (paths.isEmpty()) {
            return ApkSplitExportResult(false, null, 0, "NO_READABLE_APKS")
        }
        return runCatching {
            destZip.parentFile?.mkdirs()
            ZipOutputStream(FileOutputStream(destZip)).use { zos ->
                paths.forEach { file ->
                    zos.putNextEntry(ZipEntry(file.name))
                    file.inputStream().use { it.copyTo(zos) }
                    zos.closeEntry()
                }
            }
            ApkSplitExportResult(true, destZip.absolutePath, paths.size)
        }.getOrElse {
            ApkSplitExportResult(false, null, 0, it.message)
        }
    }

    private val PROTECTED_SYSTEM_PACKAGES = setOf(
        "android",
        "com.android.systemui",
        "com.android.settings",
        "com.android.phone",
        "com.android.dialer",
        "com.google.android.dialer",
        "com.android.packageinstaller",
        "com.google.android.packageinstaller",
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller",
        "com.omnimonitor.app"
    )

    fun freezePackageSafely(
        packageName: String,
        dynamicProtected: Set<String>,
        userSerial: Int = 0,
        executor: ShellCommandExecutor
    ): Boolean {
        if (packageName in PROTECTED_SYSTEM_PACKAGES || packageName in dynamicProtected) {
            return false
        }
        val (exit, _) = executor.run("pm disable-user --user $userSerial $packageName")
        return exit == 0
    }

    fun restorePackageSafely(
        packageName: String,
        userSerial: Int = 0,
        executor: ShellCommandExecutor
    ): Boolean {
        val (exit, _) = executor.run("pm enable --user $userSerial $packageName")
        return exit == 0
    }
}
