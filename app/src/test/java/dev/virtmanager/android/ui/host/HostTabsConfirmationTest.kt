package dev.virtmanager.android.ui.host

import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.virtmanager.android.libvirt.CommandRunner
import dev.virtmanager.android.libvirt.ExecResult
import dev.virtmanager.android.libvirt.StoragePool
import dev.virtmanager.android.libvirt.StorageVolume
import dev.virtmanager.android.libvirt.VirshClient
import dev.virtmanager.android.libvirt.VirtualNetwork
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The host's Networks and Storage tabs ask before running a virsh call that can cut running
 * VMs off (`net-destroy`, `pool-destroy`) or can't be undone (`vol-delete`), and run the harmless
 * ones (start, refresh, autostart) at once. The tabs' lists are rendered without a view model;
 * each action they ask for is then run against a fake host that only records the commands it
 * receives.
 */
@RunWith(RobolectricTestRunner::class)
// A tall screen, so that every card of a test fits without scrolling.
@Config(sdk = [34], qualifiers = "w400dp-h860dp")
class HostTabsConfirmationTest {
    @get:Rule val compose = createComposeRule()

    /**
     * The actions the list asked for, with the network or pool they target.
     */
    private val requested = mutableListOf<Pair<String, suspend VirshClient.() -> Unit>>()
    private val record: (String, suspend VirshClient.() -> Unit) -> Unit = { name, action -> requested += name to action }

    /**
     * Runs the actions asked for so far on a fake host and returns the commands it received.
     */
    private fun commandsSent(): List<String> {
        val sent = mutableListOf<String>()
        val host = CommandRunner { command, _ -> sent += command; ExecResult(0, "", "") }
        val virsh = VirshClient(host, "qemu:///system")
        runBlocking { for ((_, action) in requested) virsh.action() }
        return sent
    }

    /** A button inside the confirmation dialog. */
    private fun inDialog(text: String): SemanticsMatcher = hasText(text) and hasAnyAncestor(isDialog())

    /** A button on the card itself, outside any dialog. */
    private fun onCard(text: String): SemanticsMatcher = hasText(text) and !hasAnyAncestor(isDialog())

    /** Fails if a dialog is shown. */
    private fun assertNoDialog() = compose.onNode(isDialog()).assertDoesNotExist()

    private val activeNetwork = VirtualNetwork("default", active = true, autostart = true, persistent = true)
    private val inactiveNetwork = VirtualNetwork("isolated", active = false, autostart = false, persistent = true)
    private val transientNetwork = VirtualNetwork("temp", active = true, autostart = false, persistent = false)

    private fun pool(name: String, state: String, persistent: Boolean = true) = StoragePool(
        name, state, autostart = true, persistent = persistent,
        capacity = "100.00 GiB", allocation = "10.00 GiB", available = "90.00 GiB",
    )
    private val volume = StorageVolume("disk.qcow2", "/var/lib/libvirt/images/disk.qcow2", "file", "20.00 GiB", "2.00 GiB")

    // --- Networks ---------------------------------------------------------------------------

    @Test fun stoppingANetworkAsksFirstAndCancelLeavesItRunning() {
        compose.setContent { NetworksList(listOf(activeNetwork to null), onAction = record) }

        compose.onNode(onCard("Stop")).performClick()
        compose.onNodeWithText("Stop network \"default\"?").assertIsDisplayed()
        assertTrue("nothing may run before the user confirms", requested.isEmpty())

        compose.onNode(inDialog("Cancel")).performClick()
        assertNoDialog()
        assertTrue("cancelling must not run anything", requested.isEmpty())
    }

    @Test fun confirmingStopsTheNetwork() {
        compose.setContent { NetworksList(listOf(activeNetwork to null), onAction = record) }

        compose.onNode(onCard("Stop")).performClick()
        compose.onNodeWithText("Stop network \"default\"?").assertIsDisplayed()
        compose.onNode(inDialog("Stop")).performClick()

        assertNoDialog()
        assertEquals(listOf("default"), requested.map { it.first })
        assertEquals(1, commandsSent().count { it.endsWith("net-destroy default") })
    }

    @Test fun stoppingATransientNetworkWarnsItCantBeStartedAgain() {
        compose.setContent { NetworksList(listOf(transientNetwork to null), onAction = record) }

        compose.onNode(onCard("Stop")).performClick()

        compose.onNodeWithText(CANT_START_AGAIN, substring = true).assertIsDisplayed()
    }

    @Test fun startingANetworkActsAtOnce() {
        compose.setContent { NetworksList(listOf(inactiveNetwork to null), onAction = record) }

        compose.onNode(onCard("Start")).performClick()

        assertNoDialog()
        assertEquals(listOf("isolated"), requested.map { it.first })
        assertEquals(1, commandsSent().count { it.endsWith("net-start isolated") })
    }

