package dev.virtmanager.android.libvirt

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What reverting reports about the CD-ROM repair that follows it. */
class RevertSnapshotTest {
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

    private val iso = "/var/lib/libvirt/images/debian.iso"
    private val overlay = "/var/lib/libvirt/images/debian.1792594964"
    private val cdrom = "<disk type='file' device='cdrom'><driver name='qemu' type='raw'/><source file='$iso'/>" +
        "<target dev='sdb' bus='sata'/><readonly/></disk>"
    private val snapshot = "<domainsnapshot><name>s1</name><disks><disk name='sdb' snapshot='external' type='file'>" +
        "<source file='$overlay'/></disk></disks><domain type='kvm'><name>vm</name><devices>$cdrom</devices></domain></domainsnapshot>"
    private val broken = "<domain type='kvm'><name>vm</name><devices>${cdrom.replace(iso, overlay)}</devices></domain>"
    private val intact = "<domain type='kvm'><name>vm</name><devices>$cdrom</devices></domain>"

    private fun revert(host: FakeHost) = runBlocking { VirshClient(host, "qemu:///system").revertSnapshot("vm", "s1") }

    @Test fun aFailedRepairIsReturnedAsAWarningWithTheReason() {
        val host = FakeHost(
            "snapshot-revert" to ok(),
            "snapshot-dumpxml" to ok(snapshot),
            "snapshot-create" to ok(),
            "dumpxml" to ok(broken),
            "define" to err("cannot write the configuration"),
        )
        val warning = revert(host)
        assertTrue("$warning", warning!!.contains("cannot write the configuration"))
    }

    @Test fun anUnreadableSnapshotIsReturnedAsAWarning() {
        val host = FakeHost("snapshot-revert" to ok(), "snapshot-dumpxml" to err("Domain snapshot not found"))
        val warning = revert(host)
        assertTrue("$warning", warning!!.contains("Domain snapshot not found"))
    }

    @Test fun aSuccessfulRepairGivesNoWarning() {
        val host = FakeHost(
            "snapshot-revert" to ok(),
            "snapshot-dumpxml" to ok(snapshot),
            "snapshot-create" to ok(),
            "dumpxml" to ok(broken),
            "define" to ok(),
        )
        assertNull(revert(host))
        // The snapshot's metadata is redefined, then the VM's configuration.
        assertEquals(1, host.commands.count { "snapshot-create" in it })
        assertEquals(1, host.commands.count { "define" in it && "snapshot-create" !in it })
    }

    @Test fun nothingToRepairGivesNoWarning() {
        val nothing = "<domainsnapshot><name>s1</name><domain type='kvm'><name>vm</name><devices>$cdrom</devices></domain></domainsnapshot>"
        val host = FakeHost("snapshot-revert" to ok(), "snapshot-dumpxml" to ok(nothing), "dumpxml" to ok(intact))
        assertNull(revert(host))
    }
}
