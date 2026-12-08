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
}
