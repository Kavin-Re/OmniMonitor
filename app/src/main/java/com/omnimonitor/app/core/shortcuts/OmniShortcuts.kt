package com.omnimonitor.app.core.shortcuts

import android.content.Context
import android.content.Intent
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import com.omnimonitor.app.MainActivity

/**
 * Dynamic launcher shortcuts (A3) for 1-tap access to Focus Guard, Timeline, Mark Moment & Signal.
 */
object OmniShortcuts {
    fun publish(context: Context) {
        val shortcuts = listOf(
            build(context, "sc_devices", "Devices & Fleet", "4-device workstation & mesh peers", "devices", android.R.drawable.ic_menu_manage),
            build(context, "sc_mark", "Mark Moment", "Drop timestamped note in Timeline", "mark_moment", android.R.drawable.ic_menu_edit),
            build(context, "sc_timeline", "Between X & Y", "Inspect recent phone activity", "timeline", android.R.drawable.ic_menu_recent_history),
            build(context, "sc_net", "Network Health", "DNS, TCP & signal probe", "radio", android.R.drawable.ic_menu_compass)
        )
        runCatching { ShortcutManagerCompat.setDynamicShortcuts(context, shortcuts) }
    }

    private fun build(
        context: Context,
        id: String,
        shortLabel: String,
        longLabel: String,
        route: String,
        iconRes: Int
    ): ShortcutInfoCompat {
        val intent = Intent(context, MainActivity::class.java).apply {
            action = Intent.ACTION_VIEW
            putExtra("navigate_to", route)
        }
        return ShortcutInfoCompat.Builder(context, id)
            .setShortLabel(shortLabel)
            .setLongLabel(longLabel)
            .setIcon(IconCompat.createWithResource(context, iconRes))
            .setIntent(intent)
            .build()
    }
}
