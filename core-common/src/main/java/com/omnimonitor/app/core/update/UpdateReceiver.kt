package com.omnimonitor.app.core.update

import android.app.ActivityManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.IntentCompat
import com.omnimonitor.app.core.notifications.NotificationAccess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Handles PackageInstaller callbacks for updates of this app.
 *
 * - STATUS_PENDING_USER_ACTION: opens the 1-tap system install dialog when the user asked for the update and is still
 *   in the app, and posts a notification otherwise.
 * - STATUS_SUCCESS: cleans staged files (each app does the same on MY_PACKAGE_REPLACED).
 * - STATUS_FAILURE*: shows the reason in App Updates.
 */
abstract class UpdateReceiver : BroadcastReceiver() {
    protected abstract val updater: ReleaseUpdater

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_INSTALL_STATUS) return
        val sessionId = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
        if (!updater.isCurrentSession(context, sessionId)) return
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()

        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm = systemConfirmIntent(
                    context, IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java)
                )
                if (confirm == null) {
                    onFailure(context, status, "Android's install dialog was not found")
                } else {
                    askUser(context, confirm, intent.getBooleanExtra(EXTRA_USER_INITIATED, false))
                }
            }
            PackageInstaller.STATUS_SUCCESS -> updater.onPackageReplaced(context)
            else -> onFailure(context, status, message, verificationFailure(intent, status, message))
        }
    }

    private fun askUser(context: Context, confirm: Intent, userInitiated: Boolean) {
        updater.setProgress(ReleaseUpdater.Progress.WAITING_FOR_USER)
        // From the background, Android drops an activity start without an exception. So ask first, not afterwards.
        val shown = userInitiated && isInForeground() && runCatching {
            updater.config.beforeConfirm(context)
            context.startActivity(confirm)
        }.isSuccess
        if (!shown && !updater.notifier.postReadyToInstall(context, confirm)) {
            updater.recordError(
                context, "The update is ready, but notifications are off. Tap Download & Install to continue."
            )
        }
    }

    private fun onFailure(context: Context, status: Int, message: String, verification: VerificationFailure? = null) {
        updater.setProgress(ReleaseUpdater.Progress.IDLE)
        updater.notifier.cancel(context)
        if (verification == VerificationFailure.REFUSED) {
            updater.rememberVerificationRefusal(context)?.let { updater.notifier.postRefusedByVerification(context, it, updater.verificationRefused) }
        } else {
            val unfinished = "Android could not check the developer of this update. It needs the internet for that. ${updater.config.appName} tries again later."
            updater.recordError(context, if (verification == VerificationFailure.UNFINISHED) unfinished else reasonOf(status, message))
        }
        // After "Cancel" the file is still good, and the next try does not have to download it again.
        if (status != PackageInstaller.STATUS_FAILURE_ABORTED && verification == null) updater.deleteStagedFiles(context)
        if (status in PERMANENT_FAILURES) updater.stopOfferingInBackground(context)
        val app = context.applicationContext
        // Null when the receiver is not called by a broadcast.
        val pending: PendingResult? = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                runCatching { updater.config.onInstallFailed(app, "Install failed ($status): $message".take(180)) }
            } finally {
                pending?.finish()
            }
        }
    }

    /** The install failed at Android's check of who made the app. */
    enum class VerificationFailure {
        REFUSED,

        /** Android could not ask Google, so the next try may work. */
        UNFINISHED
    }

    companion object {
        const val ACTION_INSTALL_STATUS = "com.omnimonitor.app.action.UPDATE_INSTALL_STATUS"
        const val EXTRA_USER_INITIATED = "extra_user_initiated"

        private val PERMANENT_FAILURES = setOf(
            PackageInstaller.STATUS_FAILURE_BLOCKED,
            PackageInstaller.STATUS_FAILURE_INVALID,
            PackageInstaller.STATUS_FAILURE_CONFLICT,
            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE
        )

        // PackageInstaller.EXTRA_DEVELOPER_VERIFICATION_FAILURE_REASON and its values, public since API 36.1.
        const val EXTRA_VERIFICATION_REASON = "android.content.pm.extra.DEVELOPER_VERIFICATION_FAILURE_REASON"
        const val VERIFICATION_NO_NETWORK = 1
        const val VERIFICATION_DEVELOPER_BLOCKED = 2

        /**
         * Android reports it as "aborted", the same status as Cancel, so the status alone is not enough. Versions
         * without the reason only name the old verification error in the message.
         */
        fun verificationFailure(intent: Intent, status: Int, message: String): VerificationFailure? = when {
            status == PackageInstaller.STATUS_PENDING_USER_ACTION || status == PackageInstaller.STATUS_SUCCESS -> null
            intent.hasExtra(EXTRA_VERIFICATION_REASON) ->
                if (intent.getIntExtra(EXTRA_VERIFICATION_REASON, 0) == VERIFICATION_DEVELOPER_BLOCKED) {
                    VerificationFailure.REFUSED
                } else {
                    VerificationFailure.UNFINISHED
                }
            "INSTALL_FAILED_VERIFICATION_FAILURE" in message -> VerificationFailure.REFUSED
            else -> null
        }

        /** Only an activity on top counts. The monitor service alone does not allow opening a dialog. */
        var isInForeground: () -> Boolean = {
            val state = ActivityManager.RunningAppProcessInfo().also(ActivityManager::getMyMemoryState)
            state.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
        }

        fun reasonOf(status: Int, message: String): String = when (status) {
            PackageInstaller.STATUS_FAILURE_ABORTED -> "The update was not confirmed."
            PackageInstaller.STATUS_FAILURE_BLOCKED -> "This phone blocked the update."
            PackageInstaller.STATUS_FAILURE_CONFLICT -> "The update does not match the installed app."
            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "The update does not support this phone."
            PackageInstaller.STATUS_FAILURE_INVALID -> "Android found the update file invalid."
            PackageInstaller.STATUS_FAILURE_STORAGE -> "There is not enough free storage for the update."
            else -> "The update could not be installed. $message".trim()
        }

        /**
         * The dialog must belong to a system app other than us, and it gets no access to our files. The receiver is
         * not exported, so this is a second line of defence.
         */
        fun systemConfirmIntent(context: Context, received: Intent?): Intent? {
            val confirm = Intent(received ?: return null)
            confirm.selector = null
            confirm.clipData = null
            confirm.flags = Intent.FLAG_ACTIVITY_NEW_TASK
            val pm = context.packageManager
            val target = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.resolveActivity(confirm, PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()))
            } else {
                @Suppress("DEPRECATION")
                pm.resolveActivity(confirm, PackageManager.MATCH_DEFAULT_ONLY)
            }?.activityInfo ?: return null
            val isSystem = target.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM != 0
            if (!isSystem || target.packageName == context.packageName) return null
            if (confirm.component == null && confirm.`package` == null) confirm.setPackage(target.packageName)
            return confirm
        }
    }
}
