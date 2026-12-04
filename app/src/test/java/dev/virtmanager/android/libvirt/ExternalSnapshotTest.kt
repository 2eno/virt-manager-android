package dev.virtmanager.android.libvirt

import dev.virtmanager.android.data.ConnectionManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * EN: The external snapshot that [VirshClient.createSnapshot] falls back to when libvirt refuses
 * an internal one. It must never leave a writable disk out, and it is only taken when the host's
 * libvirt can revert it (`<externalSnapshot/>` in `virsh capabilities`, libvirt 9.9.0 or later).
 *
 * FR : Le snapshot externe sur lequel [VirshClient.createSnapshot] se replie quand libvirt refuse
 * un snapshot interne. Il ne doit jamais laisser de côté un disque inscriptible, et il n'est pris
 * que si la libvirt de l'hôte sait le rétablir (`<externalSnapshot/>` dans `virsh capabilities`,
 * libvirt 9.9.0 ou plus).
 */
class ExternalSnapshotTest {

    /**
     * EN: Answers each command with the first rule whose key it contains, and records the commands.
     * FR : Répond à chaque commande par la première règle dont elle contient la clé, et enregistre
     * les commandes.
     */
    private class FakeHost(vararg rules: Pair<String, ExecResult>) : CommandRunner {
        val rules = rules.toList()
        val commands = mutableListOf<String>()
        override suspend fun run(command: String, stdin: String?): ExecResult {
            commands += command
            return rules.firstOrNull { command.contains(it.first) }?.second ?: ExecResult(1, "", "error: unexpected command")
        }
    }

    private fun ok(out: String = "") = ExecResult(0, out, "")
    private fun err(msg: String) = ExecResult(1, "", "error: $msg\n")

    // EN: libvirt's refusal of an internal snapshot for a running UEFI VM with raw NVRAM.
    // FR : Le refus d'un snapshot interne par libvirt pour une VM UEFI en marche à NVRAM brute.
    private val internalRefused =
        err("Operation not supported: internal snapshots of a VM with pflash based firmware require QCOW2 nvram format")

    /**
     * EN: `virsh capabilities` with one guest of [arch], with or without `<externalSnapshot/>`.
     * FR : `virsh capabilities` avec un invité de [arch], avec ou sans `<externalSnapshot/>`.
     */
    private fun caps(externalSnapshot: Boolean, arch: String = "x86_64") =
        "<capabilities><host><cpu><arch>$arch</arch></cpu></host><guest><os_type>hvm</os_type>" +
            "<arch name='$arch'><wordsize>64</wordsize><domain type='kvm'/></arch><features>" +
            "<acpi default='on' toggle='yes'/><disksnapshot default='on' toggle='no'/>" +
            (if (externalSnapshot) "<externalSnapshot/>" else "") + "</features></guest></capabilities>"

    private fun vm(disks: String) =
        "<domain type='kvm'><name>vm</name><os firmware='efi'><type arch='x86_64'>hvm</type></os><devices>$disks</devices></domain>"

    private val fileDisk = "<disk type='file' device='disk'><source file='/pool/vm.qcow2'/><target dev='vda' bus='virtio'/></disk>"
    private val lvmDisk = "<disk type='block' device='disk'><source dev='/dev/vg0/data'/><target dev='vdb' bus='virtio'/></disk>"

    /**
     * EN: A host where libvirt refuses internal snapshots, accepts external ones and reports the
     * VM [state]; [capabilities] answers `virsh capabilities`.
     * FR : Un hôte où libvirt refuse les snapshots internes, accepte les externes et annonce
     * l'état [state] de la VM ; [capabilities] répond à `virsh capabilities`.
     */
    private fun host(xml: String, state: String = "running", capabilities: ExecResult = ok(caps(externalSnapshot = true))) = FakeHost(
        "capabilities" to capabilities,
        "--memspec" to ok(),
        "--disk-only" to ok(),
        "snapshot-create-as" to internalRefused,
        "dumpxml" to ok(xml),
        "dominfo" to ok("State: $state\n"),
    )

