package dev.virtmanager.android.libvirt.config

import org.junit.Assert.*
import org.junit.Test

class HostInventoryTest {

    private val usbXml = """
<nodedev>
  <name>usb_1_2</name>
  <capability type="usb_device">
    <product id="0x04f2">Chicony</product>
    <vendor id="0x04f2">Chicony Electronics Co., Ltd</vendor>
    <bus>1</bus>
    <device>2</device>
  </capability>
</nodedev>
""".trimIndent()

    private val pciXml = """
<nodedev>
  <name>pci_0000_01_00_0</name>
  <capability type="pci">
    <class>0x030000</class>
    <domain>0</domain>
    <bus>1</bus>
    <slot>0</slot>
    <function>0</function>
    <product id="0x1002">Radeon</product>
    <vendor id="0x1002">Advanced Micro Devices, Inc. [AMD/ATI]</vendor>
    <iommuGroup number="5">
      <address domain="0x0000" bus="0x01" slot="0x00" function="0x0"/>
      <address domain="0x0000" bus="0x01" slot="0x00" function="0x1"/>
    </iommuGroup>
  </capability>
</nodedev>
""".trimIndent()

    @Test fun parseNodedev_usb() {
        val dev = HostInventory.parseNodedev(usbXml)!!
        assertEquals("usb", dev.type)
        assertEquals("usb_1_2", dev.name)
        assertEquals("001:002", dev.address)
        assertEquals("0x04f2", dev.vendorId)
        assertEquals("Chicony", dev.productName)
        assertEquals("Chicony Electronics Co., Ltd", dev.vendorName)
        assertEquals("usb", dev.settings.type)
    }

    @Test fun parseNodedev_pci() {
        val dev = HostInventory.parseNodedev(pciXml)!!
        assertEquals("pci", dev.type)
        assertEquals("0000:01:00.0", dev.address)
        assertEquals("VGA compatible controller", dev.className)
        assertEquals(listOf("0000:01:00.1"), dev.groupMembers)
        assertEquals(5, dev.iommuGroup)
        assertEquals("pci", dev.settings.type)
        assertEquals("0000:01:00.0", dev.settings.pciAddress)
    }

    @Test fun parseNodedev_unknownCapabilityReturnsNull() {
        val xml = """
<nodedev><name>foo</name><capability type="host_bridge"/></nodedev>
"""
        assertNull(HostInventory.parseNodedev(xml))
    }

    @Test fun parseNodedev_malformedReturnsNull() {
        assertNull(HostInventory.parseNodedev("not xml"))
        assertNull(HostInventory.parseNodedev("<nodedev/>"))
    }

    @Test fun placeholder() {
        val dev = HostInventory.placeholder("pci", "pci_0000_02_00_0")
        assertEquals("pci", dev.type)
        assertEquals("0000:02:00.0", dev.address)
        assertEquals("details unavailable", dev.productName)
        assertEquals("pci", dev.settings.type)
        assertEquals("0000:02:00.0", dev.settings.pciAddress)
    }

    @Test fun placeholder_nonPci() {
        val dev = HostInventory.placeholder("usb", "some-usb-device")
        assertEquals("usb", dev.type)
        assertEquals("some-usb-device", dev.address)
    }

    @Test fun pciAddress() {
        assertEquals("0000:00:1f.0", HostInventory.pciAddress(0, 0, 0x1f, 0))
        assertEquals("0000:01:00.2", HostInventory.pciAddress(0, 1, 0, 2))
    }

    private val sysfsOut = """
0000:00:1f.2 0x8086 0x1234 0x010601 ahci 3 00000000
0000:01:00.0 0x10de 0x2182 0x030000 - - ffffffff
__VMA_LSPCI__
0000:00:1f.2 "SATA controller [0106]" "Intel Corporation [8086]" "Device 1234 [1234]" -p01 "" ""
0000:01:00.0 "VGA compatible controller [0300]" "NVIDIA Corporation [10de]" "TU116 [GeForce GTX 1660] [2182]" -ra1 "" ""
""".trimIndent()

    @Test fun parseSysfsPci() {
        val devs = HostInventory.parseSysfsPci(sysfsOut)
        assertEquals(2, devs.size)
        assertEquals("SATA controller", devs[0].className)
        assertEquals("0000:00:1f.2", devs[0].address)
        assertEquals("pci_0000_00_1f_2", devs[0].name)
        assertEquals("ahci", devs[0].driver)
        assertEquals(3, devs[0].iommuGroup)
        assertTrue(devs[0].responding)
        assertEquals("Intel Corporation", devs[0].vendorName)
        assertNull(devs[0].productName) // "Device 1234" is a placeholder name
        assertEquals("VGA compatible controller", devs[1].className)
        assertNull(devs[1].driver)
        assertFalse(devs[1].responding)
        assertEquals("NVIDIA Corporation", devs[1].vendorName)
        assertEquals("TU116 [GeForce GTX 1660]", devs[1].productName)
    }

