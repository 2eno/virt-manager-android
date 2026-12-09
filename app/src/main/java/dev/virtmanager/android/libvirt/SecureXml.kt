package dev.virtmanager.android.libvirt

import org.w3c.dom.Document
import org.xml.sax.InputSource
import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Hardened XML parsing for documents that come from remote hosts (XXE protection).
 *
 * The guarantee is a pre-check that rejects any DOCTYPE or ENTITY declaration before the parser
 * sees the input (libvirt/virsh XML never contains one). The factory features are defense in
 * depth only and are applied tolerantly, because Android's built-in parser does not support
 * every Xerces feature URI and would otherwise fail on every document.
 */
object SecureXml {
    private val FEATURES = listOf(
        "http://apache.org/xml/features/disallow-doctype-decl" to true,
        "http://xml.org/sax/features/external-general-entities" to false,
        "http://xml.org/sax/features/external-parameter-entities" to false,
        "http://apache.org/xml/features/nonvalidating/load-external-dtd" to false,
    )

    private val FORBIDDEN = Regex("<!\\s*(DOCTYPE|ENTITY)", RegexOption.IGNORE_CASE)

    /** Applies each hardening feature, ignoring ones the platform parser does not support. */
    internal fun harden(f: DocumentBuilderFactory): DocumentBuilderFactory = f.apply {
        isNamespaceAware = false
        runCatching { isXIncludeAware = false }
        runCatching { isExpandEntityReferences = false }
        for ((name, value) in FEATURES) runCatching { setFeature(name, value) }
    }

    fun newFactory(): DocumentBuilderFactory = harden(DocumentBuilderFactory.newInstance())

    /** @throws SecurityException if [xml] contains a DOCTYPE or ENTITY declaration. */
    internal fun parse(xml: String, factory: DocumentBuilderFactory): Document {
        if (FORBIDDEN.containsMatchIn(xml)) {
            throw SecurityException("XML with DOCTYPE/ENTITY declarations is not accepted")
        }
        return factory.newDocumentBuilder().parse(InputSource(StringReader(xml)))
    }

    fun parse(xml: String): Document = parse(xml, newFactory())
}
