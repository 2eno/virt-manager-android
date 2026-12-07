package dev.virtmanager.android.libvirt

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * VMs named like a number or a UUID. virsh reads a domain argument as an ID first, then as a
 * UUID, and only then as a name, so such a name must reach virsh as the VM's UUID: given "2",
 * virsh would act on whichever VM is running with ID 2.
 */
class DomainNameLookupTest {

    /** @param transient a VM without a saved configuration, which stops existing once forced off. */
    private class Vm(val name: String, val uuid: String, var id: Int?, val transient: Boolean = false) {
        var defined = true
        val running get() = id != null
    }

    /**
     * A host whose virsh looks a domain argument up like the real one does (seen with virsh 8.0.0
     * and its test driver): as the ID of a running domain if the whole argument is a decimal
     * integer, then as a UUID if it is 36 characters long, then as a name.
     */
    private class LookupHost(vararg vms: Vm) : CommandRunner {
        val vms = vms.toList()
        val commands = mutableListOf<String>()

        private fun lookup(arg: String): Vm? {
            val live = vms.filter { it.defined }
            arg.trim().toIntOrNull()?.takeIf { it >= 0 }?.let { id -> live.firstOrNull { it.id == id }?.let { return it } }
            if (arg.length == 36) live.firstOrNull { it.uuid == arg }?.let { return it }
            return live.firstOrNull { it.name == arg }
        }

        override suspend fun run(command: String, stdin: String?): ExecResult {
            commands += command
            val args = command.substringAfter("-c qemu:///system ").split(' ')
            if (args[0] == "list") return ok(vms.filter { it.defined }.joinToString("") { "${it.uuid} ${it.name}\n" })
            val vm = lookup(args[1]) ?: return err("failed to get domain '${args[1]}'")
            return when (args[0]) {
                "dominfo" -> ok("Id: ${vm.id ?: "-"}\nName: ${vm.name}\nUUID: ${vm.uuid}\nState: ${if (vm.running) "running" else "shut off"}\n")
                "destroy" -> if (vm.running) ok().also { vm.id = null; if (vm.transient) vm.defined = false }
                else err("Requested operation is not valid: domain is not running")
                "shutdown" -> if (vm.running) ok() else err("Requested operation is not valid: domain is not running")
                "undefine" -> ok().also { vm.defined = false }
                "domuuid" -> ok("${vm.uuid}\n")
                else -> err("unexpected command")
            }
        }
    }

    /** Answers each command with the first rule whose key it contains. */
    private class FakeHost(vararg rules: Pair<String, ExecResult>) : CommandRunner {
        val rules = rules.toList()
        val commands = mutableListOf<String>()
        override suspend fun run(command: String, stdin: String?): ExecResult {
            commands += command
            return rules.firstOrNull { command.contains(it.first) }?.second ?: err("unexpected command")
        }
    }

    private val uri = "qemu:///system"
    private val uuid2 = "d93dba55-848a-4468-b4ac-e2c3ff4b522e"
    private val uuidOther = "3f8ef90d-15b3-4147-9701-aff66e41f082"
    private val uuidWeb = "6695eb01-f6a4-8304-79aa-97f2502e193f"

    /** A shut-off VM named "2", and another one running with ID 2. */
    private fun numericNameHost() = LookupHost(Vm("2", uuid2, id = null), Vm("other", uuidOther, id = 2))

    @Test fun forceOffActsOnTheVmNamedLikeANumber() = runBlocking {
        val host = numericNameHost()
        try {
            VirshClient(host, uri).destroy("2")
            fail("the VM named 2 is shut off, so forcing it off must fail")
        } catch (e: VirshException) {
            assertTrue(e.message, e.message!!.contains("not running"))
        }
        assertTrue("the VM running with ID 2 was forced off", host.vms[1].running)
        assertTrue(host.commands.last(), host.commands.last().endsWith("destroy $uuid2"))
    }

    @Test fun deletingTheVmNamedLikeANumberLeavesTheOtherOneAlone() = runBlocking {
        val host = numericNameHost()
        VirshClient(host, uri).deleteDomain("2")
        assertFalse("the VM named 2 is still defined", host.vms[0].defined)
        assertTrue("the VM running with ID 2 was touched", host.vms[1].defined && host.vms[1].running)
    }

    @Test fun zeroPaddedNamesAreReadAsIdsToo() = runBlocking {
        val host = LookupHost(Vm("02", uuid2, id = null), Vm("other", uuidOther, id = 2))
        VirshClient(host, uri).deleteDomain("02")
        assertFalse(host.vms[0].defined)
        assertTrue(host.vms[1].defined && host.vms[1].running)
    }

