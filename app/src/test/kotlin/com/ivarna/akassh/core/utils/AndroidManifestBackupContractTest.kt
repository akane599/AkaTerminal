package com.ivarna.akassh.core.utils

import android.content.ComponentName
import android.content.Context
import android.content.pm.ApplicationInfo
import androidx.test.core.app.ApplicationProvider
import com.ivarna.akassh.MainActivity
import com.ivarna.akassh.R
import com.ivarna.akassh.core.runtime.AppRuntime
import com.ivarna.akassh.core.service.ConnectionService
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Verifies that AndroidManifest.xml (both source XML attributes and the merged Robolectric
 * package metadata) enforces the backup/data-extraction rules and component export boundaries.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AndroidManifestBackupContractTest {

    private companion object {
        const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
    }

    @After
    fun tearDown() {
        AppRuntime.resetForTest()
    }

    private fun parseSourceManifest(): org.w3c.dom.Document {
        val manifestFile = listOf(
            File("src/main/AndroidManifest.xml"),
            File("app/src/main/AndroidManifest.xml"),
        ).firstOrNull { it.isFile }
            ?: error("Could not locate app AndroidManifest.xml from ${File("").absolutePath}")
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
        }
        return factory.newDocumentBuilder().parse(manifestFile)
    }

    @Test
    fun sourceManifest_declaresBackupDisabled_explicitRules_andExpectedComponentExports() {
        val doc = parseSourceManifest()

        val application = doc.getElementsByTagName("application").item(0) as Element
        assertEquals("false", application.getAttributeNS(ANDROID_NS, "allowBackup"))
        assertEquals("@xml/backup_rules", application.getAttributeNS(ANDROID_NS, "fullBackupContent"))
        assertEquals(
            "@xml/data_extraction_rules",
            application.getAttributeNS(ANDROID_NS, "dataExtractionRules"),
        )

        val activities = doc.getElementsByTagName("activity")
        var mainActivityElement: Element? = null
        for (i in 0 until activities.length) {
            val el = activities.item(i) as Element
            if (el.getAttributeNS(ANDROID_NS, "name") == ".MainActivity") {
                mainActivityElement = el
            }
        }
        assertNotNull("MainActivity must be declared in AndroidManifest.xml", mainActivityElement)
        assertEquals("true", mainActivityElement!!.getAttributeNS(ANDROID_NS, "exported"))

        val services = doc.getElementsByTagName("service")
        var connectionServiceElement: Element? = null
        for (i in 0 until services.length) {
            val el = services.item(i) as Element
            if (el.getAttributeNS(ANDROID_NS, "name") == ".core.service.ConnectionService") {
                connectionServiceElement = el
            }
        }
        assertNotNull("ConnectionService must be declared in AndroidManifest.xml", connectionServiceElement)
        assertEquals("false", connectionServiceElement!!.getAttributeNS(ANDROID_NS, "exported"))
    }

    @Test
    fun mergedManifest_disablesBackup_resolvesBackupXmlResources_andEnforcesComponentExports() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val pm = context.packageManager

        val appInfo = pm.getApplicationInfo(context.packageName, 0)
        assertEquals(
            "Merged ApplicationInfo must have FLAG_ALLOW_BACKUP cleared",
            0,
            appInfo.flags and ApplicationInfo.FLAG_ALLOW_BACKUP,
        )

        context.resources.getXml(R.xml.backup_rules).use { parser ->
            assertNotNull(parser)
        }
        context.resources.getXml(R.xml.data_extraction_rules).use { parser ->
            assertNotNull(parser)
        }

        val mainActivityInfo = pm.getActivityInfo(ComponentName(context, MainActivity::class.java), 0)
        assertTrue("MainActivity must be exported as launcher entry point", mainActivityInfo.exported)

        val serviceInfo = pm.getServiceInfo(ComponentName(context, ConnectionService::class.java), 0)
        assertFalse("ConnectionService must not be exported", serviceInfo.exported)
    }

    @Test
    fun mainActivityDeclaresEmptyTaskAffinity() {
        // Source manifest must explicitly declare android:taskAffinity="" on MainActivity (SEC-016).
        val doc = parseSourceManifest()
        val activities = doc.getElementsByTagName("activity")
        var mainActivityElement: Element? = null
        for (i in 0 until activities.length) {
            val el = activities.item(i) as Element
            if (el.getAttributeNS(ANDROID_NS, "name") == ".MainActivity") {
                mainActivityElement = el
            }
        }
        assertNotNull("MainActivity must be declared in AndroidManifest.xml", mainActivityElement)
        assertTrue(
            "MainActivity must explicitly declare android:taskAffinity=\"\" to mitigate StrandHogg 1.0",
            mainActivityElement!!.hasAttributeNS(ANDROID_NS, "taskAffinity"),
        )
        assertEquals(
            "MainActivity android:taskAffinity must be empty",
            "",
            mainActivityElement.getAttributeNS(ANDROID_NS, "taskAffinity"),
        )

        // Merged manifest metadata resolved by PackageManager must have empty/null taskAffinity (not packageName).
        val context = ApplicationProvider.getApplicationContext<Context>()
        val mainActivityInfo = context.packageManager.getActivityInfo(
            ComponentName(context, MainActivity::class.java),
            0,
        )
        assertTrue(
            "Merged MainActivity taskAffinity must be null or empty, was '${mainActivityInfo.taskAffinity}'",
            mainActivityInfo.taskAffinity.isNullOrEmpty(),
        )
    }
}
