package dev.virtmanager.android.ui.vm

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.virtmanager.android.libvirt.VirshClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The Cancel installation dialog lists the VM's disk images, checked, before anything is deleted,
 * and confirms with the ones left checked. Images another VM uses, or may use, start unchecked.
 * The page opening it, which looks the images up first, needs a host: `RealHostWizardTest` covers
 * it.
 */
@RunWith(RobolectricTestRunner::class)
// A tall screen, so that the whole list fits without scrolling.
@Config(sdk = [34], qualifiers = "w400dp-h2000dp")
class CancelInstallationDialogTest {
    @get:Rule val compose = createComposeRule()

    private val created = VirshClient.DiskCandidate("vda", "/var/lib/libvirt/images/new-vm.qcow2", sharedWith = emptyList())
    private val added = VirshClient.DiskCandidate("vdb", "/var/lib/libvirt/images/new-vm-1.qcow2", sharedWith = emptyList())
    private val shared = VirshClient.DiskCandidate("vdc", "/var/lib/libvirt/images/base.qcow2", sharedWith = listOf("template"))
    private val unchecked = VirshClient.DiskCandidate(
        "vdd", "/srv/images/data.qcow2", sharedWith = emptyList(), maybeSharedWith = listOf("other"),
    )

    /** The paths the dialog was confirmed with; null until it is confirmed. */
    private var confirmed: List<String>? = null

    private fun show(disks: List<VirshClient.DiskCandidate>?) = compose.setContent {
        CancelInstallationDialog(
            name = "new-vm",
            running = false,
            candidates = disks?.let { VirshClient.DeletionCandidates(it) },
            lookupError = null,
            onConfirm = { confirmed = it },
            onDismiss = {},
        )
    }

    /** The checkbox line of a disk image. */
    private fun line(d: VirshClient.DiskCandidate) = compose.onNodeWithText("${d.target}: ${d.path}")

    /** The confirm button; the title ends with a question mark. */
    private fun confirmButton() = compose.onNodeWithText("Cancel installation")

    @Test fun theDiskImagesAreListedBeforeAnythingIsDeleted() {
        show(listOf(created, added))
        compose.onNodeWithText("Cancel installation?").assertIsDisplayed()
        line(created).assertIsDisplayed()
        line(added).assertIsDisplayed()
        assertNull(confirmed)
    }

    @Test fun theVmsImagesStartCheckedAndAreDeletedOnConfirm() {
        show(listOf(created, added))
        line(created).assertIsOn()
        line(added).assertIsOn()
        confirmButton().performClick()
        assertEquals(listOf(created.path, added.path), confirmed)
    }

    @Test fun imagesAnotherVmUsesOrMayUseStartUncheckedAndAreKept() {
        show(listOf(created, shared, unchecked))
        line(shared).assertIsOff()
        line(unchecked).assertIsOff()
        compose.onNodeWithText("Also used by template", substring = true).assertIsDisplayed()
        compose.onNodeWithText("May also be used by other", substring = true).assertIsDisplayed()
        confirmButton().performClick()
        assertEquals(listOf(created.path), confirmed)
    }

    @Test fun anImageUncheckedInTheListIsKept() {
        show(listOf(created, added))
        line(added).performClick()
        line(added).assertIsOff()
        confirmButton().performClick()
        assertEquals(listOf(created.path), confirmed)
    }

    @Test fun nothingCanBeConfirmedBeforeTheImagesAreListed() {
        show(null)
        compose.onNodeWithText("Looking up disks", substring = true).assertIsDisplayed()
        confirmButton().assertIsNotEnabled()
    }
}
