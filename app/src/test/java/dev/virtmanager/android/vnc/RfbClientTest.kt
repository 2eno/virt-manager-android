package dev.virtmanager.android.vnc

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread

class RfbClientTest {

    @Test fun vncAuthMatchesReferenceKeySchedule() {
        val challenge = ByteArray(16) { it.toByte() }
        val response = RfbClient.vncAuthResponse("secret", challenge)
        // Reference: each password byte has its bits mirrored before being used as the DES key.
        val key = "secret".toByteArray().copyOf(8).map { b ->
            Integer.reverse(b.toInt() and 0xFF).ushr(24).toByte()
        }.toByteArray()
        val cipher = Cipher.getInstance("DES/ECB/NoPadding").apply { init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "DES")) }
        assertArrayEquals(challenge, cipher.doFinal(response))
    }

    /** Runs a minimal RFB 3.8 server and checks handshake, a Raw rect, CopyRect and input. */
    @Test fun endToEndAgainstFakeServer() {
        val server = ServerSocket(0)
        val clientEvents = mutableListOf<IntArray>()
        val serverDone = CountDownLatch(1)
        val serverError = arrayOfNulls<Throwable>(1)
        thread {
            try {
                server.accept().use { s ->
                    val input = DataInputStream(s.getInputStream())
                    val out = DataOutputStream(s.getOutputStream())
                    out.write("RFB 003.008\n".toByteArray()); out.flush()
                    val ver = ByteArray(12).also { input.readFully(it) }
                    assertEquals("RFB 003.008\n", String(ver))
                    out.writeByte(1); out.writeByte(1); out.flush() // one type: None
                    assertEquals(1, input.readUnsignedByte())
                    out.writeInt(0); out.flush()                    // SecurityResult OK
                    assertEquals(1, input.readUnsignedByte())       // shared flag
                    out.writeShort(4); out.writeShort(2)            // 4x2 framebuffer
                    out.write(ByteArray(16))
                    val name = "test".toByteArray()
                    out.writeInt(name.size); out.write(name); out.flush()
                    // SetPixelFormat (20 bytes) + SetEncodings (4 + 3*4) + FramebufferUpdateRequest (10)
                    input.readFully(ByteArray(20))
                    assertEquals(2, input.readUnsignedByte()); input.readUnsignedByte()
                    val n = input.readUnsignedShort()
                    repeat(n) { input.readInt() }
                    assertEquals(3, input.readUnsignedByte()); input.readFully(ByteArray(9))

                    // FramebufferUpdate: one raw 1x1 red pixel at (0,0), then CopyRect it to (3,1)
                    out.writeByte(0); out.writeByte(0); out.writeShort(2)
                    out.writeShort(0); out.writeShort(0); out.writeShort(1); out.writeShort(1); out.writeInt(0)
                    out.write(byteArrayOf(0, 0, 0xFF.toByte(), 0)) // B G R X
                    out.writeShort(3); out.writeShort(1); out.writeShort(1); out.writeShort(1); out.writeInt(1)
                    out.writeShort(0); out.writeShort(0)
                    out.flush()

                    // The client's incremental update request (its read thread) and the test's input
                    // events (this test's thread) race, so accept them in any order.
                    var pointer: IntArray? = null
                    var key: IntArray? = null
                    var incrementalRequests = 0
                    while (pointer == null || key == null) {
                        when (val type = input.readUnsignedByte()) {
                            3 -> {
                                assertEquals(1, input.readUnsignedByte())
                                input.readFully(ByteArray(8))
                                incrementalRequests++
                            }
                            5 -> pointer = intArrayOf(input.readUnsignedByte(), input.readUnsignedShort(), input.readUnsignedShort())
                            4 -> {
                                val down = input.readUnsignedByte(); input.readUnsignedShort()
                                key = intArrayOf(down, input.readInt())
                            }
                            else -> error("unexpected client message $type")
                        }
                    }
                    clientEvents += pointer
                    clientEvents += key
                    if (incrementalRequests == 0) {
                        assertEquals(3, input.readUnsignedByte())
                        assertEquals(1, input.readUnsignedByte())
                    }
                    serverDone.countDown()
                    Thread.sleep(200)
                }
            } catch (t: Throwable) {
                // Assertions on this thread would otherwise only surface as a timeout below.
                serverError[0] = t
                serverDone.countDown()
            }
        }

        val connected = CountDownLatch(1)
        val framed = CountDownLatch(1)
        val disconnected = CountDownLatch(1)
        val errorHolder = arrayOfNulls<Throwable>(1)
        val socket = Socket("127.0.0.1", server.localPort)
        val client = RfbClient(socket.getInputStream(), socket.getOutputStream(), socket, null, object : RfbClient.Listener {
            override fun onConnected(width: Int, height: Int, name: String) {
                assertEquals(4, width); assertEquals(2, height); assertEquals("test", name)
                connected.countDown()
            }
            override fun onResize(width: Int, height: Int) = Unit
            override fun onFrame() = framed.countDown()
            override fun onDisconnected(error: Throwable?) {
                errorHolder[0] = error
                disconnected.countDown()
            }
        })
        thread { client.run() }
        assertTrue(connected.await(5, TimeUnit.SECONDS))
        assertTrue(framed.await(5, TimeUnit.SECONDS))
        val (fb, w, _) = client.snapshot(null)
        assertEquals(0xFFFF0000.toInt(), fb[0])
        assertEquals(0xFFFF0000.toInt(), fb[1 * w + 3])
        assertEquals(0xFF000000.toInt(), fb[1])

        // Input is called from the UI thread on Android, where writing to the network crashes.
        val writers = java.util.Collections.synchronizedSet(mutableSetOf<Thread>())
        client.beforeWrite = { writers += Thread.currentThread() }
        client.sendPointer(100, 1, RfbClient.BUTTON_LEFT) // x is clamped to width-1
        client.sendKey(Keysyms.RETURN, true)
        assertTrue(serverDone.await(5, TimeUnit.SECONDS))
        serverError[0]?.let { throw AssertionError("fake VNC server failed", it) }
        assertArrayEquals(intArrayOf(1, 3, 1), clientEvents[0])
        assertArrayEquals(intArrayOf(1, Keysyms.RETURN), clientEvents[1])
        assertTrue(writers.isNotEmpty() && Thread.currentThread() !in writers)
        client.close()
        assertTrue(disconnected.await(5, TimeUnit.SECONDS))
        assertNull(errorHolder[0])
        server.close()
    }

    /** The server's hang-up ends the session with an error and releases the connection. */
    @Test fun runsOverTheCallersStreamsAndClosesTheConnectionAtTheEnd() {
        val server = PipeServer()
        val connection = RecordingConnection(server)
        val events = Events()
        thread(isDaemon = true) {
            server.handshake("pipe")
            // One raw 1x1 red pixel, then the display goes away (VM shut down).
            server.out.apply {
                writeByte(0); writeByte(0); writeShort(1)
                writeShort(0); writeShort(0); writeShort(1); writeShort(1); writeInt(0)
                write(byteArrayOf(0, 0, 0xFF.toByte(), 0))
                flush()
            }
            events.framed.await(5, TimeUnit.SECONDS)
            server.hangUp()
        }
        val client = RfbClient(server.clientInput, server.clientOutput, connection, null, events)
        thread(isDaemon = true) { client.run() }

        assertTrue(events.connected.await(5, TimeUnit.SECONDS))
        assertEquals("pipe", events.name)
        assertTrue(events.framed.await(5, TimeUnit.SECONDS))
        assertEquals(0xFFFF0000.toInt(), client.snapshot(null).first[0])
        assertTrue(events.disconnected.await(5, TimeUnit.SECONDS))
        assertTrue("${events.error}", events.error is EOFException)
        // Otherwise the SSH channel would stay open until the whole SSH session ends.
        assertTrue("connection not closed", connection.closed.await(5, TimeUnit.SECONDS))
    }

    /**
     * close() is called on the UI thread, where Android forbids network I/O, and closing an SSH
     * channel writes its close message: the connection must be closed on another thread.
     */
    @Test fun closeClosesTheConnectionOffTheCallersThread() {
        val server = PipeServer()
        val connection = RecordingConnection(server)
        val events = Events()
        val handshakeDone = CountDownLatch(1)
        thread(isDaemon = true) {
            server.handshake("pipe")
            handshakeDone.countDown()
            // Stay alive: a pipe whose writer thread died fails the reader with "Write end dead".
            events.disconnected.await(10, TimeUnit.SECONDS)
        }
        val client = RfbClient(server.clientInput, server.clientOutput, connection, null, events)
        val reader = thread(isDaemon = true) { client.run() }
        assertTrue(events.connected.await(5, TimeUnit.SECONDS))
        assertTrue(handshakeDone.await(5, TimeUnit.SECONDS))
        // Close while the client waits for the display, its usual state. Closing earlier could
        // let run() leave its loop on its own and close the connection itself.
        awaitWaiting(reader)

        client.close()
        assertTrue("connection not closed", connection.closed.await(5, TimeUnit.SECONDS))
        assertFalse("closed on the caller's thread", Thread.currentThread() in connection.closers)
        // Closing the connection is what unblocks the read loop.
        assertTrue(events.disconnected.await(5, TimeUnit.SECONDS))
        assertNull(events.error)
    }

    /** Waits until [thread] waits; after the handshake, the client only waits in its read. */
    private fun awaitWaiting(thread: Thread) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (thread.state != Thread.State.WAITING && thread.state != Thread.State.TIMED_WAITING) {
            check(System.nanoTime() < deadline) { "${thread.name} never waited" }
            Thread.sleep(5)
        }
    }

    /**
     * The other end of in-memory pipes, standing in for an SSH channel: the client gets two
     * streams and something to close, no socket.
     */
    private class PipeServer {
        private val toClient = PipedOutputStream()
        val clientInput = PipedInputStream(toClient, 64 * 1024)
        private val fromClient = PipedInputStream(64 * 1024)
        val clientOutput = PipedOutputStream(fromClient)
        val input = DataInputStream(fromClient)
        val out = DataOutputStream(toClient)

        /** Ends the client's reads with end-of-stream, as closing a JSch channel does. */
        fun hangUp() {
            runCatching { toClient.close() }
        }

        /** RFB 3.8 without authentication, up to the client's first update request. */
        fun handshake(name: String) {
            out.write("RFB 003.008\n".toByteArray()); out.flush()
            input.readFully(ByteArray(12))
            out.writeByte(1); out.writeByte(1); out.flush() // one type: None
            input.readUnsignedByte()
            out.writeInt(0); out.flush()                    // SecurityResult OK
            input.readUnsignedByte()                        // shared flag
            out.writeShort(2); out.writeShort(1)            // 2x1 framebuffer
            out.write(ByteArray(16))
            out.writeInt(name.length); out.write(name.toByteArray()); out.flush()
            input.readFully(ByteArray(20))                  // SetPixelFormat
            input.readUnsignedByte(); input.readUnsignedByte()
            repeat(input.readUnsignedShort()) { input.readInt() } // SetEncodings
            input.readFully(ByteArray(10))                  // FramebufferUpdateRequest
        }
    }

    /** Records the threads that close it; closing hangs up the pipes. */
    private class RecordingConnection(private val server: PipeServer) : Closeable {
        val closers: MutableSet<Thread> = Collections.synchronizedSet(mutableSetOf())
        val closed = CountDownLatch(1)
        override fun close() {
            closers += Thread.currentThread()
            server.hangUp()
            closed.countDown()
        }
    }

    private class Events : RfbClient.Listener {
        val connected = CountDownLatch(1)
        val framed = CountDownLatch(1)
        val disconnected = CountDownLatch(1)
        @Volatile var name: String? = null
        @Volatile var error: Throwable? = null
        override fun onConnected(width: Int, height: Int, name: String) {
            this.name = name
            connected.countDown()
        }
        override fun onResize(width: Int, height: Int) = Unit
        override fun onFrame() = framed.countDown()
        override fun onDisconnected(error: Throwable?) {
            this.error = error
            disconnected.countDown()
        }
    }
}
