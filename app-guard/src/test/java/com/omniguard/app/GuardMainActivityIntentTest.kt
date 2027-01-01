package com.omniguard.app

import android.content.Intent
import android.net.Uri
import android.os.Parcel
import android.os.Parcelable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Any app may open the main screen, also with extras that cannot be unpacked here. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31, 34], application = android.app.Application::class)
class GuardMainActivityIntentTest {
    /** Written by another app, whose classes this one does not have. */
    private class Foreign : Parcelable {
        override fun describeContents() = 0
        override fun writeToParcel(dest: Parcel, flags: Int) = dest.writeInt(1)
    }

    private fun received(intent: Intent): Intent {
        val parcel = Parcel.obtain()
        intent.writeToParcel(parcel, 0)
        parcel.setDataPosition(0)
        return Intent.CREATOR.createFromParcel(parcel)
    }

    @Test
    fun aForeignExtraIsDroppedWithoutACrash() {
        val hostile = received(Intent(Intent.ACTION_MAIN).putExtra("x", Foreign()).putExtra(GuardMainActivity.EXTRA_NAVIGATE_TO, "rules"))
        val safe = GuardMainActivity.withoutForeignExtras(hostile)
        assertEquals(Intent.ACTION_MAIN, safe.action)
        assertNull(safe.getStringExtra("x"))
    }

    @Test
    fun whatTheScreenKnowsIsKept() {
        val link = Intent(Intent.ACTION_VIEW, Uri.parse("omniguard://pair?t=1"))
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP).putExtra(GuardMainActivity.EXTRA_NAVIGATE_TO, "usage").putExtra("other", 1)
        val safe = GuardMainActivity.withoutForeignExtras(received(link))
        assertEquals(Intent.ACTION_VIEW, safe.action)
        assertEquals("omniguard://pair?t=1", safe.dataString)
        assertEquals("usage", safe.getStringExtra(GuardMainActivity.EXTRA_NAVIGATE_TO))
        assertEquals(Intent.FLAG_ACTIVITY_CLEAR_TOP, safe.flags)
        assertEquals(setOf(GuardMainActivity.EXTRA_NAVIGATE_TO), safe.extras!!.keySet())
        assertNull(GuardMainActivity.withoutForeignExtras(null).action)
    }
}
