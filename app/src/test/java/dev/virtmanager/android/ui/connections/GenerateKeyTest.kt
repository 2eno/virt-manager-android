package dev.virtmanager.android.ui.connections

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import dev.virtmanager.android.VirtManagerApp
import dev.virtmanager.android.ssh.SshCrypto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The connection form's *Generate* button fills in a new private key and shows the public key
 * line to append to authorized_keys, the one that key's public half gives.
 */
@RunWith(RobolectricTestRunner::class)
// A tall screen, so that the whole form fits without scrolling.
@Config(sdk = [34], qualifiers = "w400dp-h2000dp", application = VirtManagerApp::class)
class GenerateKeyTest {
    @get:Rule val compose = createComposeRule()

    @Test fun generateFillsInAKeyAndShowsItsPublicKey() {
        compose.setContent { ConnectionEditScreen(connectionId = null, onDone = {}) }
        // performClick doesn't select the segment under Robolectric; its click action does.
        compose.onNodeWithText("SSH key").performSemanticsAction(SemanticsActions.OnClick)
        compose.onNodeWithText("Generate").performClick()
        val shownLine = hasText("ssh-ed25519 ", substring = true)
        compose.waitUntil(30_000) { compose.onAllNodes(shownLine).fetchSemanticsNodes().isNotEmpty() }
        val shown = compose.onNode(shownLine).fetchSemanticsNode().config[SemanticsProperties.Text]
            .joinToString("") { it.text }
        assertTrue(shown, shown.endsWith(" virt-manager-android"))

        // The field masks the key until it is shown. Read through single(): a failing onNode
        // would print the node, the unmasked key included.
        compose.onNodeWithText("Close").performClick()
        compose.onNodeWithContentDescription("Show").performClick()
        val privateKey = compose.onAllNodes(hasSetTextAction() and hasText("Private key (OpenSSH / PEM)"))
            .fetchSemanticsNodes().single().config[SemanticsProperties.EditableText].text
        assertTrue(privateKey.startsWith("-----BEGIN OPENSSH PRIVATE KEY-----\n"))
        assertEquals(shown, SshCrypto.publicKeyFor(privateKey, "", "virt-manager-android"))
    }
}
