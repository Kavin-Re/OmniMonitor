package com.omnimonitor.app.core

import android.content.Context
import android.content.pm.PackageManager

/** OmniGuard, as seen by the other apps of this project. */
object FamilyApps {
    private const val GUARD_PREFIX = "com.omniguard."

    /** The name alone proves nothing, so the app must also carry the same signing key as this one. */
    fun isOurs(context: Context, pkg: String): Boolean = pkg.startsWith(GUARD_PREFIX) &&
        context.packageManager.checkSignatures(context.packageName, pkg) == PackageManager.SIGNATURE_MATCH
}
