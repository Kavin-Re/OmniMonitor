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
import kotlinx.coroutines.launch
import java.io.File
import java.security.MessageDigest

object OtaUpdateManager {
    private const val PREFS = "omnimonitor_ota"
    private const val KEY_PENDING_URL = "pending_apk_url"
    private const val KEY_PENDING_SHA = "pending_apk_sha256"
    private const val KEY_PENDING_VER = "pending_version_code"

    fun stageMetadata(context: Context, apkUrl: String, sha256Hex: String, versionCode: Long) {
        val cleanUrl = apkUrl.trim()
        if (!cleanUrl.startsWith("https://")) return
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_PENDING_URL, cleanUrl)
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

    fun downloadAndInstallPendingIfAny(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val url = prefs.getString(KEY_PENDING_URL, null)?.trim()?.takeIf { it.startsWith("https://") } ?: return false
        val sha = prefs.getString(KEY_PENDING_SHA, null)?.trim()?.lowercase()?.takeIf { it.length == 64 } ?: return false
        val targetVer = prefs.getLong(KEY_PENDING_VER, 0L)
        if (targetVer <= 0L) return false

        val otaDir = File(context.filesDir, "ota").apply { mkdirs() }
        val apkFile = File(otaDir, "pending_ota.apk")
        val downloaded = runCatching {
            val conn = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
                connectTimeout = 10_000
                readTimeout = 20_000
                instanceFollowRedirects = false
            }
            if (conn.responseCode !in 200..299) {
                conn.disconnect()
                return@runCatching false
            }
            val maxBytes = 120L * 1024L * 1024L
            var total = 0L
            conn.inputStream.use { ins ->
                apkFile.outputStream().use { out ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = ins.read(buf)
                        if (n <= 0) break
                        total += n
                        if (total > maxBytes) {
                            conn.disconnect()
                            return@runCatching false
                        }
                        out.write(buf, 0, n)
                    }
                }
            }
            conn.disconnect()
            true
        }.getOrDefault(false)

        if (!downloaded || !verifyDownloadedApk(context, apkFile, sha)) {
            apkFile.delete()
            return false
        }
        prefs.edit().clear().apply()
        return installVerifiedApk(context, apkFile)
    }

    fun installVerifiedApk(context: Context, apkFile: File): Boolean {
        if (!apkFile.exists()) return false
        val isOwner = DeviceOwnerEnforcer.isDeviceOwner(context)
        if (isOwner || context.packageManager.canRequestPackageInstalls()) {
            return runCatching {
                val pi = context.packageManager.packageInstaller
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        setRequireUserAction(
                            if (isOwner) PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED
                            else PackageInstaller.SessionParams.USER_ACTION_REQUIRED
                        )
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
                    val statusIntent = Intent("${context.packageName}.OTA_STATUS")
                        .setComponent(android.content.ComponentName(context, OtaStatusReceiver::class.java))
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
        return false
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

class OtaStatusReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        intent ?: return
        when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -1)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                if (confirm != null) {
                    confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    runCatching { context.startActivity(confirm) }
                }
            }
            PackageInstaller.STATUS_SUCCESS -> Unit
            else -> {
                val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
                val pending = goAsync()
                kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                    try {
                        AppDatabase.getInstance(context).lockDao().insertLockEvent(
                            LockEventEntity(
                                timestampUtc = System.currentTimeMillis(),
                                elapsedRealtimeMs = SystemClock.elapsedRealtime(),
                                bootId = "ota",
                                ruleId = null,
                                packageName = context.packageName,
                                userSerial = 0,
                                eventType = "OTA_FAILED",
                                detail = "PackageInstaller status=$status $msg".take(160),
                                metadataJson = null
                            )
                        )
                    } finally {
                        pending.finish()
                    }
                }
            }
        }
    }
}
