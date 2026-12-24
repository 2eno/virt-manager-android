package dev.virtmanager.android.ui.create

import android.os.Looper
import dev.virtmanager.android.VirtManagerApp
import dev.virtmanager.android.libvirt.CommandRunner
import dev.virtmanager.android.libvirt.ExecResult
import dev.virtmanager.android.libvirt.NetworkSource
import dev.virtmanager.android.libvirt.NewVmSpec
import dev.virtmanager.android.libvirt.VirshClient
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** A second tap on Create while a slow host is still answering must not start a second creation. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NewVmViewModelTest {

    private class FakeHost : CommandRunner {
        val commands = mutableListOf<String>()
        /** While set, `vol-list`, the first host call of a creation, waits for it. */
        var volList: CompletableDeferred<Unit>? = null
        var failDefine = false

        override suspend fun run(command: String, stdin: String?): ExecResult {
            commands += command
            return when {
                "vol-list" in command -> {
                    volList?.await()
                    ExecResult(0, "", "")
                }
                "vol-path" in command -> ExecResult(0, "/pool/vm.qcow2\n", "")
                " define " in command && failDefine -> ExecResult(1, "", "error: define failed\n")
                else -> ExecResult(0, "", "")
            }
        }

        fun count(part: String) = commands.count { part in it }
    }

    private val host = FakeHost()
    private var connectFailure: Throwable? = null
    private var connectGate: CompletableDeferred<Unit>? = null

    private val vm by lazy {
        NewVmViewModel(RuntimeEnvironment.getApplication() as VirtManagerApp, "id") {
            connectGate?.await()
            connectFailure?.let { throw it }
            VirshClient(host, "qemu:///system")
        }.also { idle() }
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun create() {
        val spec = NewVmSpec(name = "vm", memoryMiB = 1024, vcpus = 1, network = NetworkSource.None)
        vm.create(spec, diskGiB = 1, pool = "images", start = false, customize = false)
    }

    private fun assertCreatedOnce() {
        assertEquals(host.commands.toString(), 1, host.count("vol-create-as"))
        assertEquals(host.commands.toString(), 1, host.count(" define "))
        assertNotNull(vm.env.value.created)
    }

    private fun createTwiceWhileSuspended(gate: CompletableDeferred<Unit>) {
        create()
        idle()
        val shown = vm.env.value.progress
        create()
        gate.complete(Unit)
        idle()
        assertCreatedOnce()
        assertNotNull("the screen must show progress at once", shown)
    }

    @Test fun secondCallWhileConnectingIsIgnored() {
        vm // load the wizard first: only creation is to be held back
        createTwiceWhileSuspended(CompletableDeferred<Unit>().also { connectGate = it })
    }

    @Test fun secondCallWhileLookingUpTheVolumeNameIsIgnored() {
        vm
        createTwiceWhileSuspended(CompletableDeferred<Unit>().also { host.volList = it })
    }

    @Test fun aCallAfterSuccessCreatesNothingMore() {
        create()
        idle()
        create()
        idle()
        assertCreatedOnce()
    }

    @Test fun retryAfterAFailedConnectWorks() {
        vm
        connectFailure = IOException("Connection refused")
        create()
        idle()
        assertNull(vm.env.value.progress)
        assertEquals("Connection refused", vm.env.value.error)

        connectFailure = null
        create()
        idle()
        assertCreatedOnce()
    }

    @Test fun retryAfterAFailedDefineWorks() {
        host.failDefine = true
        create()
        idle()
        assertNull(vm.env.value.progress)
        assertEquals("define failed", vm.env.value.error)

        host.failDefine = false
        host.commands.clear()
        create()
        idle()
        assertCreatedOnce()
    }
}
