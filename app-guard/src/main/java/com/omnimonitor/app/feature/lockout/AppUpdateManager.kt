package com.omnimonitor.app.feature.lockout

import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import com.omniguard.app.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Self-contained GitHub Releases auto-updater for OmniGuard.
 *
 * Security model:
 * - Follows up to 5 HTTPS redirects (rejects HTTP downgrades).
 * - Requires a matching SHA-256 checksum from `sha256sums.txt` (or release body).
 * - Verifies package name, monotonic versionCode, and signing certificate match
 *   against the currently installed APK before opening a PackageInstaller session.
 * - Silent install when Device Owner; 1-tap system prompt otherwise.
 */
object AppUpdateManager {
    private const val PREFS = "omniguard_ota_prefs"
    private const val KEY_AUTO_UPDATE_ENABLED = "auto_update_enabled"
    private const val KEY_LAST_CHECK_UTC = "last_check_utc"
    private const val KEY_LAST_AVAILABLE_TAG = "last_available_tag"
    private const val KEY_LAST_ERROR = "last_error"

    const val DEFAULT_LATEST_RELEASE_URL =
        "https://api.github.com/repos/Kavin-Re/OmniMonitor/releases/latest"

    private const val MAX_REDIRECTS = 5
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 30_000
    private const val MAX_APK_BYTES = 128L * 1024L * 1024L

    data class UpdateReleaseInfo(
        val tagName: String,
        val versionCode: Int,
        val apkName: String,
        val apkUrl: String,
        val expectedSha256: String,
        val releaseNotesUrl: String
    )

    sealed interface UpdateCheckResult {
        data class Available(val release: UpdateReleaseInfo) : UpdateCheckResult
        data class UpToDate(val currentVersionCode: Int, val latestTag: String?) : UpdateCheckResult
        data class Error(val reason: String) : UpdateCheckResult
    }

    sealed interface UpdateInstallResult {
        data object SessionCommitted : UpdateInstallResult
        data class Failed(val reason: String) : UpdateInstallResult
    }

