package com.omniguard.app

import android.content.Context
import android.content.res.XmlResourceParser
import androidx.core.content.FileProvider
import androidx.test.core.app.ApplicationProvider
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import com.omnimonitor.app.feature.lockout.GuardStateRule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.xmlpull.v1.XmlPullParser

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class GuardPackagingTest {
    @get:Rule val state = GuardStateRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun lockDataStaysOutOfBackupsAndTransfers() {
        val android = "http://schemas.android.com/apk/res/android"
        val manifest = context.assets.openXmlResourceParser("AndroidManifest.xml")
        while (manifest.next() != XmlPullParser.START_TAG || manifest.name != "application") Unit
        assertEquals(R.xml.data_extraction_rules, manifest.getAttributeResourceValue(android, "dataExtractionRules", 0))

        val excluded = mutableMapOf<String, Set<String>>()
        val rules: XmlResourceParser = context.resources.getXml(R.xml.data_extraction_rules)
        var section = ""
        while (rules.next() != XmlPullParser.END_DOCUMENT) {
            if (rules.eventType != XmlPullParser.START_TAG) continue
            if (rules.name != "exclude") {
                section = rules.name
            } else {
                assertEquals(".", rules.getAttributeValue(null, "path"))
                excluded[section] = excluded[section].orEmpty() + rules.getAttributeValue(null, "domain")
            }
        }
        val all = setOf("database", "sharedpref", "file")
        assertEquals(mapOf("cloud-backup" to all, "device-transfer" to all), excluded)
    }

    @Test
    fun onlyExportsCanBeShared() {
        val authority = "${context.packageName}.fileprovider"
        FileProvider.getUriForFile(context, authority, File(context.filesDir, "exports/digest.csv"))
        for (path in listOf("ota/update.apk", "digest.csv")) {
            assertThrows(IllegalArgumentException::class.java) {
                FileProvider.getUriForFile(context, authority, File(context.filesDir, path))
            }
        }
    }
}