    /**
     * EN: Fails unless the only snapshot command sent was the internal attempt.
     * FR : Échoue sauf si la seule commande de snapshot envoyée était la tentative interne.
     */
    private fun assertNoExternalSnapshotSent(host: FakeHost) {
        val snapshots = host.commands.filter { "snapshot-create-as" in it }
        assertEquals(snapshots.toString(), 1, snapshots.size)
        assertFalse(snapshots.single(), snapshots.single().contains("--diskspec"))
    }

    /**
     * EN: Takes snapshot "s1" of "vm" on [host] and returns the refusal; fails if it is created.
     * FR : Prend le snapshot « s1 » de « vm » sur [host] et renvoie le refus ; échoue s'il est créé.
     */
    private suspend fun refusal(host: FakeHost): VirshClient.SnapshotRefusedException {
        try {
            VirshClient(host, "qemu:///system").createSnapshot("vm", "s1", null)
        } catch (e: VirshClient.SnapshotRefusedException) {
            return e
        }
        throw AssertionError("expected the snapshot to be refused")
    }

    @Test fun fileDisksStillGetAnExternalSnapshotOnceTheHostCanRevertIt() = runBlocking {
        // EN: CD-ROMs, read-only disks and empty floppy drives are left out whatever their type.
        // FR : Les CD-ROM, disques en lecture seule et lecteurs de disquette vides sont exclus quel que soit leur type.
        val xml = vm(
            fileDisk +
                "<disk type='block' device='disk'><source dev='/dev/vg0/ro'/><target dev='vdb' bus='virtio'/><readonly/></disk>" +
                "<disk type='block' device='cdrom'><source dev='/dev/sr0'/><target dev='sda' bus='sata'/></disk>" +
                "<disk type='file' device='floppy'><target dev='fda' bus='fdc'/></disk>",
        )
        val host = host(xml)
        assertEquals(VirshClient.SnapshotKind.EXTERNAL, VirshClient(host, "qemu:///system").createSnapshot("vm", "s1", null))
        val cmd = host.commands.last { "snapshot-create-as" in it }
        assertTrue(cmd, cmd.contains("--memspec file=/pool/vm-s1.mem,snapshot=external"))
        assertTrue(cmd, cmd.contains("--diskspec vda,snapshot=external"))
        for (target in listOf("vdb", "sda", "fda")) assertTrue(cmd, cmd.contains("--diskspec $target,snapshot=no"))
        val checked = host.commands.indexOfFirst { it.endsWith(" capabilities") }
        assertTrue(host.commands.toString(), checked in 0 until host.commands.indexOf(cmd))
    }

    @Test fun runningVmWithAWritableBlockDiskIsRefused() = runBlocking {
        val host = host(vm(fileDisk + lvmDisk))
        val e = refusal(host)
        assertEquals(listOf("vdb"), e.disks)
        assertTrue(e.message, e.message!!.contains("writable disk vdb (/dev/vg0/data)."))
        // EN: The VM page shows the message as is.
        // FR : La page de la VM affiche le message tel quel.
        assertEquals(e.message, ConnectionManager.friendly(e))
        assertNoExternalSnapshotSent(host)
    }

    @Test fun shutOffVmWithAWritableBlockDiskIsRefused() = runBlocking {
        // EN: Shut off, the fallback is a disks-only snapshot: the same disks would be left out.
        // FR : VM arrêtée, le repli est un snapshot des disques seuls : les mêmes disques seraient exclus.
        val host = host(vm(fileDisk + lvmDisk), state = "shut off")
        assertEquals(listOf("vdb"), refusal(host).disks)
        assertTrue(host.commands.none { "--disk-only" in it })
        assertNoExternalSnapshotSent(host)
    }

