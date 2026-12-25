package dev.virtmanager.android.libvirt.config

import org.junit.Assert.*
import org.junit.Test
import org.w3c.dom.Document
import org.xml.sax.SAXParseException

class DomTest {

    private fun doc(): Document = Dom.parse("<domain/>")

    @Test fun parseAndSerializeRoundTrip() {
        val xml = "<domain type='kvm'><name>vm</name></domain>"
        val doc = Dom.parse(xml)
        val out = Dom.serialize(doc)
        assertTrue(out.contains("<domain type=\"kvm\">"))
        assertTrue(out.contains("<name>vm</name>"))
    }

    @Test fun parseMalformedXmlThrows() {
        assertThrows(Exception::class.java) { Dom.parse("<domain><name>x</domain>") }
        assertThrows(Exception::class.java) { Dom.parse("") }
    }

    /** The JVM's parser honours disallow-doctype-decl; for Android's see [DomAndroidParserTest]. */
    @Test fun parseRejectsDoctype() {
        // Well-formed and without external references, so only the DOCTYPE itself can be the cause.
        val e = assertThrows(SAXParseException::class.java) { Dom.parse("<!DOCTYPE root><root/>") }
        assertTrue(e.message, e.message!!.contains("DOCTYPE"))
    }

    @Test fun serializeOmitsDeclaration() {
        val doc = Dom.parse("<a/>")
        val out = Dom.serialize(doc)
        assertFalse(out.startsWith("<?xml"))
    }

    @Test fun importSnippet() {
        val doc = Dom.parse("<domain/>")
        val el = Dom.importSnippet(doc, "<disk type='file'><source file='/x'/></disk>")
        assertEquals("disk", el.tagName)
        assertSame(doc, el.ownerDocument)
        assertNull(el.parentNode)
    }

    @Test fun children_filterByTag() {
        val root = Dom.parse("<r><a/><b/><a/></r>").documentElement
        assertEquals(2, root.children("a").size)
        assertEquals(0, root.children("c").size)
    }

    @Test fun child_firstOrNull() {
        val root = Dom.parse("<r><a>1</a><a>2</a></r>").documentElement
        assertEquals("1", root.child("a")?.text())
        assertNull(root.child("z"))
    }

    @Test fun ensure_createsMissing() {
        val root = Dom.parse("<r/>").documentElement
        val child = root.ensure("a")
        assertEquals("a", child.tagName)
        assertNull(root.child("a")?.text())
        child.setText("hi")
        assertEquals("hi", root.child("a")?.text())
    }

    @Test fun attr() {
        val root = Dom.parse("<r k='v'/>").documentElement
        assertEquals("v", root.attr("k"))
        assertNull(root.attr("missing"))
    }

    @Test fun setAttr_removesWhenNull() {
        val root = Dom.parse("<r k='v'/>").documentElement
        root.setAttr("k", null)
        assertNull(root.attr("k"))
        root.setAttr("k", "")
        assertNull(root.attr("k"))
        root.setAttr("k", "v2")
        assertEquals("v2", root.getAttribute("k"))
    }

    @Test fun text_and_setText() {
        val el = Dom.parse("<a>  hello  </a>").documentElement
        assertEquals("hello", el.text())
        el.setText("world")
        assertEquals("world", el.text())
    }

    @Test fun removeChildren() {
        val root = Dom.parse("<r><a>1</a><a>2</a><b>3</b></r>").documentElement
        root.removeChildren("a")
        assertEquals(0, root.children("a").size)
        assertEquals(1, root.children("b").size)
    }

    @Test fun setChildText_createsOrUpdates() {
        val root = Dom.parse("<r/>").documentElement
        root.setChildText("a", "hello")
        assertEquals("hello", root.child("a")?.text())
        root.setChildText("a", "world")
        assertEquals("world", root.child("a")?.text())
    }

    @Test fun setChildText_removesWhenBlank() {
        val root = Dom.parse("<r><a>hi</a></r>").documentElement
        root.setChildText("a", null)
        assertNull(root.child("a"))
        root.setChildText("a", "  ")
        assertNull(root.child("a"))
    }

    @Test fun importSnippet_intoExistingDoc() {
        val doc = Dom.parse("<domain/>")
        val el = Dom.importSnippet(doc, "<disk type='file'><source file='/x'/></disk>")
        assertEquals("disk", el.tagName)
        assertEquals("file", el.getAttribute("type"))
    }
}
