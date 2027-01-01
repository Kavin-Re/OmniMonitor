package com.omnimonitor.app.core.update

import org.json.JSONObject

data class ReleaseInfo(
    val tagName: String,
    val versionCode: Int,
    val apkName: String,
    val apkUrl: String,
    val expectedSha256: String,
    /** 0 when the release does not say it. */
    val sizeBytes: Long = 0L
)

/** Reads a GitHub release. Takes only the APK with the exact name, and only with its checksum. */
object ReleaseParser {
    fun parseReleaseJson(
        jsonText: String,
        apkName: String,
        checksumFetcher: (String) -> String
    ): ReleaseInfo? {
        val root = JSONObject(jsonText)
        val tagName = root.optString("tag_name").trim()
        if (tagName.isBlank() || root.optBoolean("draft") || root.optBoolean("prerelease")) return null
        val body = root.optString("body")
        val assets = root.optJSONArray("assets") ?: return null
        val byName = (0 until assets.length()).mapNotNull { assets.optJSONObject(it) }
            .associateBy { it.optString("name") }
        fun urlOf(name: String) = byName[name]?.optString("browser_download_url")?.takeIf { it.isNotBlank() }

        val apkUrl = urlOf(apkName) ?: return null
        val expectedSha256 = resolveExpectedSha256(
            apkName = apkName,
            body = body,
            checksumsUrl = urlOf("sha256sums.txt"),
            checksumFetcher = checksumFetcher
        ) ?: return null

        return ReleaseInfo(
            tagName = tagName,
            versionCode = parseVersionCodeFromBody(body),
            apkName = apkName,
            apkUrl = apkUrl,
            expectedSha256 = expectedSha256,
            sizeBytes = byName[apkName]?.optLong("size") ?: 0L
        )
    }

    /**
     * The checksum of exactly this file. A checksum file that cannot be read is an error of [checksumFetcher], not a
     * reason to trust something else. The release text counts only without such a file, and only on a line that
     * names the APK, because the text lists several apps.
     */
    fun resolveExpectedSha256(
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
    fun parseVersionCodeFromBody(body: String): Int =
        VERSION_CODE_LINE.find(body)?.groupValues?.get(1)?.toIntOrNull() ?: 0

    fun isReleaseNewer(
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
}