    @Test fun ordinaryNamesArePassedWithoutLookup() = runBlocking {
        val host = LookupHost(Vm("web", uuidWeb, id = 3))
        VirshClient(host, uri).shutdown("web")
        assertEquals(1, host.commands.size)
        assertTrue(host.commands[0], host.commands[0].endsWith("shutdown web"))
    }

    @Test fun anUnknownNumericNameIsAnErrorAndNothingRuns() = runBlocking {
        val host = LookupHost(Vm("other", uuidOther, id = 2))
        try {
            VirshClient(host, uri).destroy("2")
            fail("expected an error")
        } catch (e: VirshException) {
            assertEquals("failed to get domain '2'", e.message)
        }
        assertTrue(host.commands.none { "destroy" in it })
        assertTrue(host.vms[0].running)
    }

    @Test fun existsDoesNotMistakeAnIdForTheName() = runBlocking {
        val host = LookupHost(Vm("other", uuidOther, id = 2))
        assertFalse(VirshClient(host, uri).exists("2"))
        assertTrue(VirshClient(host, uri).exists("other"))
    }

    @Test fun namesPaddedByOlderLibvirtAreFound() = runBlocking {
        // libvirt before 7.0 prints "%-36s %-30s" for list --uuid --name.
        val host = FakeHost("list --all --uuid --name" to ok("$uuid2 ${"2".padEnd(30)}\n$uuidOther ${"other".padEnd(30)}\n"))
        assertEquals(uuid2, VirshClient(host, uri).domainArg("2"))
    }

    @Test fun anExactNameWinsOverAPaddedOne() = runBlocking {
        val host = FakeHost("list --all --uuid --name" to ok("$uuidOther 2 \n$uuid2 2\n"))
        assertEquals(uuid2, VirshClient(host, uri).domainArg("2"))
    }

    @Test fun aPaddedNameThatFitsTwoVmsIsNotGuessed() = runBlocking {
        val host = FakeHost("list --all --uuid --name" to ok("$uuidOther ${"2 ".padEnd(30)}\n$uuid2 ${"2".padEnd(30)}\n"))
        try {
            VirshClient(host, uri).domainArg("2")
            fail("expected an error")
        } catch (e: VirshException) {
            assertEquals("failed to get domain '2'", e.message)
        }
    }

    @Test fun anUnreadableVmListStopsTheSharedDiskCheck() = runBlocking {
        // A VM missing from the list would make its disks look unused, and so deletable.
        val host = FakeHost("list --all --uuid --name" to ok("$uuidWeb web\nwarning: something else\n"))
        try {
            VirshClient(host, uri).diskUsers("web", listOf("/pool/base.qcow2"))
            fail("expected an error")
        } catch (e: VirshException) {
            assertTrue(e.message, e.message!!.contains("warning: something else"))
        }
    }

    @Test fun aTransientVmThatVanishesWhenForcedOffIsDeletedWithoutError() = runBlocking {
        val host = LookupHost(Vm("2", uuid2, id = 5, transient = true), Vm("other", uuidOther, id = 2))
        VirshClient(host, uri).deleteDomain("2")
        assertFalse(host.vms[0].defined)
        assertTrue(host.vms[1].defined && host.vms[1].running)
    }

    @Test fun everyDomainCommandReachesVirshAsTheUuid() = runBlocking {
        val ops = listOf(
            op("domInfo") { it.domInfo("2") },
            op("dumpXml") { it.dumpXml("2") },
            op("dumpXml inactive") { it.dumpXml("2", inactive = true) },
            op("domStats") { it.domStats("2") },
            op("start") { it.start("2") },
            op("startWithNetworks") { it.startWithNetworks("2") },
            op("clearSetupMarker") { it.clearSetupMarker("2") },
            op("pendingSetups") { it.pendingSetups(listOf("2")) },
            op("shutdown") { it.shutdown("2") },
            op("reboot") { it.reboot("2") },
            op("reset") { it.reset("2") },
            op("destroy") { it.destroy("2") },
            op("suspend") { it.suspend("2") },
            op("resume") { it.resume("2") },
            op("managedSave") { it.managedSave("2") },
            op("autostart on") { it.setAutostart("2", true) },
            op("autostart off") { it.setAutostart("2", false) },
            op("undefine") { it.undefine("2") },
            op("deleteDomain") { it.deleteDomain("2") },
            op("exists") { it.exists("2") },
            op("deletionCandidates") { it.deletionCandidates("2") },
            op("rename") { it.rename("2", "renamed") },
            op("consoleCommand") { it.consoleCommand("2") },
            op("vncDisplay") { it.vncDisplay("2") },
            op("eject") { it.changeMedia("2", "sda", null) },
            op("insert") { it.changeMedia("2", "sda", "/iso/debian.iso") },
            op("snapshots") { it.snapshots("2") },
            op("createSnapshot") { it.createSnapshot("2", "s1", null) },
            op("revertSnapshot") { it.revertSnapshot("2", "s1") },
            op("deleteSnapshot") { it.deleteSnapshot("2", "s1") },
            op("restoreSnapshotMedia") { it.restoreSnapshotMedia("2", "s1") },
        )
        for ((label, block) in ops) {
            val host = FakeHost(
                "list --all --uuid --name" to ok("$uuidOther other\n$uuid2 2\n"),
                "dominfo" to ok("Id: 5\nName: 2\nUUID: $uuid2\nState: running\n"),
                "snapshot-dumpxml" to err("Domain snapshot not found"),
                "dumpxml" to ok("<domain type='kvm'><name>2</name><uuid>$uuid2</uuid><devices></devices></domain>"),
                "snapshot-current" to err("the domain does not have a current snapshot"),
                "vncdisplay" to ok(":0\n"),
                "virsh" to ok(),
            )
            val result = block(VirshClient(host, uri))
            val sent = host.commands.filterNot { "list --all --uuid --name" in it } +
                listOfNotNull((result as? String)?.takeIf { label == "consoleCommand" })
            assertTrue("$label sent nothing for the VM: $sent", sent.any { uuid2 in it })
            for (command in sent) {
                val args = command.substringAfter("qemu:///system").split(Regex("""[\s'";]+"""))
                assertFalse("$label passed the name: $command", "2" in args)
            }
        }
    }

