package com.omnimonitor.app.feature.lockout

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import android.os.UserManager
import com.omniguard.app.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Self-contained GitHub Releases auto-updater for OmniGuard.
 *
 * Security model:
 * - Follows up to 5 HTTPS redirects (rejects HTTP downgrades).
 * - Takes only the APK with the exact name that the release workflow gives this flavor.
 * - Requires a matching SHA-256 checksum from `sha256sums.txt`, or from the release text if that file is not there.
 * - Verifies package name, a higher versionCode, and the signing certificate against the installed app before
 *   opening a PackageInstaller session. Android checks the last two again.
 * - Silent install when Device Owner; 1-tap system prompt otherwise.
 */
object AppUpdateManager {
    private const val PREFS = "omniguard_ota_prefs"
    private const val KEY_AUTO_UPDATE_ENABLED = "auto_update_enabled"
    private const val KEY_LAST_CHECK_UTC = "last_check_utc"
    private const val KEY_LAST_AVAILABLE_TAG = "last_available_tag"
    private const val KEY_LAST_ERROR = "last_error"
    private const val KEY_SESSION_ID = "session_id"
    private const val KEY_ATTEMPT = "attempt"
    private const val KEY_ATTEMPT_COUNT = "attempt_count"
    private const val KEY_ATTEMPT_UTC = "attempt_utc"
    private const val KEY_SESSION_ATTEMPT = "session_attempt"
    private const val KEY_REFUSED_TAG = "refused_tag"
    private const val KEY_NOTIFIED_REFUSAL = "notified_refusal"

    /** What Android's developer verification means for an app whose developer has no Google account for it. */
    const val VERIFICATION_REFUSED = "Android refused this update, because OmniGuard's developer is not registered with Google. " +
        "Install it from a computer with \"adb install -r\", or turn on Android's advanced flow for apps from unregistered " +
        "developers and tap Download & Install again. OmniGuard no longer tries this version by itself."
    const val VERIFICATION_HELP_URL = "https://developer.android.com/developer-verification"

    const val DEFAULT_LATEST_RELEASE_URL =
        "https://api.github.com/repos/Kavin-Re/OmniMonitor/releases/latest"

    private const val MAX_REDIRECTS = 5
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 30_000
    private const val MAX_APK_BYTES = 128L * 1024L * 1024L
    private const val MAX_TEXT_BYTES = 2 * 1024 * 1024
    private const val API_JSON = "application/vnd.github+json"

    /** The worker offers the same release at most this often, and never downloads it again in between. */
    internal const val MAX_BACKGROUND_ATTEMPTS = 3
    internal const val BACKGROUND_INTERVAL_MS = 3 * 86_400_000L

    private const val NO_SESSION = -1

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

    /** Why Android would refuse to install an update right now. */
    enum class InstallBlocker(val explanation: String) {
        POLICY("A rule on this phone forbids installing apps, so OmniGuard cannot update itself."),
        PERMISSION("Allow OmniGuard to install apps first. Android asks for this once.")
    }

    enum class Progress { IDLE, CHECKING, DOWNLOADING, WAITING_FOR_USER }

    /** What the App Updates section shows. */
    data class Status(
        val autoUpdate: Boolean = true,
        val lastCheckUtc: Long = 0L,
        val availableTag: String? = null,
        val error: String? = null,
        val blocker: InstallBlocker? = null,
        val deviceOwner: Boolean = false,
        /** Developer verification stopped exactly the offered release. Stays until that release is no longer offered. */
        val refusedByVerification: Boolean = false
    )

    private val _progress = MutableStateFlow(Progress.IDLE)
    val progress: StateFlow<Progress> = _progress.asStateFlow()

    private val _changes = MutableStateFlow(0)

    /** Counts up whenever [status] may have changed. */
    val changes: StateFlow<Int> = _changes.asStateFlow()