    fun isAutoUpdateEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_AUTO_UPDATE_ENABLED, true)

    fun setAutoUpdateEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_AUTO_UPDATE_ENABLED, enabled)
            .apply()
    }

    fun lastCheckUtc(context: Context): Long =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getLong(KEY_LAST_CHECK_UTC, 0L)

    fun lastAvailableTag(context: Context): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_LAST_AVAILABLE_TAG, null)

    fun lastError(context: Context): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_LAST_ERROR, null)

    private fun recordCheckResult(context: Context, tag: String?, error: String?) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_LAST_CHECK_UTC, System.currentTimeMillis())
            .putString(KEY_LAST_AVAILABLE_TAG, tag)
            .putString(KEY_LAST_ERROR, error)
            .apply()
    }

    suspend fun checkForUpdate(
        context: Context,
        releaseApiUrl: String = DEFAULT_LATEST_RELEASE_URL,
        currentVersionCode: Int = BuildConfig.VERSION_CODE,
        currentVersionName: String = BuildConfig.VERSION_NAME,
        isSharedPhoneFlavor: Boolean = BuildConfig.SHARED_PHONE_ONLY,
        allowLocalhostHttpForTests: Boolean = false
    ): UpdateCheckResult = withContext(Dispatchers.IO) {
        runCatching {
            val jsonText = fetchTextWithRedirects(releaseApiUrl, allowLocalhostHttpForTests)
            val parsed = parseReleaseJson(
                jsonText = jsonText,
                isSharedPhoneFlavor = isSharedPhoneFlavor,
                checksumFetcher = { url -> fetchTextWithRedirects(url, allowLocalhostHttpForTests) }
            )
            if (parsed == null) {
                recordCheckResult(context, null, "No matching signed release asset or checksum found")
                return@withContext UpdateCheckResult.Error("No matching release asset or checksum found")
            }

            val isNewer = isReleaseNewer(
                releaseVersionCode = parsed.versionCode,
                releaseTag = parsed.tagName,
                currentVersionCode = currentVersionCode,
                currentVersionName = currentVersionName
            )
            if (isNewer) {
                recordCheckResult(context, parsed.tagName, null)
                UpdateCheckResult.Available(parsed)
            } else {
                recordCheckResult(context, null, null)
                UpdateCheckResult.UpToDate(currentVersionCode, parsed.tagName)
            }
        }.getOrElse { err ->
            val msg = err.message ?: err.javaClass.simpleName
            recordCheckResult(context, null, msg)
            UpdateCheckResult.Error(msg)
        }
    }

    suspend fun downloadAndInstall(
        context: Context,
        release: UpdateReleaseInfo,
        userInitiated: Boolean,
        allowLocalhostHttpForTests: Boolean = false
    ): UpdateInstallResult = withContext(Dispatchers.IO) {
        val otaDir = File(context.filesDir, "ota").apply { mkdirs() }
        val tempApk = File(otaDir, "update.apk.part")
        val stagedApk = File(otaDir, "update.apk")
        tempApk.delete()
        stagedApk.delete()

        val downloadResult = runCatching {
            downloadAndVerifySha256(
                url = release.apkUrl,
                destFile = tempApk,
                expectedSha256 = release.expectedSha256,
                allowLocalhostHttpForTests = allowLocalhostHttpForTests
            )
        }
        if (downloadResult.isFailure) {
            tempApk.delete()
            val msg = downloadResult.exceptionOrNull()?.message ?: "Download failed"
            recordCheckResult(context, release.tagName, msg)
            return@withContext UpdateInstallResult.Failed(msg)
        }

        if (!tempApk.renameTo(stagedApk)) {
            tempApk.delete()
            return@withContext UpdateInstallResult.Failed("Failed to stage downloaded APK")
        }

        val archiveCheck = verifyDownloadedApk(context, stagedApk)
        if (archiveCheck != null) {
            stagedApk.delete()
            recordCheckResult(context, release.tagName, archiveCheck)
            return@withContext UpdateInstallResult.Failed(archiveCheck)
        }

        return@withContext commitPackageInstallerSession(context, stagedApk, userInitiated)
    }

    internal fun parseReleaseJson(
        jsonText: String,
        isSharedPhoneFlavor: Boolean,
        checksumFetcher: (String) -> String
    ): UpdateReleaseInfo? {
        val root = JSONObject(jsonText)
        val tagName = root.optString("tag_name").trim()
        if (tagName.isBlank()) return null
        val body = root.optString("body")
        val htmlUrl = root.optString("html_url")
        val assets = root.optJSONArray("assets") ?: return null

        val flavorToken = if (isSharedPhoneFlavor) "shared" else "family"
        var apkName: String? = null
        var apkUrl: String? = null
        var checksumsUrl: String? = null

        for (i in 0 until assets.length()) {
            val asset = assets.optJSONObject(i) ?: continue
            val name = asset.optString("name")
            val url = asset.optString("browser_download_url")
            if (name.equals("sha256sums.txt", ignoreCase = true)) {
                checksumsUrl = url
            } else if (
                name.endsWith(".apk", ignoreCase = true) &&
                !name.contains("unsigned", ignoreCase = true) &&
                name.contains(flavorToken, ignoreCase = true)
            ) {
                apkName = name
                apkUrl = url
            }
        }

        if (apkName == null || apkUrl.isNullOrBlank()) return null

        val expectedSha256 = resolveExpectedSha256(
            apkName = apkName,
            body = body,
            checksumsUrl = checksumsUrl,
            checksumFetcher = checksumFetcher
        ) ?: return null

        val versionCode = parseVersionCodeFromBody(body)
        return UpdateReleaseInfo(
            tagName = tagName,
            versionCode = versionCode,
            apkName = apkName,
            apkUrl = apkUrl,
            expectedSha256 = expectedSha256,
            releaseNotesUrl = htmlUrl
        )
    }

    internal fun resolveExpectedSha256(
        apkName: String,
        body: String,
        checksumsUrl: String?,
        checksumFetcher: (String) -> String
    ): String? {
        if (!checksumsUrl.isNullOrBlank()) {
            val text = runCatching { checksumFetcher(checksumsUrl) }.getOrNull()
            if (!text.isNullOrBlank()) {
                for (line in text.lineSequence()) {
                    val parts = line.trim().split(Regex("\\s+"))
                    if (parts.size >= 2) {
                        val hash = parts[0].lowercase()
                        val file = parts.last().removePrefix("*")
                        if (file == apkName && hash.matches(Regex("[0-9a-f]{64}"))) {
                            return hash
                        }
                    }
                }
            }
        }
        val bodyMatch = Regex("""(?i)SHA256[:\s]+([0-9a-f]{64})""").find(body)
        return bodyMatch?.groupValues?.get(1)?.lowercase()
    }

    internal fun parseVersionCodeFromBody(body: String): Int {
        val match = Regex("""(?i)versionCode\s*[:=]\s*(\d+)""").find(body)
        return match?.groupValues?.get(1)?.toIntOrNull() ?: 0
    }

    internal fun isReleaseNewer(
        releaseVersionCode: Int,
        releaseTag: String,
        currentVersionCode: Int,
        currentVersionName: String
    ): Boolean {
        if (releaseVersionCode > 0 && currentVersionCode > 0) {
            return releaseVersionCode > currentVersionCode
        }
        val remoteSemver = parseSemver(releaseTag) ?: return false
        val localSemver = parseSemver(currentVersionName) ?: return false
        for (i in 0 until 3) {
            if (remoteSemver[i] != localSemver[i]) {
                return remoteSemver[i] > localSemver[i]
            }
        }
        return false
    }

    private fun parseSemver(raw: String): IntArray? {
        val match = Regex("""(\d+)\.(\d+)\.(\d+)""").find(raw) ?: return null
        return intArrayOf(
            match.groupValues[1].toInt(),
            match.groupValues[2].toInt(),
            match.groupValues[3].toInt()
        )
    }

    internal fun verifyDownloadedApk(context: Context, apkFile: File): String? {
        if (!apkFile.exists() || apkFile.length() <= 0L) return "Downloaded APK missing"
        val pm = context.packageManager
        val flags = PackageManager.GET_SIGNING_CERTIFICATES
        val archiveInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageArchiveInfo(apkFile.absolutePath, flags)
        } ?: return "Invalid APK archive"

        if (archiveInfo.packageName != context.packageName) {
            return "Package mismatch: ${archiveInfo.packageName}"
        }

        val installedInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(context.packageName, flags)
        }

        if (archiveInfo.longVersionCode < installedInfo.longVersionCode) {
            return "Downgrade refused (${archiveInfo.longVersionCode} < ${installedInfo.longVersionCode})"
        }

        val installedCerts = signingCertDigests(installedInfo)
        val archiveCerts = signingCertDigests(archiveInfo)
        if (installedCerts.isEmpty() || archiveCerts.isEmpty() || installedCerts != archiveCerts) {
            return "Signing certificate mismatch"
        }
        return null
    }

    private fun signingCertDigests(info: android.content.pm.PackageInfo): Set<String> {
        val signingInfo = info.signingInfo ?: return emptySet()
        val signers = if (signingInfo.hasMultipleSigners()) {
            signingInfo.apkContentsSigners
        } else {
            signingInfo.signingCertificateHistory
        } ?: return emptySet()
        val md = MessageDigest.getInstance("SHA-256")
        return signers.map { sig ->
            md.digest(sig.toByteArray()).joinToString("") { "%02x".format(it) }
        }.toSet()
    }

    private fun commitPackageInstallerSession(
        context: Context,
        apkFile: File,
        userInitiated: Boolean
    ): UpdateInstallResult = runCatching {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setSize(apkFile.length())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setRequireUserAction(
                    if (isDeviceOwner(context)) {
                        PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED
                    } else {
                        PackageInstaller.SessionParams.USER_ACTION_REQUIRED
                    }
                )
            }
        }

        val sessionId = installer.createSession(params)
        val session = installer.openSession(sessionId)
        try {
            FileInputStream(apkFile).use { input ->
                session.openWrite("omniguard_update", 0, apkFile.length()).use { out ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        out.write(buf, 0, read)
                    }
                    session.fsync(out)
                }
            }
            val callbackIntent = Intent(context, UpdateInstallReceiver::class.java).apply {
                action = UpdateInstallReceiver.ACTION_INSTALL_STATUS
                putExtra(UpdateInstallReceiver.EXTRA_USER_INITIATED, userInitiated)
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            val pendingIntent = PendingIntent.getBroadcast(context, sessionId, callbackIntent, flags)
            session.commit(pendingIntent.intentSender)
            UpdateInstallResult.SessionCommitted
        } finally {
            session.close()
        }
    }.getOrElse { err ->
        UpdateInstallResult.Failed(err.message ?: err.javaClass.simpleName)
    }

    private fun isDeviceOwner(context: Context): Boolean = runCatching {
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        dpm.isDeviceOwnerApp(context.packageName)
    }.getOrDefault(false)

    private fun fetchTextWithRedirects(url: String, allowLocalhostHttpForTests: Boolean): String {
        val conn = openValidatedConnection(url, allowLocalhostHttpForTests)
        return try {
            val code = conn.responseCode
            if (code !in 200..299) error("HTTP $code from $url")
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun downloadAndVerifySha256(
        url: String,
        destFile: File,
        expectedSha256: String,
        allowLocalhostHttpForTests: Boolean
    ) {
        val conn = openValidatedConnection(url, allowLocalhostHttpForTests)
        try {
            val code = conn.responseCode
            if (code !in 200..299) error("HTTP $code downloading APK")
            val md = MessageDigest.getInstance("SHA-256")
            var total = 0L
            conn.inputStream.use { input ->
                FileOutputStream(destFile).use { output ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        total += read
                        if (total > MAX_APK_BYTES) error("APK exceeds size limit")
                        md.update(buf, 0, read)
                        output.write(buf, 0, read)
                    }
                }
            }
            val actualHex = md.digest().joinToString("") { "%02x".format(it) }
            if (!actualHex.equals(expectedSha256, ignoreCase = true)) {
                error("SHA-256 mismatch (expected $expectedSha256, got $actualHex)")
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun openValidatedConnection(
        initialUrl: String,
        allowLocalhostHttpForTests: Boolean
    ): HttpURLConnection {
        var currentUrl = initialUrl
        repeat(MAX_REDIRECTS + 1) {
            val parsed = URL(currentUrl)
            val isLocalhostTest = allowLocalhostHttpForTests &&
                parsed.protocol == "http" &&
                (parsed.host == "127.0.0.1" || parsed.host == "localhost")
            if (parsed.protocol != "https" && !isLocalhostTest) {
                error("Refusing non-HTTPS URL: $currentUrl")
            }
            val conn = (parsed.openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "OmniGuard/${BuildConfig.VERSION_NAME}")
            }
            val code = conn.responseCode
            if (code in listOf(301, 302, 303, 307, 308)) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank()) error("Redirect without Location header")
                currentUrl = URL(parsed, location).toString()
            } else {
                return conn
            }
        }
        error("Too many redirects")
    }
}
