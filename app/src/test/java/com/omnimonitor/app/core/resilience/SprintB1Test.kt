package com.omnimonitor.app.core.resilience

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.crypto.AEADBadTagException

class SprintB1Test {
    @Test
    fun encryptedBackup_roundtripsAndRejectsWrongPassphrase() {
        val sqliteHeader = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)
        val payload = sqliteHeader + ByteArray(80_000) { (it % 251).toByte() } // spans 2 chunks (>64KB)
        val pass = "correct-horse-battery-staple".toCharArray()

        assertTrue(EncryptedBackupEngine.hasValidSqliteHeader(payload))
        val encrypted = EncryptedBackupEngine.encryptBytes(payload, pass)
        val decrypted = EncryptedBackupEngine.decryptBytes(encrypted, pass)
        assertArrayEquals(payload, decrypted)

        var badTagThrown = false
        try {
            EncryptedBackupEngine.decryptBytes(encrypted, "wrong-pass".toCharArray())
        } catch (_: AEADBadTagException) {
            badTagThrown = true
        }
        assertTrue(badTagThrown)
    }

    @Test
    fun selfCrashGuard_triggersSafeModeAfterThreeRapidCrashes() {
        val now = 1_000_000L
        assertFalse(SelfCrashGuard.evaluateSafeMode(listOf(now - 10_000L, now - 5_000L), now))
        assertTrue(SelfCrashGuard.evaluateSafeMode(listOf(now - 50_000L, now - 20_000L, now - 5_000L), now))
        assertFalse(SelfCrashGuard.evaluateSafeMode(listOf(now - 120_000L, now - 90_000L, now - 5_000L), now))
    }
}
