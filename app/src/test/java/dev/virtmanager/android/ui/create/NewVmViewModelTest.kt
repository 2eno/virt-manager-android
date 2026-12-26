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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Creating only once despite repeated taps, and reporting host listings that fail while loading. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NewVmViewModelTest {

    private class FakeHost : CommandRunner {
        val commands = mutableListOf<String>()
        /** While set, `vol-list`, the first host call of a creation, waits for it. */
        var volList: CompletableDeferred<Unit>? = null
        var failDefine = false
        /** Commands containing one of these fail. */
        val failing = mutableSetOf<String>()
        /** Output of successful commands containing the key. */
        val output = mutableMapOf<String, String>()

        override suspend fun run(command: String, stdin: String?): ExecResult {
            commands += command
            if (failing.any { it in command }) return ExecResult(1, "", "error: permission denied\n")
            output.entries.firstOrNull { it.key in command }?.let { return ExecResult(0, it.value, "") }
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

    private fun listOnePool() {
        host.output["pool-list"] = " Name     State     Autostart\n------------------------------\n images   running   yes\n"
    }

    private fun retry() {
        vm.retry()
        idle()
    }

    @Test fun aFailedPoolListIsShownAndRetryFillsThePools() {
        listOnePool()
        host.failing += "pool-list"
        assertEquals("permission denied", vm.env.value.poolError)
        assertEquals("permission denied", vm.env.value.isoError) // ISO images are searched in the pools
        assertNull("the rest of the wizard still loads", vm.env.value.error)
        assertNull(vm.env.value.networkError)

        host.failing.clear()
        retry()
        assertEquals(listOf("images"), vm.env.value.pools.map { it.name })
        assertNull(vm.env.value.poolError)
        assertNull(vm.env.value.isoError)
        assertFalse(vm.env.value.loading)
    }

    @Test fun createWhileARetryIsLoadingIsIgnored() {
        host.failing += "net-list"
        assertEquals("permission denied", vm.env.value.networkError)

        host.failing.clear()
        val gate = CompletableDeferred<Unit>().also { connectGate = it }
        retry()
        create()
        gate.complete(Unit)
        idle()
        assertEquals(host.commands.toString(), 0, host.count("vol-create-as"))
        assertEquals(host.commands.toString(), 0, host.count(" define "))
        assertNull(vm.env.value.created)
        assertNull(vm.env.value.networkError)

        create()
        idle()
        assertCreatedOnce()
    }

    @Test fun aFailedNetworkListIsShown() {
        host.failing += "net-list"
        assertEquals("permission denied", vm.env.value.networkError)
        assertNull(vm.env.value.poolError)
    }

    @Test fun aFailedVolumeListIsShown() {
        listOnePool()
        host.failing += "vol-list"
        assertEquals("permission denied", vm.env.value.isoError)
        assertNull(vm.env.value.poolError)
    }

    @Test fun emptyListingsAreNotErrors() {
        assertFalse(vm.env.value.loading)
        assertNull(vm.env.value.poolError)
        assertNull(vm.env.value.networkError)
        assertNull(vm.env.value.isoError)
    }
}
