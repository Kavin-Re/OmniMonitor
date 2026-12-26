package com.omnimonitor.app.feature.lockout

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.database.entity.LockEventEntity
import java.io.File
import java.security.MessageDigest

object OtaUpdateManager {
    private const val PREFS = "omnimonitor_ota"
    private const val KEY_PENDING_URL = "pending_apk_url"
    private const val KEY_PENDING_SHA = "pending_apk_sha256"
    private const val KEY_PENDING_VER = "pending_version_code"

    fun stageMetadata(context: Context, apkUrl: String, sha256Hex: String, versionCode: Long) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_PENDING_URL, apkUrl.trim())
            .putString(KEY_PENDING_SHA, sha256Hex.trim().lowercase())
            .putLong(KEY_PENDING_VER, versionCode)
            .apply()
    }

    fun computeSha256Hex(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { ins ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val r = ins.read(buf)
                if (r <= 0) break
                md.update(buf, 0, r)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    fun verifyDownloadedApk(
        context: Context,
        apkFile: File,
        expectedSha256Hex: String
    ): Boolean {
        if (!apkFile.exists() || !apkFile.isFile) return false
        val actualSha = computeSha256Hex(apkFile)
        if (!MessageDigest.isEqual(
                actualSha.toByteArray(Charsets.US_ASCII),
                expectedSha256Hex.trim().lowercase().toByteArray(Charsets.US_ASCII)
            )
        ) {
            return false
        }
        val pm = context.packageManager
        val flags = PackageManager.GET_SIGNING_CERTIFICATES
        val pkgArchive = pm.getPackageArchiveInfo(apkFile.absolutePath, flags) ?: return false
        if (pkgArchive.packageName != context.packageName) return false

        val currentInfo = pm.getPackageInfo(context.packageName, flags)
        if (pkgArchive.longVersionCode <= currentInfo.longVersionCode) return false

        val currentSigners = currentInfo.signingInfo?.apkContentsSigners?.map {
            MessageDigest.getInstance("SHA-256").digest(it.toByteArray()).toList()
        }?.toSet().orEmpty()
        val archiveSigners = pkgArchive.signingInfo?.apkContentsSigners?.map {
            MessageDigest.getInstance("SHA-256").digest(it.toByteArray()).toList()
        }?.toSet().orEmpty()
        return currentSigners.isNotEmpty() && currentSigners == archiveSigners
    }

    fun installVerifiedApk(context: Context, apkFile: File): Boolean {
        if (!apkFile.exists()) return false
        if (DeviceOwnerEnforcer.isDeviceOwner(context)) {
            return runCatching {
                val pi = context.packageManager.packageInstaller
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                    }
                }
                val sessionId = pi.createSession(params)
                pi.openSession(sessionId).use { session ->
                    apkFile.inputStream().use { ins ->
                        session.openWrite("base.apk", 0, apkFile.length()).use { out ->
                            ins.copyTo(out)
                            session.fsync(out)
                        }
                    }
                    val statusIntent = Intent("com.omnimonitor.app.OTA_STATUS").setPackage(context.packageName)
                    val pending = PendingIntent.getBroadcast(
                        context,
                        sessionId,
                        statusIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
                    )
                    session.commit(pending.intentSender)
                }
                true
            }.getOrDefault(false)
        }
        return if (context.packageManager.canRequestPackageInstalls()) {
            runCatching {
                val contentUri = androidx.core.content.FileProvider.getUriForFile(
                    context,
                    "${context.packageName}.fileprovider",
                    apkFile
                )
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(contentUri, "application/vnd.android.package-archive")
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION
                }
                context.startActivity(intent)
                true
            }.getOrDefault(false)
        } else false
    }

    suspend fun onPackageReplacedCleanup(context: Context) {
        val otaDir = File(context.filesDir, "ota")
        if (otaDir.exists()) otaDir.deleteRecursively()
        val now = System.currentTimeMillis()
        runCatching {
            AppDatabase.getInstance(context).lockDao().insertLockEvent(
                LockEventEntity(
                    timestampUtc = now,
                    elapsedRealtimeMs = SystemClock.elapsedRealtime(),
                    bootId = "ota",
                    ruleId = null,
                    packageName = context.packageName,
                    userSerial = 0,
                    eventType = "OTA_SUCCEEDED",
                    detail = "Package replaced & OTA staging cleaned",
                    metadataJson = null
                )
            )
        }
    }
}
