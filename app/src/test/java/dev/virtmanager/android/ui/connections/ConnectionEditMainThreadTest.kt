package dev.virtmanager.android.ui.connections

import android.os.Looper
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import dev.virtmanager.android.VirtManagerApp
import dev.virtmanager.android.ssh.SshCrypto
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArraySet

/**
 * What the connection form sets after its background work (making a key, reading the public half
 * of a pasted one) is set on the main thread.
 *
 * Under this test rule, whose dispatcher is unconfined, the form's coroutines used to resume on the
 * worker thread that did the work: the state was set there, and the public key dialog was at times
 * composed there, which fails with "Can't create handler inside thread ... that has not called
 * Looper.prepare()". Each test records the threads that write state, and sleeps after the click so
 * that the work ends while the test thread runs no frame: a coroutine resumed during a frame is run
 * later on the test thread, and the test would not see the worker thread.
 */
@RunWith(RobolectricTestRunner::class)
// A tall screen, so that the whole form fits without scrolling.
@Config(sdk = [34], qualifiers = "w400dp-h2000dp", application = VirtManagerApp::class)
class ConnectionEditMainThreadTest {
    @get:Rule val compose = createComposeRule()

    /** The text field with this label. */
    private fun field(label: String) = compose.onNode(hasSetTextAction() and hasText(label))

    /**
     * Shows the key form, runs [actions] on it, and returns the names of the threads other than
     * the main one that wrote state meanwhile.
     */
    private fun otherThreadsWritingState(actions: () -> Unit): List<String> {
        val main = Looper.getMainLooper().thread
        val others = CopyOnWriteArraySet<Thread>()
        val observer = Snapshot.registerGlobalWriteObserver {
            Thread.currentThread().takeIf { it !== main }?.let { others += it }
        }
        try {
            compose.setContent { ConnectionEditScreen(connectionId = null, onDone = {}) }
            // performClick doesn't select the segment under Robolectric; its click action does.
            compose.onNodeWithText("SSH key").performSemanticsAction(SemanticsActions.OnClick)
            actions()
        } finally {
            observer.dispose()
        }
        return others.map { it.name }
    }

    /** Waits until the public key dialog shows [text]. */
    private fun waitForDialogWith(text: String) = compose.waitUntil(30_000) {
        compose.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty()
    }

    @Test fun aGeneratedKeyIsSetOnTheMainThread() {
        val others = otherThreadsWritingState {
            compose.onNodeWithText("Generate").performClick()
            Thread.sleep(1000)
            waitForDialogWith("ssh-ed25519 ")
        }
        assertEquals(emptyList<String>(), others)
    }

    @Test fun thePublicKeyOfAPastedKeyIsSetOnTheMainThread() {
        val others = otherThreadsWritingState {
            field("Private key (OpenSSH / PEM)").performTextInput(SshCrypto.generateEd25519("test").privateKeyPem)
            compose.onNodeWithText("Public key").performClick()
            Thread.sleep(1000)
            waitForDialogWith("~/.ssh/authorized_keys")
        }
        assertEquals(emptyList<String>(), others)
    }
}
