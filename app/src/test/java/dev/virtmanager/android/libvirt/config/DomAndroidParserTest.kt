package dev.virtmanager.android.libvirt.config

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.parsers.ParserConfigurationException

/**
 * Runs [Dom.parse] on Android's own XML parser instead of the JVM's. Android does not know the
 * disallow-doctype-decl feature, so a DOCTYPE is accepted there; what protects against XXE is
 * that entities are not expanded.
 */
@RunWith(RobolectricTestRunner::class)
class DomAndroidParserTest {
    @get:Rule val tmp = TemporaryFolder()

    private val property = "javax.xml.parsers.DocumentBuilderFactory"
    private val androidFactory = "org.apache.harmony.xml.parsers.DocumentBuilderFactoryImpl"
    private var previous: String? = null

    @Before fun useAndroidParser() {
        previous = System.getProperty(property)
        System.setProperty(property, androidFactory)
        assertEquals(androidFactory, DocumentBuilderFactory.newInstance().javaClass.name)
    }

    @After fun restoreParser() {
        previous?.let { System.setProperty(property, it) } ?: System.clearProperty(property)
    }

    @Test fun doctypeFeatureIsUnsupported() {
        assertThrows(ParserConfigurationException::class.java) {
            DocumentBuilderFactory.newInstance()
                .setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        }
        assertEquals("root", Dom.parse("<!DOCTYPE root><root/>").documentElement.tagName)
    }

    @Test fun externalEntityIsNotExpanded() {
        val secret = tmp.newFile("secret.txt").apply { writeText("SECRET") }
        val xml = """<!DOCTYPE r [<!ENTITY x SYSTEM "${secret.toURI()}">]><r>a&x;b</r>"""
        assertEquals("ab", Dom.parse(xml).documentElement.textContent)
    }

    @Test fun internalEntityIsNotExpanded() {
        val xml = """<!DOCTYPE r [<!ENTITY x "EXPANDED">]><r>a&x;b</r>"""
        assertEquals("ab", Dom.parse(xml).documentElement.textContent)
    }

    @Test fun malformedXmlThrows() {
        assertThrows(Exception::class.java) { Dom.parse("<domain><name>x</domain>") }
        assertThrows(Exception::class.java) { Dom.parse("") }
    }
}
