package dev.virtmanager.android.ui.connections

import android.net.Uri
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.core.app.ActivityOptionsCompat
import androidx.test.core.app.ApplicationProvider
import dev.virtmanager.android.VirtManagerApp
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/** The connection form's *Import* button reads the picked file, and refuses one that is not a key. */
@RunWith(RobolectricTestRunner::class)
// A tall screen, so that the whole form fits without scrolling.
@Config(sdk = [34], qualifiers = "w400dp-h2000dp", application = VirtManagerApp::class)
class ImportKeyTest {
    @get:Rule val compose = createComposeRule()
    @get:Rule val tmp = TemporaryFolder()

    private val key = "-----BEGIN OPENSSH PRIVATE KEY-----\nb3BlbnNzaC1rZXktdjEAAAAA\n-----END OPENSSH PRIVATE KEY-----\n"

    private fun import(file: File, waitFor: String): String = import(Uri.fromFile(file), waitFor)

    /** Opens the form, picks [uri] with *Import* and returns the private key field's text. */
    private fun import(uri: Uri, waitFor: String): String {
        // Stands in for the system file picker: every launch picks [uri].
        val registry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
                dispatchResult(requestCode, uri)
            }
        }
        val owner = object : ActivityResultRegistryOwner { override val activityResultRegistry = registry }
        compose.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                ConnectionEditScreen(connectionId = null, onDone = {})
            }
        }
        // performClick doesn't select the segment under Robolectric; its click action does.
        compose.onNodeWithText("SSH key").performSemanticsAction(SemanticsActions.OnClick)
        compose.onNodeWithText("Import").performClick()
        compose.waitUntil(10_000) { compose.onAllNodes(hasText(waitFor, substring = true)).fetchSemanticsNodes().isNotEmpty() }
        // The field masks the key until it is shown. Read through single(): a failing onNode
        // would print the node, the unmasked key included.
        compose.onNodeWithContentDescription("Show").performClick()
        return compose.onAllNodes(hasSetTextAction() and hasText("Private key (OpenSSH / PEM)"))
            .fetchSemanticsNodes().single().config[SemanticsProperties.EditableText].text
    }

    @Test fun aKeyFileFillsInTheKey() {
        val file = tmp.newFile("id_ed25519").apply { writeText(key) }
        // The field is masked, so wait for the Public key button that a key brings.
        assertEquals(key, import(file, waitFor = "Public key"))
    }

    @Test fun aLargeFileShowsAnErrorAndLeavesTheFieldAlone() {
        val file = tmp.newFile("disk.iso").apply { writeBytes(ByteArray(8 * 1024 * 1024)) }
        assertEquals("", import(file, waitFor = "larger than 64 KiB"))
    }

    @Test fun aBinaryFileShowsAnError() {
        val file = tmp.newFile("photo.jpg").apply { writeBytes(byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0xe0.toByte())) }
        assertEquals("", import(file, waitFor = "not a text file"))
    }

    /** Picks a document whose provider fails to open it with [failure]. */
    private fun importFailingWith(failure: Exception): String {
        val uri = Uri.parse("content://dev.virtmanager.test/key")
        val resolver = ApplicationProvider.getApplicationContext<VirtManagerApp>().contentResolver
        shadowOf(resolver).registerInputStreamSupplier(uri) { throw failure }
        return import(uri, waitFor = "Could not read the file")
    }

    // The provider's own IllegalArgumentException is not a message about the key.
    @Test fun aProviderErrorWithoutAMessageShowsAnError() {
        assertEquals("", importFailingWith(IllegalArgumentException()))
    }

    @Test fun aProviderErrorDoesNotShowItsRawMessage() {
        assertEquals("", importFailingWith(IllegalArgumentException("Unknown URI")))
    }
}
