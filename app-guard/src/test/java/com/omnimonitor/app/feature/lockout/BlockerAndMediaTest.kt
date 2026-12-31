package com.omnimonitor.app.feature.lockout

import android.content.Context
import android.content.Intent
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.PlaybackState
import androidx.test.core.app.ApplicationProvider
import com.omniguard.app.MediaPlaybackTracker
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.database.entity.LockRuleMemberEntity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowSettings

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class BlockerAndMediaTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val covered = mutableListOf<String>()
    private val realStarter = BlockerLauncher.starter
    private val realFallback = BlockerLauncher.fallback

    @Before
    fun setUp() {
        ShadowSettings.setCanDrawOverlays(true)
        BlockerLauncher.onLockScreenVisible(false)
        BlockerLauncher.fallback = { covered += it; true }
    }

    @After
    fun tearDown() {
        BlockerLauncher.starter = realStarter
        BlockerLauncher.fallback = realFallback
    }

    private fun launch() = BlockerLauncher.launch(
        context, Intent(context, LockedAppActivity::class.java).putExtra(LockedAppActivity.EXTRA_REASON, "Time is up")
    )

    private fun passTime(ms: Long) = ShadowLooper.idleMainLooper(ms, java.util.concurrent.TimeUnit.MILLISECONDS)

    @Test
    fun aStartThatAndroidSilentlyDrops_isCoveredAfterwards() {
        BlockerLauncher.starter = { _, _ -> }
        assertEquals(BlockerLauncher.Route.OVERLAY, launch())
        passTime(BlockerLauncher.CONFIRM_DELAY_MS - 100)
        launch() // A second attempt does not push the check back.
        assertTrue(covered.isEmpty())
        passTime(100)
        assertEquals(listOf("Time is up"), covered)
    }

    @Test
    fun aLockScreenThatAppears_isNotCovered() {
        BlockerLauncher.starter = { _, _ -> BlockerLauncher.onLockScreenVisible(true) }
        launch()
        passTime(5_000)
        assertTrue(covered.isEmpty())
    }

    @Test
    fun aStartThatThrows_isCoveredAtOnce() {
        BlockerLauncher.starter = { _, _ -> throw SecurityException() }
        launch()
        assertEquals(1, covered.size)
    }

    private fun controller(pkg: String): MediaController =
        MediaController(context, MediaSession(context, pkg).sessionToken).also { shadowOf(it).setPackageName(pkg) }

    private fun MediaController.become(state: Int) {
        val playback = PlaybackState.Builder().setState(state, 0L, 1f).build()
        shadowOf(this).setPlaybackState(playback)
        shadowOf(this).executeOnPlaybackStateChanged(playback)
        ShadowLooper.idleMainLooper()
    }

    @Test
    fun pausingAndPlayingInOneSession_updatesTheSet() {
        var playing = emptySet<String>()
        val tracker = MediaPlaybackTracker { playing = it }
        val spotify = controller("com.spotify.music")
        tracker.follow(listOf(spotify))
        assertTrue(playing.isEmpty())
        spotify.become(PlaybackState.STATE_PLAYING)
        assertEquals(setOf("com.spotify.music"), playing)
        spotify.become(PlaybackState.STATE_PAUSED)
        assertTrue(playing.isEmpty())
        tracker.follow(emptyList())
        assertTrue("callbacks must be removed with their session", shadowOf(spotify).callbacks.isEmpty())
    }

    @Test
    fun onlyLockedPlayingApps_arePaused_andOneThatIgnoresItIsReported() {
        val tracker = MediaPlaybackTracker { }
        val game = controller("com.example.game")
        val music = controller("com.example.music")
        tracker.follow(listOf(game, music))
        game.become(PlaybackState.STATE_PLAYING)
        music.become(PlaybackState.STATE_PLAYING)
        repeat(3) { assertTrue(tracker.pause(setOf("com.example.game")).isEmpty()) }
        assertEquals(setOf("com.example.game"), tracker.pause(setOf("com.example.game")))
        game.become(PlaybackState.STATE_PAUSED)
        assertTrue(tracker.pause(setOf("com.example.game")).isEmpty())
    }

    @Test
    fun aGuestVisit_leavesTheOwnersListExactlyAsItWas() = runBlocking {
        val dao = AppDatabase.getInstance(context).lockDao()
        androidx.work.WorkManager.initialize(context, androidx.work.Configuration.Builder().build())
        try {
            val pool = GameLockoutCoordinator.ensureDefaultGamesPool(context)
            dao.upsertRule(pool.copy(enabled = false))
            GameLockoutCoordinator.setScheduleEnabled(context, "sleep", false)
            val user = ReinstallGuard.currentUserSerial(context)
            dao.upsertMember(LockRuleMemberEntity(pool.ruleId, "com.google.android.youtube", user, "abc", "MANUAL_INCLUDE", false))
            dao.upsertMember(LockRuleMemberEntity(pool.ruleId, "org.schabi.newpipe", user, null, "MANUAL_EXCLUDE", true))
            val before = dao.getMembersForRule(pool.ruleId).toSet()

            GuestVisitManager.startGuestVisit(context, dao, 60, 1_800_000_000_000L, 1_000L)
            assertTrue(dao.getMembersForRule(pool.ruleId).none { it.packageName == "org.schabi.newpipe" && it.excluded })
            assertTrue(dao.getRule(pool.ruleId)!!.enabled)
            GuestVisitManager.startGuestVisit(context, dao, 120, 1_800_000_000_000L, 1_000L)
            // Something the owner adds during the visit must survive it.
            val added = LockRuleMemberEntity(pool.ruleId, "com.example.added", user, null, "MANUAL_INCLUDE", false)
            dao.upsertMember(added)

            GuestVisitManager.endGuestVisit(context, dao)
            assertEquals(before + added, dao.getMembersForRule(pool.ruleId).toSet())
            assertFalse(dao.getRule(pool.ruleId)!!.enabled)
            assertFalse(GameLockoutCoordinator.sleepSchedule.enabled)
        } finally {
            AppDatabase.getInstance(context).close()
            AppDatabase::class.java.declaredFields.first { it.name == "INSTANCE" }.apply { isAccessible = true }.set(null, null)
        }
    }
}
