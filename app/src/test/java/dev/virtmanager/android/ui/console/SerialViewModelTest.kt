package dev.virtmanager.android.ui.console

import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.JSchException
import dev.virtmanager.android.VirtManagerApp
import dev.virtmanager.android.ssh.openPtyChannel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The serial console's channel counts against the server's MaxSessions: it is closed exactly
 * once, and never on the thread that leaves the console (the main thread, where Android refuses
 * network writes).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SerialViewModelTest {

    /** A channel that connects when the test says so and stays silent until it is disconnected. */
    private class FakeChannel(private val failure: Exception? = null) : ChannelExec() {
        val connecting = CountDownLatch(1)
        val mayConnect = CountDownLatch(1)
        val reading = CountDownLatch(1)
        private val disconnected = CountDownLatch(1)
        val connects = AtomicInteger()
        val disconnects = AtomicInteger()
        @Volatile var disconnectedOn: Thread? = null

        override fun connect(connectTimeout: Int) {
            connects.incrementAndGet()
            connecting.countDown()
            check(mayConnect.await(5, TimeUnit.SECONDS))
            failure?.let { throw it }
        }

        override fun getInputStream(): InputStream = object : InputStream() {
            override fun read(): Int {
                reading.countDown()
                disconnected.await()
                return -1
            }
            override fun read(b: ByteArray, off: Int, len: Int): Int = read()
        }

        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()

        override fun disconnect() {
            disconnectedOn = Thread.currentThread()
            disconnects.incrementAndGet()
            disconnected.countDown()
        }

        fun awaitDisconnect() = disconnected.await(5, TimeUnit.SECONDS)
    }

    private val store = ViewModelStore()

    private fun open(channel: FakeChannel): SerialViewModel {
        val app = RuntimeEnvironment.getApplication() as VirtManagerApp
        val factory = viewModelFactory {
            initializer { SerialViewModel(app, "id", "vm") { openPtyChannel(channel, "console", 80, 24) } }
        }
        return ViewModelProvider(store, factory)[SerialViewModel::class.java]
    }

    /** Waits for whatever else might still close the channel, then checks how it was closed. */
    private fun assertClosedOnceOffThisThread(channel: FakeChannel) {
        assertTrue("the channel must be closed", channel.awaitDisconnect())
        Thread.sleep(200)
        assertEquals(1, channel.disconnects.get())
        assertNotSame(Thread.currentThread(), channel.disconnectedOn)
    }

    @Test fun leavingTheConsoleClosesTheChannel() {
        val channel = FakeChannel()
        channel.mayConnect.countDown()
        open(channel)
        assertTrue(channel.reading.await(5, TimeUnit.SECONDS))

        store.clear()

        assertClosedOnceOffThisThread(channel)
    }

    @Test fun leavingWhileConnectingClosesTheChannel() {
        val channel = FakeChannel()
        open(channel)
        assertTrue(channel.connecting.await(5, TimeUnit.SECONDS))

        store.clear()
        channel.mayConnect.countDown()

        assertClosedOnceOffThisThread(channel)
    }

    @Test fun aFailedConnectClosesTheChannel() {
        val channel = FakeChannel(failure = JSchException("channel is not opened."))
        channel.mayConnect.countDown()
        open(channel)

        assertClosedOnceOffThisThread(channel)
    }

    @Test fun reconnectingWhileStillConnectingOpensNoSecondChannel() {
        val channel = FakeChannel()
        val vm = open(channel)
        assertTrue(channel.connecting.await(5, TimeUnit.SECONDS))

        vm.connect()
        channel.mayConnect.countDown()
        assertTrue(channel.reading.await(5, TimeUnit.SECONDS))

        store.clear()
        assertClosedOnceOffThisThread(channel)
        assertEquals("no second attempt may run", 1, channel.connects.get())
    }
}
