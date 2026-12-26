package dev.virtmanager.android.libvirt

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Deleting VMs and their disks, and the one-process virsh scripts it relies on. */
class DeleteDomainTest {

    /** Answers each command with the first rule whose key it contains. */
    private class FakeHost(vararg rules: Pair<String, ExecResult>) : CommandRunner {
        val rules = rules.toMutableList()
        val commands = mutableListOf<String>()
        override suspend fun run(command: String, stdin: String?): ExecResult {
            commands += command
            return rules.firstOrNull { command.contains(it.first) }?.second ?: ExecResult(1, "", "error: unexpected command")
        }
    }

    private fun ok(out: String = "") = ExecResult(0, out, "")
    private fun err(msg: String) = ExecResult(1, "", "error: $msg\n")

    private val shutOff = "Id: -\nName: web\nState: shut off\n"
    private val webUuid = "6695eb01-f6a4-8304-79aa-97f2502e193f"
    private val dbUuid = "3f8ef90d-15b3-4147-9701-aff66e41f082"

    // What `virsh capabilities` reports on libvirt 9.9.0 or later: external snapshots can
    // be reverted.
    private val externalSnapshotCaps = "<capabilities><guest><os_type>hvm</os_type><arch name='x86_64'/>" +
        "<features><disksnapshot default='on' toggle='no'/><externalSnapshot/></features></guest></capabilities>"

    @Test fun undefineDropsUnsupportedFlagsStepByStep() = runBlocking {
        val host = FakeHost(
            "--tpm" to err("command 'undefine' doesn't support option --tpm"),
            "undefine" to ok(),
            "domuuid" to ok("1234\n"),
        )
        VirshClient(host, "qemu:///system").undefine("web")
        val undefines = host.commands.filter { "undefine" in it }
        assertEquals(2, undefines.size)
        assertTrue(undefines[1], undefines[1].endsWith("undefine web --managed-save --snapshots-metadata --nvram"))
    }

    @Test fun undefineSucceedsWhenTheVmIsGoneDespiteAnError() = runBlocking {
        // e.g. the definition was removed but cleaning up NVRAM failed afterwards.
        val host = FakeHost("undefine" to err("cannot delete nvram"), "list --all" to ok("$dbUuid db\n"))
        VirshClient(host, "qemu:///system").undefine("web")
        assertEquals(1, host.commands.count { "undefine" in it })
    }

    @Test fun undefineReportsRealErrors() = runBlocking {
        val host = FakeHost(
            "undefine" to err("Requested operation is not valid: domain has snapshots"),
            "list --all" to ok("$webUuid web\n"),
        )
        try {
            VirshClient(host, "qemu:///system").undefine("web")
            fail("expected an error")
        } catch (e: VirshException) {
            assertTrue(e.message!!.contains("snapshots"))
        }
    }

    /** A shut-off VM whose `undefine` fails; `domuuid` fails too, and `list` answers [list]. */
    private fun undefineFails(list: ExecResult) = FakeHost(
        "dominfo" to ok(shutOff),
        "undefine" to err("cannot delete nvram"),
        "domuuid" to lost,
        "list --all" to list,
        "vol-delete" to ok(),
    )

    private fun assertUndefineFailureKeepsTheDisks(host: FakeHost, name: String) = runBlocking {
        try {
            VirshClient(host, "qemu:///system").deleteDomain(name, listOf("/pool/web.qcow2"))
            fail("expected an error")
        } catch (e: VirshException) {
            assertEquals("cannot delete nvram", e.message)
        }
        assertTrue("${host.commands}", host.commands.none { "vol-delete" in it })
    }

    @Test fun deleteKeepsTheDisksWhenTheVmCannotBeConfirmedGone() {
        assertUndefineFailureKeepsTheDisks(undefineFails(lost), "web")
    }

    @Test fun deleteKeepsTheDisksWhenTheVmIsStillListed() {
        assertUndefineFailureKeepsTheDisks(undefineFails(ok("$webUuid web\n")), "web")
    }

