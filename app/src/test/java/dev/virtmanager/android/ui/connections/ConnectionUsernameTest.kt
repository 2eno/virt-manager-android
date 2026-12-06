package dev.virtmanager.android.ui.connections

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import com.jcraft.jsch.JSch
import com.jcraft.jsch.KeyPair
import dev.virtmanager.android.VirtManagerApp
import dev.virtmanager.android.data.ConnectionProfile
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream

/**
 * A new connection names no SSH user until one is typed: the form starts with an empty
 * Username field, the connection can't be saved without one, and the public key dialog opened
 * before it is typed names no user.
 */
@RunWith(RobolectricTestRunner::class)
// A tall screen, so that the whole form fits without scrolling.
@Config(sdk = [34], qualifiers = "w400dp-h2000dp", application = VirtManagerApp::class)
class ConnectionUsernameTest {
    @get:Rule val compose = createComposeRule()

    /** The text field with this label. */
    private fun field(label: String) = compose.onNode(hasSetTextAction() and hasText(label))

    @Test fun aNewConnectionHasNoUsername() {
        compose.setContent { ConnectionEditScreen(connectionId = null, onDone = {}) }
        val typed = field("Username").fetchSemanticsNode().config[SemanticsProperties.EditableText].text
        assertEquals("", typed)
    }

    @Test fun aNewConnectionIsSavedOnlyOnceAUsernameIsTyped() {
        compose.setContent { ConnectionEditScreen(connectionId = null, onDone = {}) }
        field("Host").performTextInput("kvm.example.org")
        compose.onNodeWithText("Save").assertIsNotEnabled()
        compose.onNodeWithText("Save connection").assertIsNotEnabled()
        field("Username").performTextInput("admin")
        compose.onNodeWithText("Save").assertIsEnabled()
        compose.onNodeWithText("Save connection").assertIsEnabled()
    }

    /** Pastes a private key made for the test and opens the dialog that shows its public half. */
    private fun showPublicKey() {
        // performClick doesn't select the segment under Robolectric; its click action does.
        compose.onNodeWithText("SSH key").performSemanticsAction(SemanticsActions.OnClick)
        val key = KeyPair.genKeyPair(JSch(), KeyPair.RSA, 2048)
        val pem = ByteArrayOutputStream().also { key.writePrivateKey(it) }.toString(Charsets.UTF_8.name())
        key.dispose()
        field("Private key (OpenSSH / PEM)").performTextInput(pem)
        compose.onNodeWithText("Public key").performClick()
        compose.waitUntil(30_000) {
            compose.onAllNodes(hasText("~/.ssh/authorized_keys", substring = true)).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test fun thePublicKeyShownBeforeTheUsernameIsTypedNamesNoUser() {
        compose.setContent { ConnectionEditScreen(connectionId = null, onDone = {}) }
        showPublicKey()
        compose.onNodeWithText("Append this line to ~/.ssh/authorized_keys on the host:").assertExists()
    }

    @Test fun thePublicKeyShownAfterTheUsernameIsTypedNamesTheUser() {
        compose.setContent { ConnectionEditScreen(connectionId = null, onDone = {}) }
        field("Username").performTextInput("admin")
        showPublicKey()
        compose.onNodeWithText("Append this line to ~/.ssh/authorized_keys of admin on the host:").assertExists()
    }

    @Test fun aProfileNamesNoUserByDefault() {
        assertEquals("", ConnectionProfile(name = "kvm", host = "kvm.example.org").username)
    }
}