    @Test fun parseSysfsPci_empty() {
        assertTrue(HostInventory.parseSysfsPci("").isEmpty())
    }

    @Test fun parseSysfsPci_ignoresGarbage() {
        val out = "not a pci address at all\n0000:00:1f.0 0x8086 0x1234 0x010601 - - 00000000\nshort 0x1\n"
        val devs = HostInventory.parseSysfsPci(out)
        assertEquals(1, devs.size)
        assertEquals("0000:00:1f.0", devs[0].address)
    }

    @Test fun parseLspci() {
        val names = HostInventory.parseLspci(sysfsOut.substringAfter("__VMA_LSPCI__"))
        assertEquals(2, names.size)
        assertEquals("NVIDIA Corporation", names["0000:01:00.0"]?.first)
        assertEquals("TU116 [GeForce GTX 1660]", names["0000:01:00.0"]?.second)
    }

    @Test fun parseLspci_ignoresMalformed() {
        val names = HostInventory.parseLspci("garbage line\n\n0000:00:00.0 \"Host bridge\"\n")
        assertEquals(1, names.size)
        assertNull(names["0000:00:00.0"]?.first)
        assertTrue(HostInventory.parseLspci("").isEmpty())
    }

    @Test fun mergePci() {
        val libvirt = listOf(HostInventory.parseNodedev(pciXml)!!)
        val sysfs = HostInventory.parseSysfsPci(sysfsOut)
        val merged = HostInventory.mergePci(libvirt, sysfs)
        assertEquals(2, merged.size)
        // libvirt device kept, but "not responding" comes from sysfs
        val vga = merged.single { it.address == "0000:01:00.0" }
        assertTrue(vga.inLibvirt)
        assertFalse(vga.responding)
        assertEquals("Radeon", vga.productName)
        // sysfs-only device is added with inLibvirt=false
        assertFalse(merged.single { it.address == "0000:00:1f.2" }.inLibvirt)
    }

    @Test fun mergePci_placeholderTakesSysfsDetails() {
        val ph = HostInventory.placeholder("pci", "pci_0000_00_1f_2")
        val merged = HostInventory.mergePci(listOf(ph), HostInventory.parseSysfsPci(sysfsOut))
        val d = merged.single { it.address == "0000:00:1f.2" }
        assertEquals("0x8086", d.vendorId)
        assertEquals("pci_0000_00_1f_2", d.name)
    }

    @Test fun pciClassName() {
        assertEquals("SATA controller", HostInventory.pciClassName("0x010601"))
        assertEquals("SCSI storage controller", HostInventory.pciClassName("0x010000"))
        assertEquals("VGA compatible controller", HostInventory.pciClassName("0x030000"))
        assertEquals("USB controller", HostInventory.pciClassName("0x0c0300"))
        assertEquals("PCI bridge", HostInventory.pciClassName("0x060400"))
        assertNull(HostInventory.pciClassName("garbage"))
        assertNull(HostInventory.pciClassName("0x7f0000"))
    }

    @Test fun parseOsinfoQuery() {
        val out = """
Short ID                        | Name                  | ID
fedora38                        | Fedora Linux 38       | http://fedoraproject.org/fedora/38
debian12                        | Debian 12             | http://debian.org/debian/12
""".trimIndent()
        val variants = HostInventory.parseOsinfoQuery(out)
        assertEquals(2, variants.size)
        assertEquals("fedora38", variants[0].shortId)
        assertEquals("Fedora Linux 38", variants[0].name)
    }

    @Test fun parseOsinfoQuery_ignoresHeadersAndDuds() {
        val out = """
Short ID | Name | ID
 |  |  |bad
debian12 | Debian 12 | http://debian.org/debian/12
""".trimIndent()
        val variants = HostInventory.parseOsinfoQuery(out)
        assertEquals(1, variants.size)
        assertEquals("debian12", variants[0].shortId)
    }

    @Test fun fallbackOs_isPopulated() {
        assertEquals(23, HostInventory.fallbackOs.size)
        assertTrue(HostInventory.fallbackOs.any { it.shortId == "debian12" })
        assertTrue(HostInventory.fallbackOs.any { it.shortId == "win11" })
    }

    @Test fun description_pci() {
        val dev = HostInventory.parseNodedev(pciXml)!!
        assertTrue(dev.description.contains("0000:01:00.0"))
        assertTrue(dev.description.contains("VGA compatible controller"))
    }

    @Test fun isBridge() {
        val bridgeXml = """
<nodedev><name>pci_0000_00_1c_0</name><capability type="pci">
<class>0x060400</class><domain>0</domain><bus>0</bus><slot>28</slot><function>0</function></capability></nodedev>
"""
        assertTrue(HostInventory.parseNodedev(bridgeXml)!!.isBridge)
        assertFalse(HostInventory.parseNodedev(pciXml)!!.isBridge)
    }
}
