package dev.virtmanager.android.libvirt

import org.junit.Assert.*
import org.junit.Test

class NewVmSpecTest {

    @Test fun defaults() {
        val spec = NewVmSpec(name = "vm", memoryMiB = 512, vcpus = 1, network = NetworkSource.None)
        assertEquals("x86_64", spec.arch)
        assertEquals(Firmware.BIOS, spec.firmware)
        assertEquals("qcow2", spec.diskFormat)
        assertEquals(OsFamily.LINUX, spec.osFamily)
        assertEquals("kvm", spec.virtType)
        assertFalse(spec.setupPending)
        assertFalse(spec.tpm)
        assertNotNull(spec.uuid)
        assertNull(spec.installMediaPath)
        assertNull(spec.diskPath)
    }

    @Test fun copyChangesOneField() {
        val a = NewVmSpec(name = "vm", memoryMiB = 512, vcpus = 1, network = NetworkSource.None)
        val b = a.copy(memoryMiB = 1024, firmware = Firmware.UEFI, tpm = true, name = "vm2")
        assertEquals("vm2", b.name)
        assertEquals(1024L, b.memoryMiB)
        assertEquals(Firmware.UEFI, b.firmware)
        assertTrue(b.tpm)
        assertEquals(a.uuid, b.uuid) // a copy keeps the uuid
        assertEquals(a.arch, b.arch) // untouched fields preserved
    }

    @Test fun equalsAndHashCode() {
        val a = NewVmSpec(name = "vm", memoryMiB = 512, vcpus = 1, network = NetworkSource.None)
        val b = a.copy(memoryMiB = 512)
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
        val c = NewVmSpec(name = "vm", memoryMiB = 1024, vcpus = 1, network = NetworkSource.None)
        assertNotEquals(a, c)
    }

    @Test fun isValidName_valid() {
        assertTrue(DomainXmlBuilder.isValidName("web-01.prod_2"))
        assertTrue(DomainXmlBuilder.isValidName("a"))
        assertTrue(DomainXmlBuilder.isValidName("A.B-C_d"))
    }

    @Test fun isValidName_invalid() {
        assertFalse(DomainXmlBuilder.isValidName(""))
        assertFalse(DomainXmlBuilder.isValidName("  "))
        assertFalse(DomainXmlBuilder.isValidName("bad name"))
        assertFalse(DomainXmlBuilder.isValidName("-leading"))
        assertFalse(DomainXmlBuilder.isValidName("a'b"))
    }

    @Test fun buildProducesXml() {
        val spec = NewVmSpec(
            name = "test-vm",
            memoryMiB = 2048,
            vcpus = 2,
            firmware = Firmware.UEFI,
            installMediaPath = "/isos/boot.iso",
            diskPath = "/images/disk.qcow2",
            network = NetworkSource.Virtual("default"),
        )
        val xml = DomainXmlBuilder.build(spec)
        assertTrue(xml.contains("<domain"))
        assertTrue(xml.contains("<name>test-vm</name>"))
        assertTrue(xml.contains("<memory unit='MiB'>2048</memory>"))
        assertTrue(xml.contains("<vcpu placement='static'>2</vcpu>"))
        assertTrue(xml.contains("<type arch='x86_64' machine='q35'>hvm</type>"))
    }

    @Test fun build_escapesXmlSpecialChars() {
        val spec = NewVmSpec(
            name = "vm", memoryMiB = 512, vcpus = 1,
            installMediaPath = "/path/with & < > \" ' .iso",
            diskPath = "/disk & co.qcow2",
            network = NetworkSource.None,
        )
        val xml = DomainXmlBuilder.build(spec)
        assertTrue(xml.contains("&amp;"))
        assertTrue(xml.contains("&lt;"))
        assertTrue(xml.contains("&gt;"))
        assertTrue(xml.contains("&quot;"))
        assertTrue(xml.contains("&apos;"))
    }

    @Test fun arm64ForcesUefiAndVirt() {
        val xml = DomainXmlBuilder.build(
            NewVmSpec("arm", 1024, 1, arch = "aarch64", network = NetworkSource.None),
        )
        assertTrue(xml.contains("machine='virt'"))
        assertTrue(xml.contains("firmware='efi'"))
    }
}