    /** Outlives the screen, so that scrolling or leaving the tab does not stop a download. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val installing = Mutex()

    private fun prefs(context: Context): SharedPreferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun edit(context: Context, change: SharedPreferences.Editor.() -> Unit) {
        prefs(context).edit().apply(change).apply()
        _changes.update { it + 1 }
    }

    fun isAutoUpdateEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_AUTO_UPDATE_ENABLED, true)

    /** Call [com.omniguard.app.AppUpdateWorker.sync] afterwards, so that the daily check starts or stops. */
    fun setAutoUpdateEnabled(context: Context, enabled: Boolean) =
        edit(context) { putBoolean(KEY_AUTO_UPDATE_ENABLED, enabled) }

    fun lastCheckUtc(context: Context): Long = prefs(context).getLong(KEY_LAST_CHECK_UTC, 0L)

    fun lastAvailableTag(context: Context): String? = prefs(context).getString(KEY_LAST_AVAILABLE_TAG, null)

    fun lastError(context: Context): String? = prefs(context).getString(KEY_LAST_ERROR, null)

    fun status(context: Context) = Status(
        autoUpdate = isAutoUpdateEnabled(context),
        lastCheckUtc = lastCheckUtc(context),
        availableTag = lastAvailableTag(context),
        error = lastError(context),
        blocker = installBlocker(context),
        deviceOwner = DeviceOwnerEnforcer.isDeviceOwner(context),
        refusedByVerification = lastAvailableTag(context).let { it != null && it == refusedTag(context) }
    )

    private fun refusedTag(context: Context): String? = prefs(context).getString(KEY_REFUSED_TAG, null)

    private fun recordCheckResult(context: Context, tag: String?) = edit(context) {
        putLong(KEY_LAST_CHECK_UTC, System.currentTimeMillis())
        putString(KEY_LAST_AVAILABLE_TAG, tag)
        remove(KEY_LAST_ERROR)
    }

    /** Keeps the known release: a failed check does not mean that it is gone. */
    internal fun recordError(context: Context, error: String?) = edit(context) { putString(KEY_LAST_ERROR, error) }

    internal fun setProgress(value: Progress) {
        _progress.value = value
    }

    /**
     * A Device Owner installs without the "Install unknown apps" switch. DISALLOW_INSTALL_APPS stops everybody, also
     * a Device Owner. DeviceOwnerEnforcer never sets it, but another tool may.
     */
    fun installBlocker(context: Context): InstallBlocker? = when {
        context.getSystemService(UserManager::class.java).hasUserRestriction(UserManager.DISALLOW_INSTALL_APPS) ->
            InstallBlocker.POLICY
        DeviceOwnerEnforcer.isDeviceOwner(context) -> null
        !context.packageManager.canRequestPackageInstalls() -> InstallBlocker.PERMISSION
        else -> null
    }

    /** "Check for Updates" in the console. */
    fun startCheck(context: Context) {
        val app = context.applicationContext
        scope.launch { checkForUpdate(app) }
    }

    /** "Download & Install" in the console. Reads the release again, because the known one may be days old. */
    fun startInstall(context: Context) {
        val app = context.applicationContext
        scope.launch {
            val check = checkForUpdate(app)
            if (check is UpdateCheckResult.Available) downloadAndInstall(app, check.release, userInitiated = true)
        }
    }

    /** The daily run of the worker. */
    internal suspend fun updateInBackground(
        context: Context,
        releaseApiUrl: String = DEFAULT_LATEST_RELEASE_URL,
        nowUtc: Long = System.currentTimeMillis(),
        allowLocalhostHttpForTests: Boolean = false
    ) {
        if (!isAutoUpdateEnabled(context)) return
        val check = checkForUpdate(context, releaseApiUrl, allowLocalhostHttpForTests = allowLocalhostHttpForTests)
        val release = (check as? UpdateCheckResult.Available)?.release ?: return
        val blocker = installBlocker(context)
        if (blocker != null) {
            recordError(context, blocker.explanation)
            if (blocker == InstallBlocker.PERMISSION && isBackgroundDue(context, permissionAttempt(release), nowUtc)) {
                countAttempt(context, permissionAttempt(release), nowUtc)
                UpdateNotifier.postPermissionNeeded(context, release.tagName)
            }
            return
        }
        if (!isBackgroundDue(context, release.expectedSha256, nowUtc)) return
        downloadAndInstall(context, release, userInitiated = false, allowLocalhostHttpForTests, nowUtc)
    }

