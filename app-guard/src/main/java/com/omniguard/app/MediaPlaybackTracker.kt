package com.omniguard.app

import android.media.session.MediaController
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper

/** Follows every media session's play and pause, and can pause the ones that belong to locked apps. */
class MediaPlaybackTracker(
    private val handler: Handler = Handler(Looper.getMainLooper()),
    private val onChanged: (Set<String>) -> Unit
) {
    private val callbacks = linkedMapOf<MediaController, MediaController.Callback>()
    private val pauseAttempts = mutableMapOf<String, Int>()

    /** Replaces the followed sessions. Called whenever Android reports that the list changed. */
    @Synchronized
    fun follow(controllers: List<MediaController>) {
        unregisterAll()
        for (controller in controllers) {
            val callback = object : MediaController.Callback() {
                override fun onPlaybackStateChanged(state: PlaybackState?) = publish()
                override fun onSessionDestroyed() = publish()
            }
            runCatching { controller.registerCallback(callback, handler) }
            callbacks[controller] = callback
        }
        publish()
    }

    @Synchronized
    fun stop() {
        unregisterAll()
        pauseAttempts.clear()
        onChanged(emptySet())
    }

    /** Pauses locked apps that are playing. Returns those that kept playing after [MAX_PAUSES] requests. */
    @Synchronized
    fun pause(lockedPackages: Set<String>): Set<String> {
        val playing = callbacks.keys.filter { it.isPlaying() && it.packageName in lockedPackages }
        pauseAttempts.keys.retainAll(playing.mapTo(mutableSetOf()) { it.packageName })
        val stubborn = mutableSetOf<String>()
        for (controller in playing) {
            val attempts = pauseAttempts.merge(controller.packageName, 1, Int::plus) ?: 1
            if (attempts > MAX_PAUSES) stubborn += controller.packageName
            runCatching { controller.transportControls.pause() }
        }
        return stubborn
    }

    @Synchronized
    private fun publish() {
        onChanged(callbacks.keys.filter { it.isPlaying() }.mapNotNullTo(mutableSetOf()) { it.packageName })
    }

    private fun MediaController.isPlaying() = playbackState?.state == PlaybackState.STATE_PLAYING

    private fun unregisterAll() {
        callbacks.forEach { (controller, callback) -> runCatching { controller.unregisterCallback(callback) } }
        callbacks.clear()
    }

    private companion object {
        const val MAX_PAUSES = 3
    }
}
