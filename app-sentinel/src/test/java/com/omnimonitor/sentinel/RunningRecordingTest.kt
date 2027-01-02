package com.omnimonitor.sentinel

import android.app.Application
import android.media.AudioManager
import android.media.MediaRecorder
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RunningRecordingTest {
    @Test
    fun aRecordingThatRunsAlready_isReportedOnceWhenTheWatchStarts() {
        val context: Application = ApplicationProvider.getApplicationContext()
        val audio = context.getSystemService(AudioManager::class.java)
        val mic = shadowOf(audio).createActiveRecordingConfiguration(7, MediaRecorder.AudioSource.MIC, "spy.app")
        shadowOf(audio).setActiveRecordingConfigurations(listOf(mic), false)
        val monitor = SensorSurveillanceMonitor(context)
        monitor.start()
        val deadline = System.nanoTime() + 5_000_000_000L
        while (monitor.events.value.isEmpty() && System.nanoTime() < deadline) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(10)
        }
        shadowOf(audio).setActiveRecordingConfigurations(listOf(mic), true)
        ShadowLooper.idleMainLooper()
        Thread.sleep(200)
        assertEquals(listOf("MICROPHONE"), monitor.events.value.map { it.sensorType })
        monitor.stop()
    }
}