    @Test fun deleteKeepsTheDisksWhenTheVmIsStillListedUnderItsUuid() {
        // A VM named "2" is passed to virsh as its UUID.
        assertUndefineFailureKeepsTheDisks(undefineFails(ok("$webUuid 2\n")), "2")
    }

    @Test fun deleteContinuesWhenUndefineFailsButTheVmIsNoLongerListed() = runBlocking {
        val host = undefineFails(ok("$dbUuid db\n"))
        val report = VirshClient(host, "qemu:///system").deleteDomain("web", listOf("/pool/web.qcow2"))
        assertEquals(listOf("/pool/web.qcow2"), report.deleted)
    }

    @Test fun deleteForcesOffARunningVmFirst() = runBlocking {
        val host = FakeHost("dominfo" to ok("State: running\n"), "destroy" to ok(), "undefine" to ok())
        VirshClient(host, "qemu:///system").deleteDomain("web")
        val destroy = host.commands.indexOfFirst { "destroy web" in it }
        val undefine = host.commands.indexOfFirst { "undefine web" in it }
        assertTrue(destroy in 0 until undefine)
    }

    /** A running VM "web" whose `dominfo` answers are taken from [infos] in turn. */
    private fun hostAnswering(vararg infos: ExecResult, destroy: ExecResult = ok(), list: ExecResult = ok("$webUuid web\n")) =
        object : CommandRunner {
            val commands = mutableListOf<String>()
            private var asked = 0
            override suspend fun run(command: String, stdin: String?): ExecResult {
                commands += command
                return when {
                    "dominfo" in command -> infos[minOf(asked++, infos.lastIndex)]
                    "destroy" in command -> destroy
                    "list --all" in command -> list
                    "undefine" in command || "vol-delete" in command -> ok()
                    else -> err("unexpected command")
                }
            }
        }

    private val running = ok("State: running\n")
    private val lost = err("failed to connect to the hypervisor")
    private val notFound = err("failed to get domain 'web'")
    private val destroyFailed = err("Failed to destroy domain 'web'")

    private fun assertDeleteAborts(host: CommandRunner, commands: List<String>, message: String) = runBlocking {
        try {
            VirshClient(host, "qemu:///system").deleteDomain("web", listOf("/pool/web.qcow2"))
            fail("expected an error")
        } catch (e: VirshException) {
            assertTrue(e.message, e.message!!.contains(message))
        }
        assertTrue("$commands", commands.none { "undefine" in it || "vol-delete" in it })
    }

    @Test fun deleteAbortsWhenTheStateCannotBeRead() {
        val host = hostAnswering(lost)
        assertDeleteAborts(host, host.commands, "failed to connect")
    }

    @Test fun deleteAbortsWhenNeitherStateNorVmListCanBeRead() {
        val host = hostAnswering(lost, list = lost)
        assertDeleteAborts(host, host.commands, "failed to connect")
    }

    @Test fun deleteAbortsWhenARunningVmCannotBeForcedOff() {
        val host = hostAnswering(running, destroy = destroyFailed)
        assertDeleteAborts(host, host.commands, "Failed to destroy")
    }

    @Test fun deleteAbortsWhenTheStateIsUnreadableAfterAFailedForceOff() {
        val host = hostAnswering(running, lost, destroy = destroyFailed)
        assertDeleteAborts(host, host.commands, "failed to connect")
    }

    @Test fun deleteAbortsWhenDominfoGivesNoStateAndForcingOffFails() {
        val host = hostAnswering(ok("Name: web\n"), destroy = destroyFailed)
        assertDeleteAborts(host, host.commands, "Failed to destroy")
    }

    @Test fun deleteContinuesWhenTheVmStoppedBeforeItWasForcedOff() = runBlocking {
        val host = hostAnswering(running, ok(shutOff), destroy = err("Requested operation is not valid: domain is not running"))
        val report = VirshClient(host, "qemu:///system").deleteDomain("web", listOf("/pool/web.qcow2"))
        assertEquals(listOf("/pool/web.qcow2"), report.deleted)
        assertTrue(host.commands.any { "undefine web" in it })
    }

