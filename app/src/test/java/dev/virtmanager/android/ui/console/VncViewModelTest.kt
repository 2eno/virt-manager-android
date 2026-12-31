package dev.virtmanager.android.ui.console

import android.os.Looper
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import dev.virtmanager.android.vnc.PastePlan
import dev.virtmanager.android.vnc.RfbClient
import dev.virtmanager.android.vnc.planPaste
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Reconnecting the VNC console replaces the connection attempt in progress and the client before
 * it: none of them is left running. The view model gets fake displays whose channel opens when
 * the test says so and whose streams stay silent until they are closed, like an idle VNC server.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VncViewModelTest {

    /** One stream handed out by [openDisplay], and on which thread it was first closed. */
    private class FakeDisplay : RfbClient.Transport {
        val reading = CountDownLatch(1)
        val closed = CountDownLatch(1)
        @Volatile var closedOn: Thread? = null

        override val input: InputStream = object : InputStream() {
            override fun read(): Int {
                reading.countDown()
                closed.await()
                return -1
            }
        }
        override val output: OutputStream = object : OutputStream() {
            override fun write(b: Int) = Unit
        }

        override fun close() {
            if (closedOn == null) closedOn = Thread.currentThread()
            closed.countDown()
        }

        val isOpen get() = closed.count > 0
        fun awaitClosed() = closed.await(5, TimeUnit.SECONDS)
    }

    /** The displays asked for, in order, and the gates that let each of their channels open. */
    private val displays = mutableListOf<FakeDisplay>()
    private val gates = mutableListOf<CompletableDeferred<Unit>>()

    /**
     * Opening the channel blocks until the test opens its gate, and can't be interrupted, like a
     * blocking call on IO. As SshSession.open does, a caller cancelled meanwhile gets nothing and
     * the channel is closed.
     */
    private val openDisplay: suspend (String?) -> RfbClient.Transport? = {
        val display = FakeDisplay().also { displays += it }
        val gate = CompletableDeferred<Unit>().also { gates += it }
        withContext(NonCancellable) { gate.await() }
        try {
            currentCoroutineContext().ensureActive()
        } catch (e: CancellationException) {
            display.close()
            throw e
        }
        display
    }

    private val store = ViewModelStore()

    private fun viewModel(): VncViewModel =
        ViewModelProvider(store, viewModelFactory { initializer { VncViewModel("vm", openDisplay) } })[VncViewModel::class.java]

    private fun openChannel(n: Int) {
        gates[n].complete(Unit)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @After fun leaveTheScreen() = store.clear()

    @Test fun reconnectWhileConnectingCancelsTheAttemptInProgress() {
        val vm = viewModel()
        assertEquals(1, displays.size)
        vm.reconnect(null)
        assertEquals(2, displays.size)

        // The first channel opens after the user asked to reconnect.
        openChannel(0)
        assertTrue("the replaced attempt left its channel open", displays[0].awaitClosed())
        assertNull("a replaced attempt is not a failure", vm.state.value.error)
        assertEquals("Opening tunnel…", vm.state.value.status)

        openChannel(1)
        assertEquals("Connecting to display…", vm.state.value.status)
        assertTrue(displays[1].isOpen)

        store.clear()
        assertTrue("leaving the screen left the client open", displays[1].awaitClosed())
    }

    @Test fun reconnectClosesTheClientOffTheMainThread() {
        val vm = viewModel()
        openChannel(0)
        assertNotNull(vm.client)
        // Once the client reads, it holds the stream: closing it is then up to close() alone.
        assertTrue(displays[0].reading.await(5, TimeUnit.SECONDS))
        assertTrue(displays[0].isOpen)

        vm.reconnect(null)
        assertTrue("reconnecting left the previous client open", displays[0].awaitClosed())
        // Closing an SSH channel writes to the network, which Android refuses on the main thread.
        assertNotSame(Looper.getMainLooper().thread, displays[0].closedOn)
        assertEquals("Opening tunnel…", vm.state.value.status)
    }

    @Test fun aClientStartedWhileOffScreenStartsPaused() {
        val vm = viewModel()
        // The app goes to the background while the channel opens.
        vm.pause()
        openChannel(0)
        assertTrue("a client started off screen asks for frames", vm.client!!.paused)

        vm.resume()
        assertFalse(vm.client!!.paused)
    }

    @Test fun leavingTheScreenStopsAPasteInProgress() {
        val display = ConnectedDisplay()
        val vm = ViewModelProvider(store, viewModelFactory { initializer { VncViewModel("vm") { display } } })["paste", VncViewModel::class.java]
        shadowOf(Looper.getMainLooper()).idle()
        waitUntil { vm.state.value.connected }

        val before = display.bytesSent
        vm.paste(planPaste("x".repeat(1000)) as PastePlan.Keys)
        waitUntil { display.bytesSent > before + 32 }
        assertTrue(vm.state.value.pasting)

        vm.pause() // what the screen does when it is stopped or left
        waitUntil { !vm.state.value.pasting }
        Thread.sleep(100) // lets the writer thread finish what was queued
        val stopped = display.bytesSent
        Thread.sleep(200)
        assertEquals(stopped, display.bytesSent)
    }

    private fun waitUntil(condition: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition()) {
            assertTrue("timed out", System.nanoTime() < end)
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
    }
}
