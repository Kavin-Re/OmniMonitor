package com.omnimonitor.app.feature.lockout

import android.app.usage.UsageEvents.Event
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.feature.lockout.GameLockoutCoordinator.UsageTransition
import com.omnimonitor.app.telemetry.firewall.FirewallState
import kotlin.random.Random
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The findings P2-1, P2-3, P2-7 and P2-13 of the real-device audit. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class OpenFindingsTest {
    @get:Rule
    val state = GuardStateRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val now = 1_800_000_000_000L
    private val minute = 60_000L
    private val hour = 60 * minute
    private val secret = ByteArray(20) { (it + 1).toByte() }

    // P2-1

    private val events = mutableListOf<UsageTransition>()
    private val cursor = ForegroundEventCursor()

    private fun event(pkg: String, type: Int, at: Long) { events += UsageTransition(pkg, "$pkg.Main", type, now + at) }
    private fun look(at: Long) = cursor.update(now + at, now + at, 100 * hour + at) { start, end ->
        events.filter { it.timestampMs in start until end }
    }

    @Test
    fun aGameOpenAllDayStaysVisibleThroughEveryRebuild() {
        event("game", Event.ACTIVITY_RESUMED, 0)
        for (at in minute..10 * hour step 5 * minute) {
            assertEquals("after ${at / minute} min", "game", look(at).latest)
        }
        event("game", Event.ACTIVITY_PAUSED, 10 * hour + minute)
        event("home", Event.ACTIVITY_RESUMED, 10 * hour + minute)
        assertEquals(setOf("home"), look(10 * hour + 2 * minute).visible)
        event("home", Event.SCREEN_NON_INTERACTIVE, 10 * hour + 3 * minute)
        assertTrue(look(10 * hour + 30 * minute).visible.isEmpty())
    }

    @Test
    fun aLongOpenGameIsFoundAfterAProcessRestart() {
        event("game", Event.ACTIVITY_RESUMED, -9 * hour)
        assertEquals("game", look(0).latest)
    }

    @Test
    fun aRebuildCorrectsAnEventThatCameTooLate() {
        event("game", Event.ACTIVITY_RESUMED, 0)
        event("home", Event.ACTIVITY_RESUMED, minute)
        look(2 * minute)
        event("game", Event.ACTIVITY_PAUSED, minute - 100) // Delivered long after it happened.
        assertEquals(setOf("home"), look(20 * minute).visible)
        assertEquals("home", look(20 * minute).latest)
    }

    // P2-3

    private fun reassemble(chunks: List<ByteArray>): ByteArray? {
        val assembler = BleChunkAssembler()
        return chunks.shuffled(Random(1)).map { assembler.offer(it) }.last()
    }

    @Test
    fun aFullFrameFitsThroughTheSmallestBluetoothPackets() {
        val tokens = (1L..15L).map {
            ParentCommandEngine.signCommand(secret, ParentCommandType.SET_BUDGET, "games_pool", 60, it, now).toTokenString()
        }
        val frame = P2pSyncProtocol.encodeAuthenticated("PAIR1", tokens, secret, now).toByteArray()
        val chunks = BleChunkCodec.encodeChunks(frame, BleChunkCodec.SMALLEST_CHUNK_PAYLOAD)
        assertEquals("not the long format", 0, chunks[0][1].toInt())
        assertTrue(chunks.all { it.size <= 20 }) // MTU 23 minus the 3 bytes of Bluetooth.
        assertTrue("not compressed", chunks.sumOf { it.size - 4 } < frame.size * 3 / 4)
        assertEquals(tokens, P2pSyncProtocol.decodeAuthenticated(String(reassemble(chunks)!!), secret, now)?.tokens)
    }

    @Test
    fun theLargestFrameArrivesWholeEvenIfItCannotBeCompressed() {
        val frame = Random(7).nextBytes(P2pSyncProtocol.MAX_FRAME_BYTES).also { it[0] = 'O'.code.toByte() }
        for (size in listOf(BleChunkCodec.SMALLEST_CHUNK_PAYLOAD, BleChunkCodec.DEFAULT_CHUNK_PAYLOAD)) {
            assertArrayEquals(frame, reassemble(BleChunkCodec.encodeChunks(frame, size)))
        }
    }

    @Test
    fun smallFramesKeepTheFormatOfOlderVersions() {
        val chunks = BleChunkCodec.encodeChunks(ByteArray(18 * 64) { 'a'.code.toByte() }, 18)
        assertEquals(64, chunks.size)
        chunks.forEachIndexed { i, chunk -> assertEquals(i to 64, chunk[0].toInt() to chunk[1].toInt()) }
        // Older versions read byte 1 as the number of chunks and refuse 0.
        val long = BleChunkCodec.encodeChunks(Random(3).nextBytes(18 * 64 + 1), 18)
        assertTrue(long.all { it[1].toInt() == 0 })
    }

    @Test
    fun aZipBombOrAnEndlessMessageIsDropped() {
        val bomb = java.io.ByteArrayOutputStream().also { out ->
            java.util.zip.GZIPOutputStream(out).use { it.write(ByteArray(5_000_000)) }
        }.toByteArray()
        assertTrue(bomb.size < P2pSyncProtocol.MAX_FRAME_BYTES)
        assertNull(reassemble(BleChunkCodec.encodeChunks(bomb, 180)))

        val assembler = BleChunkAssembler()
        val endless = (0 until 100).map { byteArrayOf(it.toByte(), 0, 0, 100) + ByteArray(400) }
        assertTrue(endless.all { assembler.offer(it) == null })
    }

    @Test
    fun aLongMessageKeepsTheSessionOpenButNotForever() {
        var clock = 1_000L
        var endsAt = 0L
        val deadline = SyncDeadline({ clock }) { endsAt = clock + it }
        deadline.start(12_000L)
        clock += 1_000L
        deadline.onProgress()
        assertEquals("never shorter than planned", 13_000L, endsAt)
        while (clock < endsAt) {
            clock += 30L
            deadline.onProgress()
        }
        assertEquals(1_000L + SyncDeadline.LONGEST_MS, endsAt)
        deadline.stop()
        clock += 1L
        endsAt = 0L
        deadline.onProgress()
        assertEquals(0L, endsAt)
    }

    // P2-7

    @Test
    fun theNoteAboutPagesInsideAppsGoesAwayOnlyWhenTheSinkholeFilters() {
        val filtering = FirewallState(isActive = true, gamingDomainPackEnabled = true, dnsSinkholeMode = true)
        assertNull(WebGameBlocking.inAppPagesNote(filtering))
        assertNull(WebGameBlocking.inAppPagesNote(FirewallState()))
        for (gap in listOf(
            filtering.copy(isActive = false), filtering.copy(dnsSinkholePaused = true), filtering.copy(bypassedByPrivateDns = true)
        )) assertTrue(WebGameBlocking.inAppPagesNote(gap)!!.contains("Local DNS Sinkhole"))
    }

    // P2-13

    private fun pair() {
        ParentCommandEngine.setPairedSecretBase32(context, TotpEngine.encodeBase32(secret))
        ParentCommandEngine.setPairId(context, "ABCD1234")
        android.os.SystemClock.setCurrentTimeMillis(now)
    }

    private fun status(sender: String, used: Int, at: Long, budget: Int = 60) =
        ParentCommandEngine.signChildStatus(secret, sender, used, budget, used >= budget, at)

    private fun receive(token: String) = runBlocking {
        QrPairingAndCommandHandler.handleScannedPayload(
            context, AppDatabase.getInstance(context).lockDao(), token, now, ownerAuthorized = false
        )
    }

    private val anna = ChildPhone.senderId("ABCD1234", "aaaa1111")
    private val ben = ChildPhone.senderId("ABCD1234", "bbbb2222")

    @Test
    fun twoChildrenOfOnePairingKeepTheirOwnReports() = runBlocking {
        pair()
        receive(status(anna, 20, now - 1_000L).toTokenString())
        // An earlier time than Anna's is not a repeat, because it comes from another phone.
        assertFalse(receive(status(ben, 70, now - 5_000L).toTokenString()) is QrFamilyOutcome.Rejected)
        receive(ParentCommandEngine.signRestrictedApps(secret, anna, listOf("Chess"), now - 1_000L).toTokenString())
        receive(ParentCommandEngine.signRestrictedApps(secret, ben, listOf("Racing"), now - 5_000L).toTokenString())

        val reports = ChildReports.all(context)
        assertEquals(listOf("Phone AAAA" to 20, "Phone BBBB" to 70), reports.map { it.label to it.usedMinutes })
        assertEquals(listOf(listOf("Chess"), listOf("Racing")), reports.map { it.restrictedApps })
        val rows = AppDatabase.getInstance(context).meshDao().getAllPeers().associate { it.peerId to it.status }
        assertEquals(mapOf(anna to "20m / 60m (OPEN)", ben to "70m / 60m (LOCKED)"), rows)

        assertTrue(receive(status(ben, 10, now - 6_000L).toTokenString()) is QrFamilyOutcome.Rejected)
    }

    @Test
    fun reportsOfOlderVersionsStillWorkBesideTaggedOnes() {
        pair()
        receive(status("ABCD1234", 5, now - 2_000L).toTokenString())
        receive(status(anna, 20, now - 1_000L).toTokenString())
        assertEquals(listOf("Phone AAAA", "Paired phone"), ChildReports.all(context).map { it.label })
        // The untagged report is that of an updated phone if nothing follows it.
        android.os.SystemClock.setCurrentTimeMillis(now)
        ChildReports.acceptStatus(context, status(anna, 30, now + 25 * hour))
        assertEquals(listOf("Phone AAAA"), ChildReports.all(context).map { it.label })
    }

    @Test
    fun anOlderParentCanStillVerifyATaggedReport() {
        val token = status(anna, 20, now).toTokenString()
        // What older versions check: seven fields and the signature over the pair ID as sent.
        assertEquals(7, token.split('|').size)
        assertNotNull(ParentCommandEngine.verifyChildStatus(secret, token, now))
        assertNull(ParentCommandEngine.verifyChildStatus(secret, token.replace("aaaa1111", "bbbb2222"), now))
    }

    @Test
    fun theTagIsStableAndNeverBreaksAPairId() {
        assertEquals(ParentCommandEngine.getDeviceTag(context), ParentCommandEngine.getDeviceTag(context))
        val tag = ParentCommandEngine.getDeviceTag(context)
        assertEquals(ChildPhone("A-dev-B", tag), ChildPhone.of(ChildPhone.senderId("A-dev-B", tag)))
        assertNotEquals("", tag)
        val longId = "x".repeat(48)
        assertEquals(ChildPhone(longId, ""), ChildPhone.of(ChildPhone.senderId(longId, tag)))
    }
}