    @Test fun deleteContinuesWhenTheVmVanishedBeforeItWasForcedOff() = runBlocking {
        val host = hostAnswering(running, notFound, destroy = notFound, list = ok())
        val report = VirshClient(host, "qemu:///system").deleteDomain("web", listOf("/pool/web.qcow2"))
        assertEquals(listOf("/pool/web.qcow2"), report.deleted)
    }

    @Test fun deleteContinuesWhenTheVmIsAlreadyGone() = runBlocking {
        val host = hostAnswering(notFound, list = ok())
        val report = VirshClient(host, "qemu:///system").deleteDomain("web", listOf("/pool/web.qcow2"))
        assertEquals(listOf("/pool/web.qcow2"), report.deleted)
        assertTrue(host.commands.none { "destroy" in it })
    }

    @Test fun deleteReportsFilesItCouldNotRemove() = runBlocking {
        val host = FakeHost(
            "dominfo" to ok(shutOff),
            "undefine" to ok(),
            "vol-delete /pool/web.qcow2" to ok(),
            "vol-delete /srv/vm/data.img" to err("failed to get vol '/srv/vm/data.img'\nStorage volume not found: no storage vol with matching path"),
            "stat -L -- /srv/vm/data.img" to ok(),
            "vol-delete /gone.qcow2" to err("Storage volume not found"),
            "stat -L -- /gone.qcow2" to ExecResult(1, "", "stat: cannot statx '/gone.qcow2': No such file or directory\n"),
        )
        val report = VirshClient(host, "qemu:///system").deleteDomain("web", listOf("/pool/web.qcow2", "/srv/vm/data.img", "/gone.qcow2"))
        assertEquals(listOf("/pool/web.qcow2"), report.deleted)
        assertEquals(listOf("/srv/vm/data.img" to "not in an active storage pool"), report.notDeleted)
    }

    @Test fun deleteReportsFilesWhoseExistenceCannotBeChecked() = runBlocking {
        // e.g. a disk outside any pool in a home folder the SSH user may not enter.
        val path = "/home/other/disk.qcow2"
        val host = FakeHost(
            "dominfo" to ok(shutOff),
            "undefine" to ok(),
            "vol-delete" to err("Storage volume not found: no storage vol with matching path"),
            "stat -L -- $path" to ExecResult(1, "", "stat: cannot statx '$path': Permission denied\n"),
            "pool-list" to ok(" Name   State    Autostart\n---------------------------\n home   active   yes\n"),
            "pool-refresh" to ok(),
        )
        val report = VirshClient(host, "qemu:///system").deleteDomain("web", listOf(path))
        assertTrue(report.deleted.isEmpty())
        assertEquals(
            listOf(
                path to "not in an active storage pool\n" +
                    "Couldn't check whether the file still exists: stat: cannot statx '$path': Permission denied",
            ),
            report.notDeleted,
        )
        // The file may exist, so the pools are rescanned before giving up.
        assertTrue("${host.commands}", host.commands.any { "pool-refresh home" in it })
    }

    @Test fun deleteRemovesNothingButTheDefinitionByDefault() = runBlocking {
        val host = FakeHost("dominfo" to ok(shutOff), "undefine" to ok())
        val report = VirshClient(host, "qemu:///system").deleteDomain("web")
        assertTrue(report.deleted.isEmpty() && report.notDeleted.isEmpty())
        assertTrue(host.commands.none { "vol-delete" in it || "--storage" in it || "--remove-all-storage" in it })
    }