    @Test fun theAutostartSwitchActsAtOnce() {
        compose.setContent { NetworksList(listOf(activeNetwork to null), onAction = record) }

        compose.onNodeWithText("Autostart").performClick()

        assertNoDialog()
        assertEquals(listOf("default"), requested.map { it.first })
        assertEquals(1, commandsSent().count { it.endsWith("net-autostart --disable default") })
    }

    /**
     * Only a transient network gets the "can't be started again" warning.
     */
    @Test fun theNetworkMessageWarnsOnlyAboutTransientNetworks() {
        assertFalse(stopNetworkMessage(activeNetwork).contains(CANT_START_AGAIN))
        assertTrue(stopNetworkMessage(transientNetwork).contains(CANT_START_AGAIN))
    }

    // --- Storage pools ----------------------------------------------------------------------

    @Test fun stoppingAPoolAsksFirstAndCancelLeavesItRunning() {
        compose.setContent { PoolsList(listOf(pool("images", "running")), emptyMap(), onLoadVolumes = {}, onAction = record) }

        compose.onNode(onCard("Stop")).performClick()
        compose.onNodeWithText("Stop pool \"images\"?").assertIsDisplayed()
        assertTrue("nothing may run before the user confirms", requested.isEmpty())

        compose.onNode(inDialog("Cancel")).performClick()
        assertNoDialog()
        assertTrue("cancelling must not run anything", requested.isEmpty())
    }

    @Test fun confirmingStopsThePool() {
        compose.setContent { PoolsList(listOf(pool("images", "running")), emptyMap(), onLoadVolumes = {}, onAction = record) }

        compose.onNode(onCard("Stop")).performClick()
        compose.onNodeWithText("Stop pool \"images\"?").assertIsDisplayed()
        compose.onNode(inDialog("Stop")).performClick()

        assertNoDialog()
        assertEquals(listOf("images"), requested.map { it.first })
        assertEquals(1, commandsSent().count { it.endsWith("pool-destroy images") })
    }

    @Test fun stoppingATransientPoolWarnsItCantBeStartedAgain() {
        compose.setContent {
            PoolsList(listOf(pool("scratch", "running", persistent = false)), emptyMap(), onLoadVolumes = {}, onAction = record)
        }

        compose.onNode(onCard("Stop")).performClick()

        compose.onNodeWithText(CANT_START_AGAIN, substring = true).assertIsDisplayed()
    }

    @Test fun refreshingAndStartingAPoolActAtOnce() {
        compose.setContent {
            PoolsList(listOf(pool("images", "running"), pool("backup", "inactive")), emptyMap(), onLoadVolumes = {}, onAction = record)
        }

        compose.onNode(onCard("Refresh")).performClick()
        compose.onNode(onCard("Start")).performClick()

        assertNoDialog()
        assertEquals(listOf("images", "backup"), requested.map { it.first })
        val sent = commandsSent()
        assertEquals(1, sent.count { it.endsWith("pool-refresh images") })
        assertEquals(1, sent.count { it.endsWith("pool-start backup") })
    }

    /**
     * Deleting a volume was already confirmed; this guards it through the list's new
     * parameters (volumes and their loader).
     */
    @Test fun deletingAVolumeAsksFirst() {
        val loaded = mutableListOf<String>()
        compose.setContent {
            PoolsList(
                listOf(pool("images", "running")),
                mapOf("images" to listOf(volume)),
                onLoadVolumes = { loaded += it },
                onAction = record,
            )
        }

        compose.onNode(onCard("Volumes")).performClick()
        assertEquals(listOf("images"), loaded)
        compose.onNodeWithContentDescription("Delete volume").performClick()
        compose.onNodeWithText("Delete volume?").assertIsDisplayed()
        assertTrue("nothing may run before the user confirms", requested.isEmpty())

        compose.onNode(inDialog("Delete")).performClick()

        assertNoDialog()
        assertEquals(listOf("images"), requested.map { it.first })
        assertEquals(1, commandsSent().count { it.endsWith("vol-delete --pool images disk.qcow2") })
    }

    /**
     * Only a transient pool gets the "can't be started again" warning.
     */
    @Test fun thePoolMessageWarnsOnlyAboutTransientPools() {
        assertFalse(stopPoolMessage(pool("images", "running")).contains(CANT_START_AGAIN))
        assertTrue(stopPoolMessage(pool("scratch", "running", persistent = false)).contains(CANT_START_AGAIN))
    }

    private companion object {
        /**
         * The part of the warning that matters to the user, shown only for a transient network
         * or pool.
         */
        const val CANT_START_AGAIN = "can't be started again"
    }
}
