package dev.virtmanager.android.libvirt

import dev.virtmanager.android.libvirt.config.Dom
import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Test

class SecureXmlTest {
    private val secret = File.createTempFile("xxe", ".txt").apply {
        writeText("TOP-SECRET")
        deleteOnExit()
    }

    private val entityPayload = """<?xml version="1.0"?>
        <!DOCTYPE d [<!ENTITY x SYSTEM "${secret.toURI()}">]>
        <domain><name>&x;</name></domain>"""

    private val parameterEntityPayload = """<?xml version="1.0"?>
        <!DOCTYPE d [<!ENTITY % p SYSTEM "${secret.toURI()}"> %p;]>
        <domain><name>vm</name></domain>"""

    @Test
    fun rejectsDoctypeWithExternalEntity() {
        assertThrows(Exception::class.java) { SecureXml.parse(entityPayload) }
        assertThrows(Exception::class.java) { Dom.parse(entityPayload) }
    }

    @Test
    fun virshParserRejectsDoctype() {
        assertThrows(Exception::class.java) { Parsers.parseVolumeBacking(entityPayload) }
    }

    @Test
    fun rejectsParameterEntityPayload() {
        assertThrows(Exception::class.java) { SecureXml.parse(parameterEntityPayload) }
    }

    @Test
    fun entityContentIsNeverResolved() {
        val leaked = runCatching { Dom.parse(entityPayload).documentElement.textContent }
            .getOrNull().orEmpty()
        assertFalse(leaked.contains("TOP-SECRET"))
    }

    @Test
    fun factoryIsHardened() {
        val f = SecureXml.newFactory()
        assertFalse(f.isXIncludeAware)
        assertFalse(f.isExpandEntityReferences)
        assertNotNull(f.newDocumentBuilder())
    }

    @Test
    fun plainXmlStillParses() {
        val doc = SecureXml.parse("<domain><name>vm</name></domain>")
        assertNotNull(doc.documentElement)
    }

    @Test
    fun rejectsLowercaseDoctype() {
        assertThrows(Exception::class.java) { SecureXml.parse("<!doctype d><d/>") }
    }

    @Test
    fun rejectsDoctypeAfterCommentOrWhitespace() {
        assertThrows(Exception::class.java) { SecureXml.parse("<!-- c -->\n  <!DOCTYPE d><d/>") }
        assertThrows(Exception::class.java) { SecureXml.parse("  \n<!DOCTYPE d><d/>") }
    }

    @Test
    fun rejectsEntityDeclarationOnItsOwn() {
        assertThrows(Exception::class.java) { SecureXml.parse("<d><!ENTITY x \"y\"></d>") }
    }

    @Test
    fun unsupportedFactoryFeaturesDoNotBreakPlainXml() {
        val strict = object : javax.xml.parsers.DocumentBuilderFactory() {
            private val real = javax.xml.parsers.DocumentBuilderFactory.newInstance()
            override fun newDocumentBuilder() = real.newDocumentBuilder()
            override fun setAttribute(name: String?, value: Any?) = real.setAttribute(name, value)
            override fun getAttribute(name: String?): Any? = real.getAttribute(name)
            override fun setFeature(name: String?, value: Boolean) =
                throw javax.xml.parsers.ParserConfigurationException("unsupported: $name")
            override fun getFeature(name: String?): Boolean = real.getFeature(name)
            override fun setXIncludeAware(state: Boolean) = throw UnsupportedOperationException()
        }
        val doc = SecureXml.parse("<domain><name>vm</name></domain>", SecureXml.harden(strict))
        assertNotNull(doc.documentElement)
        assertThrows(Exception::class.java) {
            SecureXml.parse("<!DOCTYPE d><d/>", SecureXml.harden(strict))
        }
    }
}
