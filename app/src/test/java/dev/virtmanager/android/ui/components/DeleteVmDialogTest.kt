package dev.virtmanager.android.ui.components

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.virtmanager.android.libvirt.VirshClient
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The Delete VM dialog names the files that couldn't be looked up instead of hiding them. */
@RunWith(RobolectricTestRunner::class)
// A tall screen, so that the whole list fits without scrolling.
@Config(sdk = [34], qualifiers = "w400dp-h2000dp")
class DeleteVmDialogTest {
    @get:Rule val compose = createComposeRule()

    private val disk = VirshClient.DiskCandidate("vda", "/pool/web.qcow2", sharedWith = emptyList())
    private val volume = VirshClient.UnresolvedFiles("vdb: fast/data.qcow2", "storage pool 'fast' is not active")
    private val snapshot = VirshClient.UnresolvedFiles("snapshot s1", null)

    /** The paths the dialog was confirmed with; null until it is confirmed. */
    private var confirmed: List<String>? = null

    private fun show(candidates: VirshClient.DeletionCandidates) = compose.setContent {
        DeleteVmDialog(name = "web", running = false, candidates = candidates, onConfirm = { confirmed = it }, onDismiss = {})
    }

    private fun text(part: String) = compose.onNodeWithText(part, substring = true)

    private fun assertWarningShown() {
        text("couldn't be looked up and will be kept").assertIsDisplayed()
        text("vdb: fast/data.qcow2").assertIsDisplayed()
        text("storage pool 'fast' is not active").assertIsDisplayed()
        text("snapshot s1").assertIsDisplayed()
    }

    @Test fun onlyUnresolvedFilesShowTheWarningInsteadOfNoDiskImages() {
        show(VirshClient.DeletionCandidates(unresolved = listOf(volume, snapshot)))
        assertWarningShown()
        text("no disk images").assertDoesNotExist()
        compose.onAllNodes(isToggleable()).assertCountEquals(0)
        // Deleting the definition stays possible.
        compose.onNodeWithText("Delete").performClick()
        assertEquals(emptyList<String>(), confirmed)
    }

    @Test fun unresolvedFilesAreShownWithTheDisksOffered() {
        show(VirshClient.DeletionCandidates(listOf(disk), listOf(volume, snapshot)))
        assertWarningShown()
        compose.onNodeWithText("Delete associated storage files").performClick()
        assertWarningShown()
        compose.onNodeWithText("Delete").performClick()
        assertEquals(listOf(disk.path), confirmed)
    }

    @Test fun aVmWithoutDisksSaysSo() {
        show(VirshClient.DeletionCandidates())
        text("no disk images").assertIsDisplayed()
        text("couldn't be looked up").assertDoesNotExist()
    }
}
