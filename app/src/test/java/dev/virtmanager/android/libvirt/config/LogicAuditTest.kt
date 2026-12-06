package dev.virtmanager.android.libvirt.config

import dev.virtmanager.android.libvirt.DomainState
import dev.virtmanager.android.libvirt.Parsers
import dev.virtmanager.android.ui.components.DomainAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Data kept or lost when a form is saved, and states and units the app misread. */
class LogicAuditTest {
    private fun domain(cpu: String = "", extra: String = "", memory: String = "<memory unit='KiB'>1000000</memory><currentMemory unit='KiB'>1000000</currentMemory>") =
        DomainConfig.parse("<domain type='kvm'><name>t</name>$memory<vcpu placement='static'>4</vcpu>$cpu<devices>$extra</devices></domain>")

    @Test fun cpuAttributesSurviveWhenOnlyTheVcpusChange() {
        val cfg = domain("<cpu mode='host-passthrough' check='partial' migratable='off'><topology sockets='1' dies='2' cores='2' threads='1'/></cpu>")
        cfg.setVcpus(2, 4) // what the CPU page now does for a changed current allocation
        val cpu = cfg.root.child("cpu")!!
        assertEquals("partial", cpu.attr("check"))
        assertEquals("off", cpu.attr("migratable"))
        assertEquals("2", cpu.child("topology")!!.attr("dies"))
    }

    @Test fun cpuModelKeepsItsFallback() {
        val cfg = domain("<cpu mode='custom' match='exact'><model fallback='forbid'>Skylake-Client</model></cpu>")
        cfg.cpuModel = "Cascadelake-Server"
        assertEquals("forbid", cfg.root.child("cpu")!!.child("model")!!.attr("fallback"))
        assertEquals("Cascadelake-Server", cfg.cpuModel)
    }

    @Test fun interfaceWithoutModelIsNotGivenOne() {
        val cfg = domain(extra = "<interface type='network'><mac address='52:54:00:00:00:01'/><source network='default'/><address type='pci' slot='0x03'/></interface>")
        val el = cfg.deviceElement(0)!!
        val form = DeviceSettings.read(el) as InterfaceSettings
        form.copy(linkUp = false).apply(el, cfg)
        assertNull(el.child("model"))
        assertNotNull(el.child("address"))
        assertEquals("down", el.child("link")!!.attr("state"))
    }

    @Test fun interfaceModelStillChanges() {
        val cfg = domain(extra = "<interface type='network'><source network='default'/><model type='e1000'/><address type='pci' slot='0x03'/></interface>")
        val el = cfg.deviceElement(0)!!
        (DeviceSettings.read(el) as InterfaceSettings).copy(model = "virtio").apply(el, cfg)
        assertEquals("virtio", el.child("model")!!.attr("type"))
        assertNull(el.child("address"))
    }

    @Test fun terabyteAndPetabyteUnits() {
        assertEquals(1024L * 1024 * 1024, Parsers.toKiB(1, "TiB"))
        assertEquals(1_000_000_000_000L / 1024, Parsers.toKiB(1, "TB"))
        assertEquals(1024L * 1024 * 1024 * 1024, Parsers.toKiB(1, "PiB"))
    }

    @Test fun crashedDomainIsActiveAndOnlyForcedOff() {
        assertTrue(DomainState.CRASHED.isActive)
        assertEquals(DomainAction.FORCE_OFF, DomainAction.primaryFor(DomainState.CRASHED))
        assertEquals(listOf(DomainAction.FORCE_OFF), DomainAction.availableFor(DomainState.CRASHED))
    }
}
