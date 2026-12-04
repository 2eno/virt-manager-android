package dev.virtmanager.android.ssh

import dev.virtmanager.android.data.ConnectionManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Opening the SSH channel that carries the VNC console, with a fake channel. */
class ConnectTunnelTest {

    private class FakeChannel(private val reason: Int? = null, private val onOpen: () -> Unit = {}) : TcpChannel {
        override val input = ByteArrayInputStream(ByteArray(0))
        override val output = ByteArrayOutputStream()
        val closers: MutableSet<Thread> = Collections.synchronizedSet(mutableSetOf())
        override fun open(timeoutMs: Int): Int? {
            onOpen()
            return reason
        }
        override fun close() {
            closers += Thread.currentThread()
        }
    }

    private fun failure(channel: FakeChannel, target: String, socket: Boolean): IOException = try {
        runBlocking { connectTunnel(channel, target, socket) }
        throw AssertionError("expected an error")
    } catch (e: IOException) {
        e
    }

    @Test fun anOpenedChannelIsReturnedOpen() = runBlocking<Unit> {
        val channel = FakeChannel()
        assertSame(channel, connectTunnel(channel, "127.0.0.1:5900", socket = false))
        assertTrue(channel.closers.isEmpty())
    }

    @Test fun refusedTcpTunnelNamesTheSetting() {
        val channel = FakeChannel(reason = 1)
        val e = failure(channel, "127.0.0.1:5900", socket = false)
        assertEquals("The SSH server doesn't allow TCP tunnels (AllowTcpForwarding in sshd_config)", e.message)
        assertTrue("channel left open", channel.closers.isNotEmpty())
    }

    /** OpenSSH 8.9 answers "connect failed" (2) both for a missing socket and a refused one. */
    @Test fun socketFailureNamesTheSocketAndTheSetting() {
        val path = "/var/lib/libvirt/qemu/domain-1-vm/vnc.sock"
        val channel = FakeChannel(reason = 2)
        val e = failure(channel, path, socket = true)
        assertEquals(
            "The SSH server can't open the socket $path (missing, or AllowStreamLocalForwarding is off in sshd_config)",
            e.message,
        )
        assertTrue("channel left open", channel.closers.isNotEmpty())
        assertEquals(e.message, tunnelFailure(path, socket = true, reason = 1))
    }

    @Test fun otherFailures() {
        val messages = listOf(
            tunnelFailure("127.0.0.1:5900", socket = false, reason = 2) to "The SSH server can't connect to 127.0.0.1:5900",
            tunnelFailure("127.0.0.1:5900", socket = false, reason = -1) to "The SSH server didn't open the tunnel to 127.0.0.1:5900 in time",
            tunnelFailure("127.0.0.1:5900", socket = false, reason = -2) to "Lost the connection to the SSH server",
            tunnelFailure("127.0.0.1:5900", socket = false, reason = 4) to "The SSH server refused the tunnel to 127.0.0.1:5900 (reason 4)",
        )
        for ((actual, expected) in messages) {
            assertEquals(expected, actual)
            // The VNC screen shows errors through friendly(), which rewrites some messages.
            assertEquals(expected, ConnectionManager.friendly(IOException(actual)))
        }
    }

    /** Without the close, withContext would drop the opened channel and it would stay open. */
    @Test fun aCancelledCallerGetsNoChannelAndItIsClosedOffItsThread() = runBlocking<Unit> {
        val opening = CountDownLatch(1)
        val answer = CountDownLatch(1)
        val channel = FakeChannel {
            opening.countDown()
            answer.await(5, TimeUnit.SECONDS)
        }
        val caller = Thread.currentThread()
        var result: TcpChannel? = null
        val job = launch { result = connectTunnel(channel, "127.0.0.1:5900", socket = false) }
        assertTrue(withContext(Dispatchers.IO) { opening.await(5, TimeUnit.SECONDS) })
        job.cancel()
        answer.countDown() // the server opens the channel after the caller left
        job.join()
        assertNull(result)
        assertTrue("channel left open", channel.closers.isNotEmpty())
        assertFalse("closed on the caller's thread", caller in channel.closers)
    }
}
