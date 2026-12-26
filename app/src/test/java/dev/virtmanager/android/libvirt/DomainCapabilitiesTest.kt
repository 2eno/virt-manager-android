package dev.virtmanager.android.libvirt

import dev.virtmanager.android.libvirt.config.DomainCapabilities
import org.junit.Assert.*
import org.junit.Test

class DomainCapabilitiesTest {

    private val sampleXml = """
<domainCapabilities>
  <os>
    <enum name="firmware">
      <value>efi</value>
      <value>bios</value>
    </enum>
  </os>
  <devices>
    <controller supported="yes">
      <enum name="type">
        <value>usb</value>
        <value>sata</value>
      </enum>
    </controller>
    <disk supported="yes">
      <enum name="bus">
        <value>virtio</value>
        <value>sata</value>
      </enum>
    </disk>
  </devices>
</domainCapabilities>
""".trimIndent()

    @Test fun parseFindsEnums() {
        val cap = DomainCapabilities.parse(sampleXml)
        assertEquals(listOf("usb", "sata"), cap.values("controller", "type"))
        assertEquals(listOf("virtio", "sata"), cap.values("disk", "bus"))
    }

    @Test fun parseDetectsEfi() {
        val cap = DomainCapabilities.parse(sampleXml)
        assertTrue(cap.firmwareEfi!!)
    }

    @Test fun parseEmptyXmlReturnsUnknown() {
        val cap = DomainCapabilities.parse("<not-a-domcapabilities/>")
        // Should fall back to UNKNOWN because no <devices> or <os> found
        assertNull(cap.firmwareEfi)
        assertNull(cap.values("controller", "type"))
    }

    @Test fun parseMalformedXmlReturnsUnknown() {
        val cap = DomainCapabilities.parse("not xml at all")
        assertSame(DomainCapabilities.UNKNOWN, cap)
    }

    @Test fun parseEmptyStringReturnsUnknown() {
        val cap = DomainCapabilities.parse("")
        assertSame(DomainCapabilities.UNKNOWN, cap)
    }

    @Test fun valuesReturnsNullForUnknownKey() {
        val cap = DomainCapabilities.parse(sampleXml)
        assertNull(cap.values("nonexistent", "thing"))
    }

    @Test fun filterKeepsSupported() {
        val cap = DomainCapabilities.parse(sampleXml)
        val result = cap.filter(listOf("virtio", "sata", "usb"), "disk", "bus")
        assertEquals(setOf("virtio", "sata"), result.toSet())
    }

    @Test fun filterReturnsKnownWhenKeyMissing() {
        val cap = DomainCapabilities.parse(sampleXml)
        val result = cap.filter(listOf("a", "b"), "nonexistent", "x")
        assertEquals(listOf("a", "b"), result)
    }

    @Test fun filterKeepsKeepValue() {
        val cap = DomainCapabilities.parse(sampleXml)
        val result = cap.filter(listOf("virtio", "scsi"), "disk", "bus", keep = "scsi")
        assertEquals(setOf("virtio", "scsi"), result.toSet())
    }

    @Test fun UNKNOWN_keepsEverything() {
        val result = DomainCapabilities.UNKNOWN.filter(listOf("a", "b"), "x", "y")
        assertEquals(listOf("a", "b"), result)
    }

    @Test fun parseNoFirmwareEnum() {
        val xml = """
<domaincapabilities>
  <devices>
    <controller supported="yes">
      <enum name="type">
        <value>usb</value>
      </enum>
    </controller>
  </devices>
</domaincapabilities>
""".trimIndent()
        val cap = DomainCapabilities.parse(xml)
        assertNull(cap.firmwareEfi)
    }
}