    @Test fun candidatesAreOwnDisksWithOtherUsers() = runBlocking {
        val web = """
            <domain type='kvm'><name>web</name><devices>
              <disk type='file' device='disk'><source file='/pool/web.qcow2'/><target dev='vda' bus='virtio'/></disk>
              <disk type='file' device='disk'><source file='/pool/shared.qcow2'/><target dev='vdb' bus='virtio'/></disk>
              <disk type='volume' device='disk'><source pool='fast' volume='data.qcow2'/><target dev='vdc' bus='virtio'/></disk>
              <disk type='file' device='cdrom'><source file='/iso/debian.iso'/><target dev='sda' bus='sata'/></disk>
              <disk type='network' device='disk'><source protocol='rbd' name='rbd/img'/><target dev='vdd' bus='virtio'/></disk>
            </devices></domain>
        """.trimIndent()
        val db = """
            <domain type='kvm'><name>db</name><devices>
              <disk type='file' device='disk'><driver name='qemu' type='raw'/><source file='/pool/shared.qcow2'/><target dev='vda' bus='virtio'/></disk>
              <disk type='file' device='disk'><driver name='qemu' type='raw'/><source file='/fast/data.qcow2'/><target dev='vdb' bus='virtio'/></disk>
            </devices></domain>
        """.trimIndent()
        val host = FakeHost(
            "dumpxml --inactive --security-info web" to ok(web),
            "vol-path --pool fast data.qcow2" to ok("/fast/data.qcow2\n"),
            "snapshot-list" to ok(),
            "list --all --uuid --name" to ok("$webUuid web\n$dbUuid db\n"),
            // The saved configuration, then the live XML (the same for a VM that is shut off).
            "dumpxml --inactive $dbUuid" to ok("$db\n__VMA_SEP__$db\n__VMA_SEP__"),
        )
        val c = VirshClient(host, "qemu:///system").deletionCandidates("web").disks
        assertEquals(
            listOf(
                VirshClient.DiskCandidate("vda", "/pool/web.qcow2", emptyList()),
                VirshClient.DiskCandidate("vdb", "/pool/shared.qcow2", listOf("db")),
                VirshClient.DiskCandidate("vdc", "/fast/data.qcow2", listOf("db")),
            ),
            c,
        )
    }

    /** A VM with one disk and no other VMs, whose `snapshot-list` fails with [error]. */
    private fun snapshotListFails(error: String) = FakeHost(
        "dumpxml --inactive --security-info web" to ok(
            "<domain type='kvm'><name>web</name><devices><disk type='file' device='disk'>" +
                "<source file='/pool/web.qcow2'/><target dev='vda' bus='virtio'/></disk></devices></domain>",
        ),
        "snapshot-list" to err(error),
        "list --all --uuid --name" to ok("$webUuid web\n"),
    )

    @Test fun candidatesFailWhenSnapshotsCannotBeListed() = runBlocking {
        val host = snapshotListFails("Timed out during operation: cannot acquire state change lock")
        try {
            VirshClient(host, "qemu:///system").deletionCandidates("web")
            fail("expected an error")
        } catch (e: VirshException) {
            assertTrue(e.message!!, e.message!!.contains("state change lock"))
        }
    }

    @Test fun candidatesAreTheCurrentDisksWithoutSnapshotSupport() = runBlocking {
        val host = snapshotListFails("this function is not supported by the connection driver: virDomainSnapshotNum")
        assertEquals(
            listOf(VirshClient.DiskCandidate("vda", "/pool/web.qcow2", emptyList())),
            VirshClient(host, "qemu:///system").deletionCandidates("web").disks,
        )
    }

    private val poolStopped = "Requested operation is not valid: storage pool 'fast' is not active"

    /** A VM with a file disk (vda) and a disk from the stopped pool "fast" (vdb), and no other VMs. */
    private fun volumeInStoppedPool(vararg rules: Pair<String, ExecResult>) = FakeHost(
        "dumpxml --inactive --security-info web" to ok(
            """
            <domain type='kvm'><name>web</name><devices>
              <disk type='file' device='disk'><source file='/pool/web.qcow2'/><target dev='vda' bus='virtio'/></disk>
              <disk type='volume' device='disk'><source pool='fast' volume='data.qcow2'/><target dev='vdb' bus='virtio'/></disk>
            </devices></domain>
            """.trimIndent(),
        ),
        "vol-path --pool fast data.qcow2" to err(poolStopped),
        "list --all --uuid --name" to ok("$webUuid web\n"),
        *rules,
    )

