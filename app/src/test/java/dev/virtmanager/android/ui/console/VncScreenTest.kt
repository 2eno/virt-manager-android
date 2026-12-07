package dev.virtmanager.android.ui.console

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createAndroidComposeRule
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
}