    @Test fun refusalNamesEveryLeftOutDisk() = runBlocking {
        val xml = vm(
            fileDisk + lvmDisk +
                "<disk type='volume' device='disk'><source pool='fast' volume='data.qcow2'/><target dev='vdc' bus='virtio'/></disk>" +
                "<disk type='network' device='disk'><source protocol='rbd' name='rbd/img'/><target dev='vdd' bus='virtio'/></disk>" +
                "<disk type='block' device='lun'><source dev='/dev/sdx'/><target dev='sdb' bus='scsi'/></disk>" +
                "<disk type='file' device='floppy'><source file='/srv/drivers.vfd'/><target dev='fdb' bus='fdc'/></disk>" +
                "<disk type='file' device='cdrom'><source file='/iso/d.iso'/><target dev='sda' bus='sata'/><readonly/></disk>",
        )
        val host = host(xml)
        val e = refusal(host)
        assertEquals(listOf("vdb", "vdc", "vdd", "sdb", "fdb"), e.disks)
        assertTrue(
            e.message,
            e.message!!.contains("writable disks vdb (/dev/vg0/data), vdc (fast/data.qcow2), vdd (rbd/img), sdb (/dev/sdx), fdb (/srv/drivers.vfd)."),
        )
        assertFalse(e.message, e.message!!.contains("vda") || e.message!!.contains("sda"))
        assertNoExternalSnapshotSent(host)
    }

    @Test fun hostThatCantRevertExternalSnapshotsIsRefused() = runBlocking {
        val host = host(vm(fileDisk), capabilities = ok(caps(externalSnapshot = false)))
        val e = refusal(host)
        assertTrue(e.disks.isEmpty())
        assertTrue(e.message, e.message!!.contains("libvirt 9.9.0 or later"))
        assertEquals(e.message, ConnectionManager.friendly(e))
        assertNoExternalSnapshotSent(host)
    }

    @Test fun capabilityOfAnotherArchitectureDoesNotCount() = runBlocking {
        // EN: The VM is x86_64; only an aarch64 guest reports the capability.
        // FR : La VM est en x86_64 ; seul un invité aarch64 annonce la capacité.
        val host = host(vm(fileDisk), capabilities = ok(caps(externalSnapshot = true, arch = "aarch64")))
        assertTrue(refusal(host).disks.isEmpty())
        assertNoExternalSnapshotSent(host)
    }

    @Test fun capabilitiesErrorStopsTheSnapshot() = runBlocking {
        val host = host(vm(fileDisk), capabilities = err("authentication unavailable: no polkit agent available"))
        try {
            VirshClient(host, "qemu:///system").createSnapshot("vm", "s1", null)
            fail("expected an error")
        } catch (e: VirshException) {
            assertTrue(e.message, e.message!!.contains("polkit"))
        }
        assertNoExternalSnapshotSent(host)
    }

    @Test fun externalSnapshotCapabilityIsReadForTheVmArchitecture() {
        val caps = "<capabilities><guest><os_type>hvm</os_type><arch name='x86_64'/><features><disksnapshot/></features></guest>" +
            "<guest><os_type>hvm</os_type><arch name='aarch64'/><features><externalSnapshot/></features></guest></capabilities>"
        assertFalse(Parsers.supportsExternalSnapshots(caps, "x86_64"))
        assertTrue(Parsers.supportsExternalSnapshots(caps, "aarch64"))
        assertTrue(Parsers.supportsExternalSnapshots(caps, null))
        // EN: Elsewhere than in a guest's features, the element means nothing.
        // FR : Ailleurs que dans les features d'un invité, l'élément ne signifie rien.
        assertFalse(Parsers.supportsExternalSnapshots("<capabilities><host><externalSnapshot/></host></capabilities>", null))
        assertFalse(Parsers.supportsExternalSnapshots("error: not xml", null))
    }
}
