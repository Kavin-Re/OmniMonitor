package com.omnimonitor.app.feature.lockout

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.File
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
        val isCustom = uri.scheme == "omnimonitor" && uri.host == "sync"
        val isHttps = uri.scheme == "https" && uri.host == "omniguard.app" && uri.path?.startsWith("/sync") == true
        if (!isCustom && !isHttps) return null
        return uri.getQueryParameter("t")?.trim()?.takeIf { it.isNotEmpty() && it.length <= 4096 }
    }

    fun shareTokenLink(context: Context, title: String, token: String) {
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, title)
            putExtra(Intent.EXTRA_TEXT, "$title\nOpen this link on the phone with OmniGuard:\n${buildSyncLink(token)}")
        }
        openChooser(context, title, shareIntent)
    }

    /** Saves [csv] in `exports/`, the only folder other apps can be given access to, and shares it as a file. */
    fun shareCsv(context: Context, title: String, fileName: String, csv: String): File {
        val file = File(context.filesDir, "exports/$fileName").apply {
            parentFile?.mkdirs()
            writeText(csv)
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/csv"
            putExtra(Intent.EXTRA_SUBJECT, title)
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri(title, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        openChooser(context, title, shareIntent)
        return file
    }

    private fun openChooser(context: Context, title: String, intent: Intent) {
        val chooser = Intent.createChooser(intent, title).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(chooser) }
    }
}