    private fun permissionAttempt(release: UpdateReleaseInfo) = "permission:${release.expectedSha256}"

    internal fun isBackgroundDue(context: Context, attempt: String, nowUtc: Long): Boolean {
        val prefs = prefs(context)
        if (prefs.getString(KEY_ATTEMPT, null) != attempt) return true
        return prefs.getInt(KEY_ATTEMPT_COUNT, 0) < MAX_BACKGROUND_ATTEMPTS &&
            nowUtc - prefs.getLong(KEY_ATTEMPT_UTC, 0L) !in 0 until BACKGROUND_INTERVAL_MS
    }

    private fun countAttempt(context: Context, attempt: String, nowUtc: Long, final: Boolean = false) {
        val prefs = prefs(context)
        val before = if (prefs.getString(KEY_ATTEMPT, null) == attempt) prefs.getInt(KEY_ATTEMPT_COUNT, 0) else 0
        edit(context) {
            putString(KEY_ATTEMPT, attempt)
            putInt(KEY_ATTEMPT_COUNT, if (final) MAX_BACKGROUND_ATTEMPTS else before + 1)
            putLong(KEY_ATTEMPT_UTC, nowUtc)
        }
    }

    suspend fun checkForUpdate(
        context: Context,
        releaseApiUrl: String = DEFAULT_LATEST_RELEASE_URL,
        currentVersionCode: Int = BuildConfig.VERSION_CODE,
        currentVersionName: String = BuildConfig.VERSION_NAME,
        isSharedPhoneFlavor: Boolean = BuildConfig.SHARED_PHONE_ONLY,
        allowLocalhostHttpForTests: Boolean = false
    ): UpdateCheckResult = withContext(Dispatchers.IO) {
        setProgress(Progress.CHECKING)
        try {
            val jsonText = fetchText(releaseApiUrl, API_JSON, allowLocalhostHttpForTests)
            if (jsonText == null) {
                // GitHub answers 404 as long as nothing is published.
                recordCheckResult(context, null)
                return@withContext UpdateCheckResult.UpToDate(currentVersionCode, null)
            }
            val parsed = parseReleaseJson(jsonText, isSharedPhoneFlavor) { url ->
                fetchText(url, "*/*", allowLocalhostHttpForTests) ?: error("The checksum file is missing")
            } ?: error("The latest release has no signed APK with a checksum for this app")

            if (isReleaseNewer(parsed.versionCode, parsed.tagName, currentVersionCode, currentVersionName)) {
                recordCheckResult(context, parsed.tagName)
                UpdateCheckResult.Available(parsed)
            } else {
                recordCheckResult(context, null)
                UpdateCheckResult.UpToDate(currentVersionCode, parsed.tagName)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            edit(context) {
                putLong(KEY_LAST_CHECK_UTC, System.currentTimeMillis())
                putString(KEY_LAST_ERROR, e.readable())
            }
            UpdateCheckResult.Error(e.readable())
        } finally {
            setProgress(Progress.IDLE)
        }
    }

    suspend fun downloadAndInstall(
        context: Context,
        release: UpdateReleaseInfo,
        userInitiated: Boolean,
        allowLocalhostHttpForTests: Boolean = false,
        nowUtc: Long = System.currentTimeMillis()
    ): UpdateInstallResult = withContext(Dispatchers.IO) {
        if (!installing.tryLock()) return@withContext UpdateInstallResult.Failed("An update is already being prepared")
        try {
            installBlocker(context)?.let { error(it.explanation) }
            setProgress(Progress.DOWNLOADING)
            val otaDir = File(context.filesDir, "ota").apply { mkdirs() }
            val stagedApk = File(otaDir, "update.apk")
            // An update that waits for the user is still here, so it does not have to be downloaded again.
            if (!stagedApk.isFile || sha256Of(stagedApk) != release.expectedSha256) {
                stagedApk.delete()
                val part = File(otaDir, "update.apk.part")
                try {
                    val actual = download(release.apkUrl, part, allowLocalhostHttpForTests)
                    if (actual != release.expectedSha256) {
                        if (!userInitiated) countAttempt(context, release.expectedSha256, nowUtc)
                        error("SHA-256 mismatch (expected ${release.expectedSha256}, got $actual)")
                    }
                    if (!part.renameTo(stagedApk)) error("The downloaded APK could not be saved")
                } finally {
                    part.delete()
                }
            }

            val refusal = verifyDownloadedApk(context, stagedApk, release.versionCode)
            if (refusal != null) {
                stagedApk.delete()
                // The same file will never pass, so the worker leaves this release alone from now on.
                countAttempt(context, release.expectedSha256, nowUtc, final = true)
                error(refusal)
            }
            if (!userInitiated) countAttempt(context, release.expectedSha256, nowUtc)
            commitPackageInstallerSession(context, stagedApk, release.expectedSha256, userInitiated)
            UpdateInstallResult.SessionCommitted
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            recordError(context, e.readable())
            UpdateInstallResult.Failed(e.readable())
        } finally {
            _progress.compareAndSet(Progress.DOWNLOADING, Progress.IDLE)
            installing.unlock()
        }
    }

    private fun Exception.readable(): String = message?.takeIf { it.isNotBlank() } ?: javaClass.simpleName

    /** The names that `.github/workflows/release.yml` publishes. An unsigned build is called "…-release-unsigned.apk". */
    internal fun apkAssetName(isSharedPhoneFlavor: Boolean): String =
        if (isSharedPhoneFlavor) "app-guard-sharedPhone-release.apk" else "app-guard-family-release.apk"

    internal fun parseReleaseJson(
        jsonText: String,
        isSharedPhoneFlavor: Boolean,
        checksumFetcher: (String) -> String
    ): UpdateReleaseInfo? {
        val root = JSONObject(jsonText)
        val tagName = root.optString("tag_name").trim()
        if (tagName.isBlank() || root.optBoolean("draft") || root.optBoolean("prerelease")) return null
        val body = root.optString("body")
        val assets = root.optJSONArray("assets") ?: return null
        val urlByName = (0 until assets.length()).mapNotNull { assets.optJSONObject(it) }
            .associate { it.optString("name") to it.optString("browser_download_url") }

        val apkName = apkAssetName(isSharedPhoneFlavor)
        val apkUrl = urlByName[apkName]?.takeIf { it.isNotBlank() } ?: return null
        val expectedSha256 = resolveExpectedSha256(
            apkName = apkName,
            body = body,
            checksumsUrl = urlByName["sha256sums.txt"],
            checksumFetcher = checksumFetcher
        ) ?: return null

        return UpdateReleaseInfo(
            tagName = tagName,
            versionCode = parseVersionCodeFromBody(body),
            apkName = apkName,
            apkUrl = apkUrl,
            expectedSha256 = expectedSha256,
            releaseNotesUrl = root.optString("html_url")
        )
    }

    /**
     * The checksum of exactly this file. A checksum file that cannot be read is an error of [checksumFetcher], not a
     * reason to trust something else. The release text counts only without such a file, and only on a line that
     * names the APK, because the text can list both flavors.
     */
    internal fun resolveExpectedSha256(
        apkName: String,
        body: String,
        checksumsUrl: String?,
        checksumFetcher: (String) -> String
    ): String? {
        val hashes = if (!checksumsUrl.isNullOrBlank()) {
            // The format of `sha256sum`: the hash, a space, then a space or "*", then the name.
            checksumFetcher(checksumsUrl).lineSequence().mapNotNull { SUMS_LINE.matchEntire(it.trim()) }
                .filter { it.groupValues[2] == apkName }.map { it.groupValues[1] }
        } else {
            val name = Regex("(?<![\\w.-])${Regex.escape(apkName)}(?![\\w.-])")
            body.lineSequence().filter { name.containsMatchIn(it) }.flatMap { SHA256_HEX.findAll(it) }.map { it.value }
        }
        return hashes.map { it.lowercase() }.distinct().singleOrNull()
    }

    private val SUMS_LINE = Regex("""([0-9a-fA-F]{64})\s+\*?(\S+)""")
    private val SHA256_HEX = Regex("""\b[0-9a-fA-F]{64}\b""")
    private val VERSION_CODE_LINE = Regex("""(?im)^[\s*-]*versionCode\s*[:=]\s*(\d+)\s*$""")
    private val VERSION_NAME = Regex("""(\d{1,9})\.(\d{1,9})(?:\.(\d{1,9}))?""")

    /** 0 when the release does not say it. */
    internal fun parseVersionCodeFromBody(body: String): Int =
        VERSION_CODE_LINE.find(body)?.groupValues?.get(1)?.toIntOrNull() ?: 0

    internal fun isReleaseNewer(
        releaseVersionCode: Int,
        releaseTag: String,
        currentVersionCode: Int,
        currentVersionName: String
    ): Boolean {
        if (releaseVersionCode > 0 && currentVersionCode > 0) return releaseVersionCode > currentVersionCode
        val remote = parseSemver(releaseTag) ?: return false
        val local = parseSemver(currentVersionName) ?: return false
        return remote.zip(local).firstOrNull { (r, l) -> r != l }?.let { (r, l) -> r > l } ?: false
    }

    private fun parseSemver(raw: String): List<Int>? =
        VERSION_NAME.find(raw)?.groupValues?.drop(1)?.map { it.toIntOrNull() ?: 0 }

    /**
     * Returns why the file must not be installed, or null when it is fine. [announcedVersionCode] is what the release
     * says about it, or 0.
     */
    internal fun verifyDownloadedApk(context: Context, apkFile: File, announcedVersionCode: Int = 0): String? {
        if (!apkFile.exists() || apkFile.length() <= 0L) return "Downloaded APK missing"
        val pm = context.packageManager
        // Android 10 and 13 read the certificates of a file only when the old flag is set too.
        @Suppress("DEPRECATION")
        val archive = pm.getPackageArchiveInfo(
            apkFile.absolutePath, PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES
        ) ?: return "Invalid APK archive"
        if (archive.packageName != context.packageName) return "Package mismatch: ${archive.packageName}"

        val installed = pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        // Android would accept the same version again, and the worker would then install it every day.
        if (archive.longVersionCode <= installed.longVersionCode) {
            return "Not newer than the installed version (${archive.longVersionCode} <= ${installed.longVersionCode})"
        }
        if (announcedVersionCode > 0 && archive.longVersionCode != announcedVersionCode.toLong()) {
            return "The APK has version ${archive.longVersionCode}, but the release says $announcedVersionCode"
        }
        val installedSigners = signersOf(installed)
        val archiveSigners = signersOf(archive)
        if (installedSigners == null || archiveSigners == null || !archiveSigners.mayUpdate(installedSigners)) {
            return "Signing certificate mismatch"
        }
        return null
    }

    /** SHA-256 digests. [lineage] goes from the first key to the current one, and is empty with several signers. */
    internal data class Signers(val current: Set<String>, val lineage: List<String>) {
        /** The rule of Android: the same signers, or a rotated key whose lineage contains the installed key. */
        fun mayUpdate(installed: Signers): Boolean = when {
            current.isEmpty() || installed.current.isEmpty() -> false
            current == installed.current -> true
            else -> lineage.isNotEmpty() && installed.lineage.isNotEmpty() && installed.current.single() in lineage
        }
    }

    private fun signersOf(info: PackageInfo): Signers? {
        val signing = info.signingInfo ?: return null
        val md = MessageDigest.getInstance("SHA-256")
        fun digests(signatures: Array<android.content.pm.Signature>?) =
            signatures.orEmpty().map { md.digest(it.toByteArray()).toHex() }
        if (signing.hasMultipleSigners()) return Signers(digests(signing.apkContentsSigners).toSet(), emptyList())
        val lineage = digests(signing.signingCertificateHistory)
        return Signers(setOfNotNull(lineage.lastOrNull()), lineage)
    }

    /** True for the session that was committed last. Android also reports the end of the older ones it replaced. */
    internal fun isCurrentSession(context: Context, sessionId: Int): Boolean =
        sessionId != NO_SESSION && prefs(context).getInt(KEY_SESSION_ID, NO_SESSION) == sessionId

    private fun abandonSessions(context: Context) {
        edit(context) { putInt(KEY_SESSION_ID, NO_SESSION) }
        val installer = context.packageManager.packageInstaller
        for (session in installer.mySessions) runCatching { installer.abandonSession(session.sessionId) }
    }

    private fun commitPackageInstallerSession(context: Context, apkFile: File, attempt: String, userInitiated: Boolean) {
        abandonSessions(context)
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setSize(apkFile.length())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setRequireUserAction(
                    if (DeviceOwnerEnforcer.isDeviceOwner(context)) {
                        PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED
                    } else {
                        PackageInstaller.SessionParams.USER_ACTION_REQUIRED
                    }
                )
            }
        }
        val sessionId = installer.createSession(params)
        try {
            installer.openSession(sessionId).use { session ->
                session.openWrite("omniguard_update", 0, apkFile.length()).use { out ->
                    apkFile.inputStream().use { it.copyTo(out) }
                    session.fsync(out)
                }
                val callback = Intent(context, UpdateInstallReceiver::class.java)
                    .setAction(UpdateInstallReceiver.ACTION_INSTALL_STATUS)
                    .putExtra(UpdateInstallReceiver.EXTRA_USER_INITIATED, userInitiated)
                // Mutable, because Android adds the result. The receiver is named and not exported.
                val pendingIntent = PendingIntent.getBroadcast(
                    context, sessionId, callback, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
                )
                edit(context) {
                    putInt(KEY_SESSION_ID, sessionId)
                    putString(KEY_SESSION_ATTEMPT, attempt)
                    remove(KEY_LAST_ERROR)
                    remove(KEY_REFUSED_TAG)
                }
                session.commit(pendingIntent.intentSender)
            }
        } catch (e: Exception) {
            edit(context) { putInt(KEY_SESSION_ID, NO_SESSION) }
            runCatching { installer.abandonSession(sessionId) }
            throw e
        }
    }

    /** Android refused the file itself, for example because the phone is too old for it. */
    internal fun stopOfferingInBackground(context: Context) {
        // An install that the user started was not counted, so the worker would still try it.
        val attempt = prefs(context).getString(KEY_SESSION_ATTEMPT, null) ?: prefs(context).getString(KEY_ATTEMPT, null) ?: return
        countAttempt(context, attempt, System.currentTimeMillis(), final = true)
    }

    /** Only the first refusal of a release is news. Returns its name then, and null afterwards. */
    internal fun rememberVerificationRefusal(context: Context): String? {
        stopOfferingInBackground(context)
        val tag = lastAvailableTag(context) ?: return null
        val isNews = prefs(context).getString(KEY_NOTIFIED_REFUSAL, null) != tag
        edit(context) {
            putString(KEY_REFUSED_TAG, tag)
            putString(KEY_NOTIFIED_REFUSAL, tag)
            remove(KEY_LAST_ERROR)
        }
        return tag.takeIf { isNews }
    }

    internal fun deleteStagedFiles(context: Context) {
        File(context.filesDir, "ota").deleteRecursively()
    }

    /** After any new version was installed: nothing about the old offer is true any more. */
    internal fun onPackageReplaced(context: Context) {
        deleteStagedFiles(context)
        runCatching { abandonSessions(context) }
        edit(context) {
            remove(KEY_LAST_AVAILABLE_TAG)
            remove(KEY_LAST_ERROR)
            remove(KEY_SESSION_ID)
            remove(KEY_ATTEMPT)
            remove(KEY_ATTEMPT_COUNT)
            remove(KEY_ATTEMPT_UTC)
            remove(KEY_SESSION_ATTEMPT)
            remove(KEY_REFUSED_TAG)
            remove(KEY_NOTIFIED_REFUSAL)
        }
        setProgress(Progress.IDLE)
        UpdateNotifier.cancel(context)
    }

    /** Returns null for "not found". */
    private fun fetchText(url: String, accept: String, allowLocalhostHttpForTests: Boolean): String? {
        val conn = openValidatedConnection(url, accept, allowLocalhostHttpForTests)
        return try {
            val code = conn.responseCode
            if (code == HttpURLConnection.HTTP_NOT_FOUND) return null
            if (code == 403 || code == 429) error("GitHub refuses more checks from this network for now. Try again in an hour.")
            if (code !in 200..299) error("HTTP $code from ${conn.url.host}")
            val out = ByteArrayOutputStream()
            conn.inputStream.use { input ->
                input.readChunks { buf, read ->
                    out.write(buf, 0, read)
                    if (out.size() > MAX_TEXT_BYTES) error("The answer from ${conn.url.host} is too long")
                }
            }
            out.toString("UTF-8")
        } finally {
            conn.disconnect()
        }
    }

    /** Returns the SHA-256 of what was received. */
    private suspend fun download(url: String, destFile: File, allowLocalhostHttpForTests: Boolean): String {
        val job = currentCoroutineContext()
        val conn = openValidatedConnection(url, "*/*", allowLocalhostHttpForTests)
        try {
            val code = conn.responseCode
            if (code !in 200..299) error("HTTP $code downloading APK")
            val md = MessageDigest.getInstance("SHA-256")
            var total = 0L
            conn.inputStream.use { input ->
                destFile.outputStream().use { output ->
                    input.readChunks { buf, read ->
                        job.ensureActive()
                        total += read
                        if (total > MAX_APK_BYTES) error("APK exceeds size limit")
                        md.update(buf, 0, read)
                        output.write(buf, 0, read)
                    }
                }
            }
            // Not every HTTP client reports a connection that ended early.
            val announced = conn.contentLengthLong
            if (announced >= 0 && total != announced) error("The download was cut off")
            return md.digest().toHex()
        } finally {
            conn.disconnect()
        }
    }

    private fun sha256Of(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { it.readChunks { buf, read -> md.update(buf, 0, read) } }
        return md.digest().toHex()
    }

    private inline fun InputStream.readChunks(onChunk: (ByteArray, Int) -> Unit) {
        val buf = ByteArray(16 * 1024)
        while (true) {
            val read = read(buf)
            if (read < 0) return
            onChunk(buf, read)
        }
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    private fun openValidatedConnection(
        initialUrl: String,
        accept: String,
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
                setRequestProperty("Accept", accept)
                setRequestProperty("User-Agent", "OmniGuard/${BuildConfig.VERSION_NAME}")
            }
            if (conn.responseCode !in REDIRECTS) return conn
            val location = conn.getHeaderField("Location")
            conn.disconnect()
            if (location.isNullOrBlank()) error("Redirect without Location header")
            currentUrl = URL(parsed, location).toString()
        }
        error("Too many redirects")
    }

    private val REDIRECTS = setOf(301, 302, 303, 307, 308)
}
