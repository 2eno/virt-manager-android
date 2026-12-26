package dev.virtmanager.android.ui.connections

import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import dev.virtmanager.android.VirtManagerApp
import dev.virtmanager.android.data.AuthMethod
import dev.virtmanager.android.data.ConnectionProfile
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The connection form says which saved credential can no longer be decrypted, and saving another
 * change keeps its ciphertext. The credentials here are not valid ciphertext, so that decrypting
 * them fails with any Keystore.
 */
@RunWith(RobolectricTestRunner::class)
// A tall screen, so that the whole form fits without scrolling.
@Config(sdk = [34], qualifiers = "w400dp-h2000dp", application = VirtManagerApp::class)
class UnreadableCredentialHintTest {
    @get:Rule val compose = createComposeRule()
    private val app get() = ApplicationProvider.getApplicationContext<VirtManagerApp>()
    private var done = false

    /** The store outlives a test: other classes expect it without connections. */
    @After fun deleteProfiles() = runBlocking {
        app.repository.connections.first().orEmpty().forEach { app.repository.delete(it.id) }
    }

    private fun field(label: String) = compose.onNode(hasSetTextAction() and hasText(label))

    private val passwordProfile = ConnectionProfile(
        name = "kvm", host = "kvm.example.org", username = "admin", encryptedPassword = "unreadable",
    )

    /** Opens the form for [profile] and waits until it is loaded. */
    private fun edit(profile: ConnectionProfile) {
        runBlocking { app.repository.upsert(profile) }
        compose.setContent { ConnectionEditScreen(connectionId = profile.id, onDone = { done = true }) }
        compose.waitUntil(10_000) {
            compose.onAllNodes(hasSetTextAction() and hasText("kvm.example.org")).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun waitForText(text: String) = compose.waitUntil("\"$text\" is shown", 10_000) {
        compose.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty()
    }

    @Test fun anUnreadablePasswordIsExplainedUntilANewOneIsTyped() {
        edit(passwordProfile)
        val hint = "The saved password can't be read"
        waitForText(hint)
        field("Password").performTextInput("new")
        compose.onNode(hasText(hint, substring = true)).assertDoesNotExist()
    }

    @Test fun anUnreadableKeyAndPassphraseAreExplained() {
        edit(
            passwordProfile.copy(
                authMethod = AuthMethod.KEY, encryptedPassword = null,
                encryptedPrivateKey = "unreadable", encryptedKeyPassphrase = "unreadable",
            ),
        )
        waitForText("The saved private key can't be read")
        waitForText("The saved key passphrase can't be read")
    }

    @Test fun savingAnotherChangeKeepsTheUnreadablePassword() {
        edit(passwordProfile)
        compose.waitUntil(10_000) {
            runCatching { compose.onNodeWithText("Save").assertIsEnabled() }.isSuccess
        }
        field("Display name (optional)").performTextReplacement("renamed")
        compose.onNodeWithText("Save").performClick()
        compose.waitUntil(10_000) {
            compose.waitForIdle() // runs what the form posted to the main looper
            done
        }
        assertEquals(passwordProfile.copy(name = "renamed"), runBlocking { app.repository.get(passwordProfile.id) })
    }
}