    private fun externalSnapshot(target: String, overlay: String, base: String, memory: String) =
        "<domainsnapshot><memory snapshot='external' file='$memory'/>" +
            "<disks><disk name='$target' snapshot='external' type='file'><source file='$overlay'/></disk></disks>" +
            "<domain><devices><disk type='file' device='disk'><source file='$base'/><target dev='$target'/></disk></devices></domain>" +
            "</domainsnapshot>\n"

    @Test fun aVolumeWithoutAPathIsNamedAndTheOtherDisksAreOffered() = runBlocking {
        val c = VirshClient(volumeInStoppedPool("snapshot-list" to ok()), "qemu:///system").deletionCandidates("web")
        assertEquals(listOf(VirshClient.DiskCandidate("vda", "/pool/web.qcow2", emptyList())), c.disks)
        assertEquals(listOf(VirshClient.UnresolvedFiles("vdb: fast/data.qcow2", poolStopped)), c.unresolved)
    }

    @Test fun snapshotFilesOfAVolumeWithoutAPathAreStillOffered() = runBlocking {
        val host = volumeInStoppedPool(
            "snapshot-list" to ok("s1\n"),
            "snapshot-dumpxml web s1" to ok(externalSnapshot("vdb", "/snap/data.s1", "/snap/data.base", "/snap/s1.mem") + "__VMA_SEP__"),
        )
        val c = VirshClient(host, "qemu:///system").deletionCandidates("web")
        assertEquals(listOf("/pool/web.qcow2", "/snap/data.s1", "/snap/data.base", "/snap/s1.mem"), c.disks.map { it.path })
        assertEquals(listOf("vdb: fast/data.qcow2"), c.unresolved.map { it.name })
    }

    /**
     * A VM with the snapshots s1 and s2, where reading both at once gives [s1] for s1, and reading
     * s1 on its own is answered with [alone].
     */
    private fun unreadableSnapshot(s1: String, alone: ExecResult) = FakeHost(
        "dumpxml --inactive --security-info web" to ok(
            "<domain type='kvm'><name>web</name><devices><disk type='file' device='disk'>" +
                "<source file='/pool/web.s2'/><target dev='vda' bus='virtio'/></disk></devices></domain>",
        ),
        "snapshot-list" to ok("s1\ns2\n"),
        "snapshot-dumpxml web s1 ; echo" to
            ok("${s1}__VMA_SEP__${externalSnapshot("vda", "/pool/web.s2", "/pool/web.s1", "/pool/s2.mem")}__VMA_SEP__"),
        "snapshot-dumpxml web s1" to alone,
        "list --all --uuid --name" to ok("$webUuid web\n"),
    )

    @Test fun anUnreadableSnapshotIsNamedAndTheOtherFilesAreOffered() = runBlocking {
        val locked = "Timed out during operation: cannot acquire state change lock"
        val c = VirshClient(unreadableSnapshot("", err(locked)), "qemu:///system").deletionCandidates("web")
        assertEquals(listOf("/pool/web.s2", "/pool/web.s1", "/pool/s2.mem"), c.disks.map { it.path })
        assertEquals(listOf(VirshClient.UnresolvedFiles("snapshot s1", locked)), c.unresolved)
    }

    @Test fun aSnapshotWithBrokenXmlIsNamed() = runBlocking {
        val broken = "<domainsnapshot>\n"
        val c = VirshClient(unreadableSnapshot(broken, ok(broken)), "qemu:///system").deletionCandidates("web")
        assertEquals(listOf("/pool/web.s2", "/pool/web.s1", "/pool/s2.mem"), c.disks.map { it.path })
        assertEquals(listOf(VirshClient.UnresolvedFiles("snapshot s1", "its XML couldn't be read")), c.unresolved)
    }

    @Test fun aSnapshotReadableOnItsOwnIsOffered() = runBlocking {
        val s1 = ok(externalSnapshot("vda", "/pool/web.s1", "/pool/web.qcow2", "/pool/s1.mem"))
        val c = VirshClient(unreadableSnapshot("", s1), "qemu:///system").deletionCandidates("web")
        assertEquals(
            setOf("/pool/web.s2", "/pool/web.s1", "/pool/web.qcow2", "/pool/s1.mem", "/pool/s2.mem"),
            c.disks.map { it.path }.toSet(),
        )
        assertTrue("${c.unresolved}", c.unresolved.isEmpty())
    }

