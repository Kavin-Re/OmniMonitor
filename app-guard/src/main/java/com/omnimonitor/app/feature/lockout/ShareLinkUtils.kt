package com.omnimonitor.app.feature.lockout

import android.content.Context
import android.content.Intent
import android.net.Uri
import java.net.URLEncoder

/**
 * Builds and shares clickable `omnimonitor://sync?t=...` deep links over WhatsApp, SMS, or any share target.
 */
object ShareLinkUtils {
    fun buildSyncLink(token: String): String {
        val encoded = URLEncoder.encode(token.trim(), "UTF-8")
        return "omnimonitor://sync?t=$encoded"
    }

    fun extractTokenFromUri(uri: Uri?): String? {
        if (uri == null) return null
        if (uri.scheme != "omnimonitor" || uri.host != "sync") return null
        return uri.getQueryParameter("t")?.trim()?.takeIf { it.isNotEmpty() && it.length <= 4096 }
    }

    fun shareTokenLink(context: Context, title: String, token: String) {
        val link = buildSyncLink(token)
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, title)
            putExtra(Intent.EXTRA_TEXT, "$title\nTap link in OmniMonitor:\n$link")
        }
        val chooser = Intent.createChooser(shareIntent, title).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(chooser) }
    }
}
