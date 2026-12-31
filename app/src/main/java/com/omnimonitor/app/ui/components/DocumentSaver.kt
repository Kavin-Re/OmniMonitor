package com.omnimonitor.app.ui.components

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import java.io.OutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class NewDocument(val name: String, val mimeType: String)

private object CreateNamedDocument : ActivityResultContract<NewDocument, Uri?>() {
    override fun createIntent(context: Context, input: NewDocument): Intent =
        Intent(Intent.ACTION_CREATE_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType(input.mimeType)
            .putExtra(Intent.EXTRA_TITLE, input.name)

    override fun parseResult(resultCode: Int, intent: Intent?): Uri? = intent?.data
}

/** Asks where to save a file, then writes it there. */
class DocumentSaver internal constructor(private val start: (NewDocument, suspend (OutputStream) -> Unit) -> Unit) {
    fun save(name: String, mimeType: String, write: suspend (OutputStream) -> Unit) = start(NewDocument(name, mimeType), write)
}

/** [onDone] gets one line for the user. Nothing is reported when the user cancels. */
@Composable
fun rememberDocumentSaver(onDone: (String) -> Unit): DocumentSaver {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val report = rememberUpdatedState(onDone)
    val pending = remember { arrayOfNulls<suspend (OutputStream) -> Unit>(1) }
    val launcher = rememberLauncherForActivityResult(CreateNamedDocument) { uri ->
        val write = pending[0]
        pending[0] = null
        if (uri != null) scope.launch { report.value(writeDocument(context, uri, write)) }
    }
    return remember(launcher) {
        DocumentSaver { document, write ->
            pending[0] = write
            runCatching { launcher.launch(document) }.onFailure { report.value("No app on this phone can save files.") }
        }
    }
}

internal suspend fun writeDocument(context: Context, uri: Uri, write: (suspend (OutputStream) -> Unit)?): String =
    withContext(Dispatchers.IO) {
        try {
            // Android may have ended the app while the file picker was open.
            checkNotNull(write) { "please try again" }
            checkNotNull(context.contentResolver.openOutputStream(uri, "wt")) { "the file could not be opened" }.use { write(it) }
            "Saved."
        } catch (e: Exception) {
            // Do not leave an empty or half written file that looks like a good one.
            runCatching { DocumentsContract.deleteDocument(context.contentResolver, uri) }
            "Not saved: ${e.message ?: e.javaClass.simpleName}"
        }
    }
