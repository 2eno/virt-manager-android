package dev.virtmanager.android.ui.vm

import android.os.Looper
import androidx.lifecycle.viewModelScope
import dev.virtmanager.android.VirtManagerApp
import dev.virtmanager.android.libvirt.CommandRunner
import dev.virtmanager.android.libvirt.DomainState
import dev.virtmanager.android.libvirt.ExecResult
import dev.virtmanager.android.libvirt.SetupMarker
import dev.virtmanager.android.libvirt.VirshClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/**
 * Operations of several steps finish when the VM page is left (the view model scope is
 * cancelled); polling and waiting stop.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VmDetailViewModelTest {
    private fun ok(out: String = "") = ExecResult(0, out, "")
    private fun err(msg: String) = ExecResult(1, "", "error: $msg\n")

    /**
     * Answers each command with the first rule whose key it contains. The first command that
     * contains [holdAt] is not answered before [release], like a command that takes long.
     */
    private class FakeHost(private val rules: List<Pair<String, ExecResult>>) : CommandRunner {
        val commands = mutableListOf<String>()
        var holdAt: String? = null
        val release = CompletableDeferred<Unit>()
        var held = false

        override suspend fun run(command: String, stdin: String?): ExecResult {
            commands += command
            val hold = holdAt
            if (!held && hold != null && hold in command) {
                held = true
                release.await()
            }
            return rules.firstOrNull { it.first in command }?.second ?: ExecResult(1, "", "error: unexpected command")
        }
    }

    private val iso = "/var/lib/libvirt/images/debian.iso"
    private val overlay = "/var/lib/libvirt/images/debian.1792594964"
    private val cdrom = "<disk type='file' device='cdrom'><driver name='qemu' type='raw'/><source file='$iso'/>" +
        "<target dev='sdb' bus='sata'/><readonly/></disk>"
    private val snapshotXml = "<domainsnapshot><name>s1</name><disks><disk name='sdb' snapshot='external' type='file'>" +
        "<source file='$overlay'/></disk></disks><domain type='kvm'><name>vm</name><devices>$cdrom</devices></domain></domainsnapshot>"
    private val broken = "<domain type='kvm'><name>vm</name><devices>${cdrom.replace(iso, overlay)}</devices></domain>"

    private val mediaRules = listOf(
        "snapshot-revert" to ok(),
        "snapshot-delete" to ok(),
        "snapshot-dumpxml" to ok(snapshotXml),
        "snapshot-create" to ok(),
        "dumpxml" to ok(broken),
        "define" to ok(),
    )

    /** A VM being set up, on a network that is not running. */
    private val setupXml = "<domain type='kvm'><name>vm</name><metadata>${SetupMarker.XML}</metadata><devices>" +
        "<interface type='network'><source network='default'/></interface></devices></domain>"

    private val startRules = listOf(
        "dumpxml" to ok(setupXml),
        "net-list" to ok(" Name      State      Autostart   Persistent\n-----\n default   inactive   no          yes\n"),
        "net-start" to ok(),
        " start " to ok(),
        "metadata" to ok(),
    )

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun viewModel(host: CommandRunner,notice: String? = null): VmDetailViewModel =
        VmDetailViewModel(RuntimeEnvironment.getApplication() as VirtManagerApp, "id", "vm", notice) {
            VirshClient(host, "qemu:///system")
        }.also { idle() }

    /**
     * Runs [operation], leaves the page while the first command containing [holdAt] is running,
     * then lets that command end. Returns the commands sent from that one on.
     */
    private fun leaveDuring(host: FakeHost, holdAt: String, operation: VmDetailViewModel.() -> Unit): List<String> {
        val vm = viewModel(host)
        val before = host.commands.size
        host.holdAt = holdAt
        vm.operation()
        idle()
        assertTrue("\"$holdAt\" was not sent: ${host.commands}", host.held)
        vm.viewModelScope.cancel()
        idle()
        host.release.complete(Unit)
        idle()
        return host.commands.drop(before).dropWhile { holdAt !in it }
    }

    private fun assertSent(commands: List<String>, vararg parts: String) {
        var rest = commands
        for (part in parts) {
            val at = rest.indexOfFirst { part in it }
            assertTrue("\"$part\" was not sent (in order): $commands", at >= 0)
            rest = rest.drop(at + 1)
        }
    }

    @Test fun createSnapshotStillTakesTheExternalSnapshot() {
        val host = FakeHost(
            listOf(
                "capabilities" to ok(
                    "<capabilities><guest><arch name='x86_64'/><features><externalSnapshot/></features></guest></capabilities>",
                ),
                "--diskspec" to ok(),
                "snapshot-create-as" to err("internal snapshots of a VM with pflash based firmware require QCOW2 nvram format"),
                "dumpxml" to ok(
                    "<domain type='kvm'><name>vm</name><os><type arch='x86_64'>hvm</type></os><devices>" +
                        "<disk type='file' device='disk'><source file='/pool/vm.qcow2'/><target dev='vda'/></disk></devices></domain>",
                ),
                "dominfo" to ok("State: shut off\n"),
            ),
        )
        val sent = leaveDuring(host, "snapshot-create-as") { createSnapshot("s1", null) }
        assertSent(sent, "snapshot-create-as", "--diskspec")
    }

    @Test fun revertStillRepairsTheMedia() {
        val host = FakeHost(mediaRules)
        val sent = leaveDuring(host, "snapshot-revert") { revertSnapshot("s1") }
        assertSent(sent, "snapshot-revert", "snapshot-dumpxml", "--redefine", " define ")
    }

    @Test fun deleteSnapshotIsStillSentAfterTheRepair() {
        val host = FakeHost(mediaRules)
        val sent = leaveDuring(host, "snapshot-dumpxml") { deleteSnapshot("s1") }
        assertSent(sent, "snapshot-dumpxml", "--redefine", " define ", "snapshot-delete")
    }

    @Test fun beginInstallationStillStartsTheVmAndRemovesTheSetupMarker() {
        val host = FakeHost(startRules)
        val sent = leaveDuring(host, "dumpxml --inactive") { beginInstallation() }
        assertSent(sent, "net-list", "net-start", " start ", "metadata")
    }

    @Test fun aStartActionStillStartsTheVmAndRemovesTheSetupMarker() {
        val host = FakeHost(startRules)
        val sent = leaveDuring(host, "dumpxml --inactive") { action("Started") { startWithNetworks(it) } }
        assertSent(sent, "net-list", "net-start", " start ", "metadata")
    }

    /** A host whose first diagnosis finds that QEMU can't pass through /home/u. */
    private fun blockedHost(domainXml: String) = FakeHost(
        listOf(
            "getent passwd" to ok("U qemu\nG 107\nP /home/u/vm.qcow2\nD 1000 1000 700 /home/u\n"),
            "setfacl" to ok(),
            "capabilities" to ok(
                "<capabilities><host><secmodel><model>dac</model><baselabel type='kvm'>+107:+107</baselabel>" +
                    "</secmodel></host></capabilities>",
            ),
            "dumpxml" to ok(
                domainXml.replace("<devices>", "<devices><disk type='file' device='disk'><source file='/home/u/vm.qcow2'/></disk>"),
            ),
        ) + startRules,
    )

    private fun fixAccessThenLeave(host: FakeHost): List<String> {
        // As after the wizard's failed start: the view model diagnoses it and offers the fix.
        val vm = viewModel(host, notice = "Permission denied")
        assertNotNull(vm.state.value.accessProblem)
        host.holdAt = "setfacl"
        vm.fixAccessAndStart()
        idle()
        assertTrue("setfacl was not sent: ${host.commands}", host.held)
        vm.viewModelScope.cancel()
        idle()
        host.release.complete(Unit)
        idle()
        return host.commands
    }

    @Test fun fixingTheAccessStillStartsTheVm() {
        val plainXml = setupXml.replace("<metadata>${SetupMarker.XML}</metadata>", "")
        assertSent(fixAccessThenLeave(blockedHost(plainXml)), "setfacl", "net-start", " start ")
    }

    @Test fun fixingTheAccessStillBeginsTheInstallation() {
        assertSent(fixAccessThenLeave(blockedHost(setupXml)), "setfacl", "net-start", " start ", "metadata")
    }

    @Test fun shutDownAndDeleteStillDeletesOnceTheDeletionHasBegun() {
        val host = FakeHost(listOf("shutdown" to ok(), "dominfo" to ok("State: shut off\n")) + mediaRules)
        val sent = leaveDuring(host, "snapshot-dumpxml") { shutDownAndDeleteSnapshot("s1") }
        assertSent(sent, "snapshot-dumpxml", "snapshot-delete")
    }

    @Test fun leavingThePageStopsWaitingForTheGuestToShutDown() {
        val host = FakeHost(listOf("shutdown" to ok(), "dominfo" to ok("State: running\n")) + mediaRules)
        val vm = viewModel(host)
        vm.shutDownAndDeleteSnapshot("s1")
        idle()
        vm.viewModelScope.cancel()
        idle()
        val sent = host.commands.size
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(10))
        assertEquals(sent, host.commands.size)
    }

    @Test fun leavingThePageStopsPolling() {
        val host = FakeHost(listOf("domstats" to ok(), "dominfo" to ok("State: running\n"), "dumpxml" to ok(broken)))
        val vm = viewModel(host)
        vm.startPolling()
        idle()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(4))
        assertTrue("polling runs", host.commands.count { "domstats" in it } >= 2)

        vm.viewModelScope.cancel()
        idle()
        val sent = host.commands.size
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(10))
        assertEquals(sent, host.commands.size)
    }

    @Test fun leavingThePageDuringAPollSendsNoFurtherCommand() {
        val host = FakeHost(listOf("domstats" to ok(), "dominfo" to ok("State: running\n"), "dumpxml" to ok(broken)))
        val sent = leaveDuring(host, "domstats") { startPolling() }
        assertEquals(sent.toString(), 1, sent.size)
    }

    /**
     * The first domstats answer is held back until [release]. Each answer is fixed when its
     * command is sent: the first one says running, all later ones shut off.
     */
    private inner class SlowStatsHost : CommandRunner {
        val release = CompletableDeferred<Unit>()
        var sent = 0
        var maxInFlight = 0
        private var inFlight = 0

        override suspend fun run(command: String, stdin: String?): ExecResult {
            if ("domstats" !in command) return if ("dumpxml" in command) ok(broken) else ok("State: shut off\n")
            val number = ++sent
            maxInFlight = maxOf(maxInFlight, ++inFlight)
            try {
                if (number == 1) release.await()
                return ok("Domain: 'vm'\n  state.state=${if (number == 1) 1 else 5}\n")
            } finally {
                inFlight--
            }
        }
    }

    @Test fun aPollWaitsForTheOneInProgressSoTheNewestAnswerWins() {
        val host = SlowStatsHost()
        val vm = viewModel(host)
        vm.startPolling()
        idle()
        vm.retry()
        idle()
        assertEquals(1, host.maxInFlight)

        host.release.complete(Unit)
        idle()
        assertEquals(2, host.sent)
        assertEquals(1, host.maxInFlight)
        assertEquals(DomainState.SHUTOFF, vm.state.value.stats?.state)
        vm.stopPolling()
    }

    @Test fun pollingWorksAgainAfterStopPollingCancelledAPollInProgress() {
        val host = SlowStatsHost()
        val vm = viewModel(host)
        vm.startPolling()
        idle()
        vm.retry()
        idle()
        assertEquals("the retry waits for the poll in progress", 1, host.sent)

        vm.stopPolling()
        idle()
        assertEquals("the waiting retry runs", 2, host.sent)
        assertEquals(DomainState.SHUTOFF, vm.state.value.stats?.state)

        vm.startPolling()
        idle()
        assertEquals(3, host.sent)
        assertEquals(1, host.maxInFlight)
        vm.stopPolling()
    }
}