    @Test fun scriptRunsOneVirshAndSplitsOnTheMarker() = runBlocking {
        // virsh's echo prints no newline; a failing command prints nothing to stdout.
        val host = FakeHost("virsh" to ok("<a/>\n__VMA_SEP__\n__VMA_SEP__<b/>\n__VMA_SEP__"))
        val out = VirshClient(host, "qemu:///system").script(
            listOf(listOf("nodedev-dumpxml", "pci_0000_00_00_0"), listOf("metadata", "my vm", "https://x/y"), listOf("nodedev-dumpxml", "b")),
        )
        assertEquals(listOf("<a/>", null, "<b/>"), out)
        val cmd = host.commands.single()
        assertTrue(cmd, cmd.contains("nodedev-dumpxml pci_0000_00_00_0 ; echo __VMA_SEP__ ; metadata \"my vm\" https://x/y ; echo __VMA_SEP__"))
    }

    @Test fun pendingSetupsComeFromTheMetadataMarker() = runBlocking {
        val host = FakeHost("virsh" to ok("__VMA_SEP__<vma:setup state='customizing'/>\n__VMA_SEP__"))
        val pending = VirshClient(host, "qemu:///system").pendingSetups(listOf("done", "new"))
        assertEquals(setOf("new"), pending)
    }

    @Test fun uefiSnapshotFallsBackToExternal() = runBlocking {
        val xml = """
            <domain type='kvm'><name>vm</name><os firmware='efi'><type arch='x86_64'>hvm</type></os><devices>
              <disk type='file' device='disk'><source file='/pool/vm.qcow2'/><target dev='vda' bus='virtio'/></disk>
              <disk type='file' device='cdrom'><source file='/iso/d.iso'/><target dev='sda' bus='sata'/><readonly/></disk>
            </devices></domain>
        """.trimIndent()
        val host = FakeHost(
            "capabilities" to ok(externalSnapshotCaps),
            "--memspec" to ok(),
            "snapshot-create-as" to err("Operation not supported: internal snapshots of a VM with pflash based firmware require QCOW2 nvram format"),
            "dumpxml" to ok(xml),
            "dominfo" to ok("State: running\n"),
        )
        assertEquals(VirshClient.SnapshotKind.EXTERNAL, VirshClient(host, "qemu:///system").createSnapshot("vm", "s1", null))
        val cmd = host.commands.last { "snapshot-create-as" in it }
        assertTrue(cmd, cmd.contains("--memspec file=/pool/vm-s1.mem,snapshot=external"))
        assertTrue(cmd, cmd.contains("--diskspec vda,snapshot=external") && cmd.contains("--diskspec sda,snapshot=no"))
    }

    @Test fun vfioVmSnapshotsDisksOnly() = runBlocking {
        val xml = "<domain type='kvm'><name>vm</name><devices><disk type='file' device='disk'><source file='/pool/vm.qcow2'/>" +
            "<target dev='vda' bus='virtio'/></disk></devices></domain>"
        val host = FakeHost(
            "capabilities" to ok(externalSnapshotCaps),
            "--disk-only" to ok(),
            "--memspec" to err("Requested operation is not valid: cannot migrate domain: 0000:03:00.0: VFIO migration is not supported in kernel"),
            "snapshot-create-as" to err("Operation not supported: internal snapshots of a VM with pflash based firmware require QCOW2 nvram format"),
            "dumpxml" to ok(xml),
            "dominfo" to ok("State: running\n"),
        )
        assertEquals(VirshClient.SnapshotKind.DISKS_ONLY, VirshClient(host, "qemu:///system").createSnapshot("vm", "s1", null))
        val cmd = host.commands.last { "snapshot-create-as" in it }
        assertTrue(cmd, cmd.contains("--disk-only") && cmd.contains("--diskspec vda,snapshot=external"))
    }
}
