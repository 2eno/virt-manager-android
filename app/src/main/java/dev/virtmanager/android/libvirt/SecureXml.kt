package dev.virtmanager.android.libvirt

import org.w3c.dom.Document
import org.xml.sax.InputSource
import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Hardened XML parsing for documents that come from remote hosts (XXE protection).
 * Setup fails closed: if any hardening feature cannot be applied, the exception propagates
 * and no document is parsed.
 */
object SecureXml {
    private val FEATURES = listOf(
        "http://apache.org/xml/features/disallow-doctype-decl" to true,
        "http://xml.org/sax/features/external-general-entities" to false,
        "http://xml.org/sax/features/external-parameter-entities" to false,
        "http://apache.org/xml/features/nonvalidating/load-external-dtd" to false,
    )

    /** @throws javax.xml.parsers.ParserConfigurationException if hardening cannot be applied. */
    fun newFactory(): DocumentBuilderFactory = DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = false
        isXIncludeAware = false
        isExpandEntityReferences = false
        for ((name, value) in FEATURES) setFeature(name, value)
    }

    fun parse(xml: String): Document =
        newFactory().newDocumentBuilder().parse(InputSource(StringReader(xml)))
}
