package dev.virtmanager.android.ui.console

import android.content.ClipData
import android.content.ClipboardManager
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import dev.virtmanager.android.vnc.RfbClient
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch

/**
 * The console screen stops the display while the app is stopped (in the background, screen off)
 * and starts it again when the app comes back.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VncScreenTest {
    // The compose rule, not shadowOf(mainLooper).idle(): the connecting spinner animates forever,
    // and only the rule's clock lets the screen go idle.
    private val compose = createAndroidComposeRule<ComponentActivity>()

    /** A display reached at once, whose stream stays silent until it is closed, like an idle VNC server. */
    private val display = object : RfbClient.Transport {
        private val closed = CountDownLatch(1)
        override val input: InputStream = object : InputStream() {
            override fun read(): Int {
                closed.await()
                return -1
            }
        }
        override val output: OutputStream = OutputStream.nullOutputStream()
        override fun close() = closed.countDown()
    }

    private val store = ViewModelStore()

    // The store is cleared once the screen is gone: a recomposition would otherwise find it empty
    // and create a real view model, which connects to a host.
    @get:Rule val rules: RuleChain = RuleChain
        .outerRule(object : ExternalResource() { override fun after() = store.clear() })
        .around(compose)

    @Test fun theDisplayIsPausedWhileTheAppIsStopped() {
        // Stored under the key VncScreen looks its view model up by, so the screen gets this one.
        val vm = ViewModelProvider(store, viewModelFactory { initializer { VncViewModel("vm") { display } } })["vnc-c-vm", VncViewModel::class.java]
        val owner = object : ViewModelStoreOwner { override val viewModelStore = store }
        compose.setContent {
            CompositionLocalProvider(LocalViewModelStoreOwner provides owner) { VncScreen("c", "vm", onBack = {}) }
        }
        compose.waitForIdle()
        val client = vm.client!!

        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        assertTrue("the display kept asking for frames in the background", client.paused)

        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        assertFalse(client.paused)
    }

    private fun openScreen(transport: RfbClient.Transport): VncViewModel {
        val vm = ViewModelProvider(store, viewModelFactory { initializer { VncViewModel("vm") { transport } } })["vnc-c-vm", VncViewModel::class.java]
        val owner = object : ViewModelStoreOwner { override val viewModelStore = store }
        compose.setContent {
            CompositionLocalProvider(LocalViewModelStoreOwner provides owner) { VncScreen("c", "vm", onBack = {}) }
        }
        return vm
    }

    private fun copy(text: String) = compose.activity.getSystemService(ClipboardManager::class.java)
        .setPrimaryClip(ClipData.newPlainText("", text))

    @Test fun pasteIsDisabledUntilConnected() {
        openScreen(display) // never gets past the greeting
        compose.onNodeWithContentDescription("More").performClick()
        compose.onNodeWithText("Paste text").assertIsNotEnabled()
    }

    @Test fun multiLineTextAsksForConfirmationWithoutShowingIt() {
        val connected = ConnectedDisplay()
        val vm = openScreen(connected)
        compose.waitUntil(5_000) { vm.state.value.connected }
        copy("secret\r\nsecret")

        compose.onNodeWithContentDescription("More").performClick()
        compose.onNodeWithText("Paste text").assertIsEnabled().performClick()
        compose.waitForIdle()

        compose.onNodeWithText("13 characters", substring = true).assertExists()
        compose.onNodeWithText("secret", substring = true).assertDoesNotExist()
        val before = connected.bytesSent
        compose.onNodeWithText("Paste").performClick()
        // 13 characters, each a press and a release of 8 bytes.
        compose.waitUntil(5_000) { connected.bytesSent >= before + 13 * 16 }
    }
}
