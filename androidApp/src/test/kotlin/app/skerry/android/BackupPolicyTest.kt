package app.skerry.android

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import org.w3c.dom.Element

/** A domain is a separate backup root. Excluding files alone still permits preferences and databases. */
class BackupPolicyTest {
    private val source = listOf(File("src/main"), File("androidApp/src/main"))
        .first { it.resolve("AndroidManifest.xml").isFile }
    private val parser = DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = true
        setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
    }.newDocumentBuilder()

    @Test
    fun cloudAndTransferExcludeEachRootOnBothSidesOfApi31() {
        val manifest = parser.parse(source.resolve("AndroidManifest.xml"))
        val app = manifest.getElementsByTagName("application").item(0) as Element
        fun attribute(name: String) = app.getAttributeNS("http://schemas.android.com/apk/res/android", name)
        fun rules(name: String): Element {
            val value = attribute(name)
            assertEquals("@xml", value.substringBefore('/'))
            return parser.parse(source.resolve("res/${value.drop(1)}.xml")).documentElement
        }
        assertEquals("false", attribute("allowBackup"))
        val legacy = rules("fullBackupContent")
        assertEquals("full-backup-content", legacy.tagName)
        assertExcluded(legacy)
        val modern = rules("dataExtractionRules")
        assertEquals("data-extraction-rules", modern.tagName)
        for (section in listOf("cloud-backup", "device-transfer")) {
            val nodes = modern.getElementsByTagName(section)
            assertEquals(1, nodes.length)
            assertExcluded(nodes.item(0) as Element)
        }
    }

    private fun assertExcluded(section: Element) {
        assertEquals(0, section.getElementsByTagName("include").length)
        val entries = section.getElementsByTagName("exclude")
        val domains = (0 until entries.length).map {
            val rule = entries.item(it) as Element
            assertEquals(".", rule.getAttribute("path"))
            rule.getAttribute("domain")
        }
        val roots = setOf("root", "file", "database", "sharedpref")
        assertEquals(roots + roots.map { "device_$it" } + "external", domains.toSet(), section.tagName)
    }
}
