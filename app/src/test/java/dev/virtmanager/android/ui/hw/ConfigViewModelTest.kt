package dev.virtmanager.android.ui.hw

import android.os.Looper
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import dev.virtmanager.android.libvirt.CommandRunner
import dev.virtmanager.android.libvirt.ExecResult
import dev.virtmanager.android.libvirt.VirshClient
import dev.virtmanager.android.libvirt.config.DiskSettings
import dev.virtmanager.android.ssh.CommandTimeoutException
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Saving a change ends in a known state, and never deletes a disk image the VM may use. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ConfigViewModelTest {

    /** Keeps the defined XML like libvirt does. */
    private class FakeHost : CommandRunner {
        val commands = mutableListOf<String>()
        var xml = """
            <domain type='kvm'>
              <name>vm</name>
              <uuid>11111111-2222-3333-4444-555555555555</uuid>
              <os><type arch='x86_64' machine='q35'>hvm</type></os>
              <devices/>
            </domain>
        """.trimIndent()

        /** A command containing the key waits for the value before it takes effect. */
        val gates = mutableMapOf<String, CompletableDeferred<Unit>>()
        var defineError: String? = null
        var defineTimesOut = false
        var defineApplies = true
        var unreadableAfterDefine = false
        var autostartError: String? = null
        var deleteError: String? = null

        override suspend fun run(command: String, stdin: String?): ExecResult {
            commands += command
            gates.entries.firstOrNull { it.key in command }?.value?.await()
            return when {
                "dumpxml" in command ->
                    if (unreadableAfterDefine && count(DEFINE) > 0) err("cannot read") else ExecResult(0, xml, "")
                DEFINE in command -> {
                    defineError?.let { return err(it) }
                    if (defineApplies) xml = stdin!!
                    if (defineTimesOut) throw CommandTimeoutException(120_000)
                    ExecResult(0, "", "")
                }
                "vol-path" in command -> ExecResult(0, "$PATH\n", "")
                DELETE in command -> result(deleteError)
                " autostart " in command -> result(autostartError)
                else -> ExecResult(0, "", "")
            }
        }

        private fun err(message: String) = ExecResult(1, "", "error: $message\n")
        private fun result(error: String?) = error?.let(::err) ?: ExecResult(0, "", "")

        fun count(part: String) = commands.count { part in it }
    }

    private val host = FakeHost()
    private val store = ViewModelStore()
    private val vm = ViewModelProvider(
        store,
        viewModelFactory { initializer { ConfigViewModel("vm") { VirshClient(host, "qemu:///system") } } },
    )[ConfigViewModel::class.java].also { idle() }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun addDisk() {
        vm.addNewDisk(DiskSettings(), pool = "images", sizeGiB = 1)
        idle()
    }

    private fun leavePageDuring(command: String) {
        val gate = CompletableDeferred<Unit>().also { host.gates[command] = it }
        addDisk()
        assertEquals("$command must be in flight", 1, host.count(command))
        store.clear()
        idle()
        gate.complete(Unit)
        idle()

        assertEquals(host.commands.toString(), 1, host.count(CREATE))
        assertEquals(host.commands.toString(), 1, host.count(DEFINE))
        assertEquals(host.commands.toString(), 0, host.count(DELETE))
        assertTrue(host.xml, PATH in host.xml)
    }

    private fun assertKept() {
        assertEquals(host.commands.toString(), 0, host.count(DELETE))
        val error = vm.state.value.error.orEmpty()
        assertTrue(error, "didn't finish the command" in error)
        assertTrue(error, PATH in error)
        assertFalse(vm.state.value.busy)
        assertFalse(vm.state.value.done)
    }

    @Test fun leavingDuringVolumeCreationStillAddsTheDisk() = leavePageDuring(CREATE)

    @Test fun leavingDuringDefineStillAddsTheDisk() = leavePageDuring(DEFINE)

    @Test fun refusedDefineDeletesTheNewVolume() {
        host.defineError = "unsupported configuration"
        addDisk()
        assertEquals(1, host.count("vol-delete --pool images vm.qcow2"))
        assertEquals("unsupported configuration", vm.state.value.error)
        assertFalse(vm.state.value.busy)
    }

    @Test fun volumeThatCannotBeDeletedIsReported() {
        host.defineError = "unsupported configuration"
        host.deleteError = "permission denied"
        addDisk()
        val error = vm.state.value.error.orEmpty()
        assertTrue(error, "unsupported configuration" in error && PATH in error && "permission denied" in error)
    }

    @Test fun timedOutDefineThatWasAppliedKeepsTheVolume() {
        host.defineTimesOut = true
        addDisk()
        assertTrue(PATH in host.xml)
        assertKept()
    }

    @Test fun timedOutDefineThatIsNotAppliedYetKeepsTheVolume() {
        host.defineTimesOut = true
        host.defineApplies = false
        addDisk()
        assertKept()
    }

    @Test fun timedOutDefineThatCannotBeReadBackKeepsTheVolume() {
        host.defineTimesOut = true
        host.unreadableAfterDefine = true
        addDisk()
        assertKept()
    }

    @Test fun refusedDefineThatCannotBeReadBackKeepsTheVolume() {
        host.defineError = "unsupported configuration"
        host.unreadableAfterDefine = true
        addDisk()
        assertEquals(0, host.count(DELETE))
        assertTrue(vm.state.value.error.orEmpty(), PATH in vm.state.value.error.orEmpty())
    }

    @Test fun secondApplyWhileBusyDoesNothing() {
        val gate = CompletableDeferred<Unit>().also { host.gates[DEFINE] = it }
        // Not idled in between: even two taps in the same frame count.
        vm.addNewDisk(DiskSettings(), pool = "images", sizeGiB = 1)
        assertTrue(vm.state.value.busy)
        addDisk()
        vm.apply("Renamed") { title = "second" }
        gate.complete(Unit)
        idle()
        assertEquals(1, host.count(CREATE))
        assertEquals(1, host.count(DEFINE))
        assertFalse("second" in host.xml)
        assertTrue(vm.state.value.done)
    }

    @Test fun failingFollowUpReportsTheSavedConfigurationAndReloadsIt() {
        host.autostartError = "cannot set autostart"
        val before = vm.state.value.version
        vm.apply("Saved", after = { setAutostart("vm", true) }) { title = "new title" }
        idle()
        val state = vm.state.value
        assertTrue(state.error, "configuration was saved" in state.error.orEmpty())
        assertTrue(state.error, "cannot set autostart" in state.error.orEmpty())
        assertEquals("new title", state.config?.title)
        assertEquals(before + 1, state.version)
        assertFalse(state.busy)
        assertFalse(state.done)
    }

    @Test fun successReportsDoneWithoutAnError() {
        addDisk()
        assertTrue(vm.state.value.done)
        assertNull(vm.state.value.error)
        assertEquals("Storage added", vm.state.value.message)
    }

    private companion object {
        const val PATH = "/pool/vm.qcow2"
        const val CREATE = "vol-create-as"
        const val DEFINE = " define "
        const val DELETE = "vol-delete"
    }
}
