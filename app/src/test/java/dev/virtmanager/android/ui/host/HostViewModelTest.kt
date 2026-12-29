package dev.virtmanager.android.ui.host

import android.os.Looper
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.viewModelScope
import dev.virtmanager.android.VirtManagerApp
import dev.virtmanager.android.libvirt.CommandRunner
import dev.virtmanager.android.libvirt.DomainState
import dev.virtmanager.android.libvirt.DomainStats
import dev.virtmanager.android.libvirt.ExecResult
import dev.virtmanager.android.libvirt.VirshClient
import dev.virtmanager.android.ui.components.DomainAction
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** A VM runs one lifecycle action at a time: the list offers none, and none starts, while busy. */
@RunWith(RobolectricTestRunner::class)
// A tall screen, so that the whole menu fits without scrolling.
@Config(sdk = [34], qualifiers = "w400dp-h860dp")
class HostViewModelTest {
    @get:Rule val compose = createComposeRule()

    private val host = CommandRunner { _, _ -> ExecResult(0, "", "") }

    private val vm by lazy {
        HostViewModel(RuntimeEnvironment.getApplication() as VirtManagerApp, "id") {
            VirshClient(host, "qemu:///system")
        }.also { idle() }
    }

    /** The VMs for which an action reached [VirshClient]. */
    private val started = mutableListOf<String>()

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    /** An action that runs until [until] completes. */
    private fun act(name: String, until: CompletableDeferred<Unit>) {
        vm.domainAction(name, "Action") {
            started += it
            until.await()
        }
        idle()
    }

    @Test fun aSecondActionForABusyVmDoesNotReachVirshClient() {
        val first = CompletableDeferred<Unit>()
        act("vm", first)
        act("vm", CompletableDeferred(Unit))

        assertEquals(listOf("vm"), started)
        assertTrue("the first action is still running", "vm" in vm.state.value.busy)

        first.complete(Unit)
        idle()
        assertTrue(vm.state.value.busy.isEmpty())
    }

    @Test fun anotherVmIsNotBlocked() {
        act("a", CompletableDeferred())
        act("b", CompletableDeferred())

        assertEquals(listOf("a", "b"), started)
    }

    @Test fun theNextActionRunsOnceTheFirstHasFinished() {
        act("vm", CompletableDeferred(Unit))
        act("vm", CompletableDeferred(Unit))

        assertEquals(listOf("vm", "vm"), started)
    }

    @Test fun aStartedActionFinishesWhenThePageIsLeft() {
        val release = CompletableDeferred<Unit>()
        var finished = false
        vm.domainAction("vm", "Start") {
            release.await()
            finished = true
        }
        idle()
        vm.viewModelScope.cancel()
        idle()
        release.complete(Unit)
        idle()

        assertTrue(finished)
    }

    private fun openMenu(busy: Boolean) {
        val domain = DomainStats(
            "vm", DomainState.RUNNING, null, null, null, null, null, null, null, null, emptyList(), emptyList(),
        )
        val state = HostUiState(loading = false, domains = listOf(domain), busy = if (busy) setOf("vm") else emptySet())
        compose.setContent { MachinesTab(state, vm, onOpenVm = {}, onConsole = {}) }
        compose.onNodeWithContentDescription("More").performClick()
    }

    @Test fun theMenuOffersNoLifecycleActionWhileTheVmIsBusy() {
        openMenu(busy = true)

        DomainAction.availableFor(DomainState.RUNNING).forEach {
            compose.onNodeWithText(it.label).assertIsNotEnabled()
        }
    }

    @Test fun theMenuOffersTheLifecycleActionsOfAnIdleVm() {
        openMenu(busy = false)

        DomainAction.availableFor(DomainState.RUNNING).forEach {
            compose.onNodeWithText(it.label).assertIsEnabled()
        }
    }
}