    private fun op(label: String, block: suspend (VirshClient) -> Any?) = label to block

    @Test fun otherVmsAreReadByUuidWhenLookingForSharedDisks() = runBlocking {
        val two = "<domain type='kvm'><name>2</name><devices>" +
            "<disk type='file' device='disk'><driver name='qemu' type='raw'/><source file='/pool/base.qcow2'/>" +
            "<target dev='vda' bus='virtio'/></disk></devices></domain>"
        val host = FakeHost(
            "list --all --uuid --name" to ok("$uuidWeb web\n$uuid2 2\n"),
            "dumpxml --inactive $uuid2 ; echo __VMA_SEP__ ; dumpxml $uuid2 ;" to ok("$two\n__VMA_SEP__$two\n__VMA_SEP__"),
        )
        val users = VirshClient(host, uri).diskUsers("web", listOf("/pool/base.qcow2"))
        assertEquals(VirshClient.DiskUsers(mapOf("/pool/base.qcow2" to listOf("2")), emptyList()), users)
        assertTrue(host.commands.none { it.contains(uuidWeb) && "dumpxml" in it })
    }

    @Test fun pendingSetupsLookUpNumericNamesOnce() = runBlocking {
        val host = FakeHost(
            "list --all --uuid --name" to ok("$uuid2 2\n$uuidWeb web\n"),
            "metadata" to ok("<vma:setup state='customizing'/>\n__VMA_SEP____VMA_SEP__"),
        )
        // The unknown name comes first, so that results paired with the wrong names would show.
        val pending = VirshClient(host, uri).pendingSetups(listOf("9", "2", "web"))
        assertEquals(setOf("2"), pending)
        assertEquals(1, host.commands.count { "list --all" in it })
        val script = host.commands.single { "metadata" in it }
        assertTrue(script, script.contains("metadata $uuid2 ") && script.contains("metadata web ") && !script.contains("metadata 9 "))
    }

    @Test fun theSerialConsoleTargetsTheUuid() = runBlocking {
        val host = numericNameHost()
        val command = VirshClient(host, uri).consoleCommand("2")
        assertTrue(command, command.endsWith("console --force $uuid2"))
    }

    @Test fun whichNamesVirshCouldMisread() {
        for (name in listOf("2", "02", "+2", "-0", " 7", "2147483648", uuidOther, "x".repeat(36))) {
            assertTrue(name, isReadableAsIdOrUuid(name))
        }
        for (name in listOf("web", "vm2", "2a", "2.0", "1e3", "0x10", "x".repeat(35), "x".repeat(37))) {
            assertFalse(name, isReadableAsIdOrUuid(name))
        }
    }

    @Test fun aNameThatIsAnotherVmsUuidIsLookedUpByName() = runBlocking {
        // Contrived, but virsh would read this name as the other VM's UUID.
        val host = LookupHost(Vm(uuidOther, uuid2, id = null), Vm("other", uuidOther, id = 2))
        try {
            VirshClient(host, uri).destroy(uuidOther)
            fail("the VM with that name is shut off")
        } catch (e: VirshException) {
            assertTrue(e.message, e.message!!.contains("not running"))
        }
        assertTrue(host.vms[1].running)
        assertNull(host.vms[0].id)
    }

    private companion object {
        fun ok(out: String = "") = ExecResult(0, out, "")
        fun err(msg: String) = ExecResult(1, "", "error: $msg\n")
    }
}
