package com.ivarna.akassh.core.utils

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/** Only the terminal preferences may leave the device: never the vault, known hosts or lock settings. */
class BackupRulesContractTest {

    private val allowed = listOf("""<include domain="sharedpref" path="akassh_terminal_prefs.xml"/>""")

    // Unit tests run in the module directory.
    private fun rules(name: String) = File("src/main/res/xml/$name").readText()

    private fun includes(xml: String) = Regex("<include [^>]*>").findAll(xml).map { it.value }.toList()

    private fun section(xml: String, tag: String) =
        xml.substringAfter("<$tag>", "").substringBefore("</$tag>", "")

    @Test
    fun fullBackup_includesOnlyTerminalPreferences() {
        assertEquals(allowed, includes(rules("backup_rules.xml")))
    }

    @Test
    fun dataExtraction_includesOnlyTerminalPreferences_inBothSections() {
        val xml = rules("data_extraction_rules.xml")
        // An absent or empty section would back everything up.
        assertEquals(allowed, includes(section(xml, "cloud-backup")))
        assertEquals(allowed, includes(section(xml, "device-transfer")))
    }
}
