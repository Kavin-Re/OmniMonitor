package com.omnimonitor.app.core.monitoring

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Whether the screen is on, for the life of the process. */
object ScreenState {
    @Volatile
    private var state: MutableStateFlow<Boolean>? = null

    fun isOn(context: Context): StateFlow<Boolean> = state ?: synchronized(this) {
        state ?: watch(context.applicationContext).also { state = it }
    }

    private fun watch(context: Context): MutableStateFlow<Boolean> {
        val flow = MutableStateFlow(context.getSystemService(PowerManager::class.java)?.isInteractive ?: true)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                flow.value = intent.action == Intent.ACTION_SCREEN_ON
            }
        }
        val filter = IntentFilter(Intent.ACTION_SCREEN_ON).apply { addAction(Intent.ACTION_SCREEN_OFF) }
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        return flow
    }
}
