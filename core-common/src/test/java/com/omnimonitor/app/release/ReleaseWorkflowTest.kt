package com.omnimonitor.app.release

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The signing key must stay away from third-party code, and the apps read what the release workflow writes. */
class ReleaseWorkflowTest {
    private val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, ".github/workflows").isDirectory }
    private val release = File(root, ".github/workflows/release.yml").readText()
    private val jobs: Map<String, String> = run {
        val text = "\n" + release.substringAfter("\njobs:\n")
        val heads = Regex("(?m)^  ([a-z-]+):\n").findAll(text).toList()
        heads.mapIndexed { i, m -> m.groupValues[1] to text.substring(m.range.first, heads.getOrNull(i + 1)?.range?.first ?: text.length) }.toMap()
    }

    @Test
    fun everyActionIsNamedByItsCommit() {
        val uses = File(root, ".github/workflows").listFiles()!!.flatMap { it.readLines() }.map { it.trim() }.filter { it.startsWith("uses:") }
        assertTrue(uses.size > 10)
        assertEquals(emptyList<String>(), uses.filterNot { Regex("uses: [\\w./-]+@[0-9a-f]{40} # v[\\d.]+").matches(it) })
    }

    @Test
    fun onlyTheSigningJobSeesTheKey_andItRunsNoGradle() {
        assertEquals(setOf("preflight", "build", "sign", "publish"), jobs.keys)
        assertEquals(setOf("sign"), jobs.filterValues { "secrets." in it }.keys)
        assertEquals(setOf("publish"), jobs.filterValues { "contents: write" in it }.keys)
        assertTrue("environment: release" in jobs.getValue("sign"))
        assertFalse("gradle" in jobs.getValue("sign").lowercase())
        assertTrue("if: github.ref_type == 'tag'" in jobs.getValue("publish"))
    }

    @Test
    fun theWrapperChecksWhatItDownloads() =
        assertTrue(Regex("(?m)^distributionSha256Sum=[0-9a-f]{64}$").containsMatchIn(File(root, "gradle/wrapper/gradle-wrapper.properties").readText()))

    @Test
    fun theApkNamesAndTheVersionLineAreWhatTheAppsLookFor() {
        val check = File(root, "scripts/check-release-apks.sh").readText()
        for (apk in listOf("app-guard-sharedPhone-release.apk", "app-guard-family-release.apk", "app-release.apk", "app-sentinel-release.apk")) {
            assertTrue(apk, "check $apk " in check && "| $apk |" in release)
        }
        assertTrue(Regex("(?m)^ *versionCode: \\\$OMNI_VERSION_CODE$").containsMatchIn(release))
    }
}
