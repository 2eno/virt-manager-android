package dev.virtmanager.android.vnc

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.Test
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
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
        val client = RfbClient("127.0.0.1", server.localPort, null, object : RfbClient.Listener {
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

    /**
     * close() is called from the UI thread on Android, and closing an SSH channel writes to the
     * network there: it must close the connection on another thread, and still close it.
     */
    @Test fun closeClosesTheConnectionOffTheCallersThread() {
        val reading = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val closedOn = arrayOfNulls<Thread>(1)
        val transport = object : RfbClient.Transport {
            override val input: InputStream = object : InputStream() {
                override fun read(): Int {
                    reading.countDown()
                    closed.await()
                    return -1
                }
            }
            override val output: OutputStream = OutputStream.nullOutputStream()
            override fun close() {
                if (closedOn[0] == null) closedOn[0] = Thread.currentThread()
                closed.countDown()
            }
        }
        val disconnected = CountDownLatch(1)
        val errorHolder = arrayOfNulls<Throwable>(1)
        val client = RfbClient({ transport }, null, object : RfbClient.Listener {
            override fun onConnected(width: Int, height: Int, name: String) = Unit
            override fun onResize(width: Int, height: Int) = Unit
            override fun onFrame() = Unit
            override fun onDisconnected(error: Throwable?) {
                errorHolder[0] = error
                disconnected.countDown()
            }
        })
        thread { client.run() }
        assertTrue(reading.await(5, TimeUnit.SECONDS)) // waiting for the server's greeting
        client.close()
        assertTrue("connection not closed", closed.await(5, TimeUnit.SECONDS))
        assertNotSame("closed on the caller's thread", Thread.currentThread(), closedOn[0])
        assertTrue(disconnected.await(5, TimeUnit.SECONDS))
        assertNull("closed by the user is not an error", errorHolder[0])
    }

    /**
     * A VNC server played by the test's own thread, so the test decides when each frame is sent
     * and sees each request of the client.
     */
    private class ScriptedServer : AutoCloseable {
        private val server = ServerSocket(0).apply { soTimeout = 5_000 }
        private lateinit var socket: Socket
        private lateinit var input: DataInputStream
        private lateinit var out: DataOutputStream
        val port get() = server.localPort

        /** Accepts the client and plays an RFB 3.8 handshake: no security, a 4x2 display. */
        fun accept() {
            socket = server.accept().apply { soTimeout = 5_000 }
            input = DataInputStream(socket.getInputStream())
            out = DataOutputStream(socket.getOutputStream())
            out.write("RFB 003.008\n".toByteArray()); out.flush()
            input.readFully(ByteArray(12))
            out.writeByte(1); out.writeByte(1); out.flush() // one security type: None
            assertEquals(1, input.readUnsignedByte())
            out.writeInt(0); out.flush()                    // SecurityResult OK
            assertEquals(1, input.readUnsignedByte())       // shared flag
            out.writeShort(4); out.writeShort(2); out.write(ByteArray(16))
            out.writeInt(2); out.write("vm".toByteArray()); out.flush()
            input.readFully(ByteArray(20))                  // SetPixelFormat
            assertEquals(2, input.readUnsignedByte())       // SetEncodings
            input.readUnsignedByte()
            repeat(input.readUnsignedShort()) { input.readInt() }
        }

        /** Reads the client's next message, a FramebufferUpdateRequest, and tells if it is incremental. */
        fun nextRequestIsIncremental(): Boolean {
            assertEquals("not a FramebufferUpdateRequest", 3, input.readUnsignedByte())
            val incremental = input.readUnsignedByte() == 1
            input.readFully(ByteArray(8))
            return incremental
        }

        /** Whether the client sends nothing for [millis]. */
        fun staysQuietFor(millis: Int): Boolean {
            socket.soTimeout = millis
            return try {
                input.read()
                false
            } catch (_: SocketTimeoutException) {
                true
            } finally {
                socket.soTimeout = 5_000
            }
        }

        /** Reads the client's next message, a KeyEvent: whether it is a press, and the keysym. */
        fun nextKey(): Pair<Boolean, Int> {
            assertEquals("not a KeyEvent", 4, input.readUnsignedByte())
            val down = input.readUnsignedByte() == 1
            input.readUnsignedShort()
            return down to input.readInt()
        }

        /** Reads until the client closes the connection and returns the number of bytes. */
        fun bytesUntilClosed(): Int = input.readBytes().size

        /** Sends a frame of one raw pixel. */
        fun sendFrame() {
            out.writeByte(0); out.writeByte(0); out.writeShort(1)
            out.writeShort(0); out.writeShort(0); out.writeShort(1); out.writeShort(1); out.writeInt(RfbClient.ENC_RAW)
            out.write(ByteArray(4)); out.flush()
        }

        override fun close() {
            runCatching { socket.close() }
            server.close()
        }
    }

    private fun listener(connected: () -> Unit = {}, framed: () -> Unit = {}) = object : RfbClient.Listener {
        override fun onConnected(width: Int, height: Int, name: String) = connected()
        override fun onResize(width: Int, height: Int) = Unit
        override fun onFrame() = framed()
        override fun onDisconnected(error: Throwable?) = Unit
    }

    /**
     * Paused, as while the app is in the background, the client stops asking for frames once the
     * one already asked for has come, so the server sends none; resumed, it asks for what changed
     * meanwhile, not for the whole display, which it still holds.
     */
    @Test fun pausedTheClientAsksForNoFramesAndResumedForTheChangesOnly() {
        ScriptedServer().use { server ->
            val frames = Semaphore(0)
            val client = RfbClient("127.0.0.1", server.port, null, listener(framed = { frames.release() }))
            thread { client.run() }
            server.accept()
            assertFalse(server.nextRequestIsIncremental())
            server.sendFrame()
            assertTrue(frames.tryAcquire(5, TimeUnit.SECONDS))
            assertTrue(server.nextRequestIsIncremental())

            client.pause()
            server.sendFrame() // the answer to the request sent before the pause
            assertTrue("the frame asked for before the pause was dropped", frames.tryAcquire(5, TimeUnit.SECONDS))
            assertTrue("asked for a frame while paused", server.staysQuietFor(500))

            client.resume()
            assertTrue("resumed with a request for the whole display", server.nextRequestIsIncremental())
            server.sendFrame()
            assertTrue(frames.tryAcquire(5, TimeUnit.SECONDS))
            assertTrue(server.nextRequestIsIncremental())
            client.close()
        }
    }

    /** A client paused before it is connected, the app having gone to the background meanwhile. */
    @Test fun aClientPausedBeforeItConnectsAsksForNoFrameUntilResumed() {
        ScriptedServer().use { server ->
            val connected = CountDownLatch(1)
            val client = RfbClient("127.0.0.1", server.port, null, listener(connected = { connected.countDown() }))
            client.pause()
            thread { client.run() }
            server.accept()
            assertTrue(connected.await(5, TimeUnit.SECONDS))
            assertTrue("asked for a frame while paused", server.staysQuietFor(500))

            client.resume()
            assertFalse("resumed without asking for the whole display", server.nextRequestIsIncremental())
            client.close()
        }
    }

    /**
     * Resumed during the handshake, before it may send anything: the request resume() makes is
     * dropped, so the client must ask for the display once connected.
     */
    @Test fun aClientResumedWhileConnectingAsksForTheWholeDisplay() {
        ScriptedServer().use { server ->
            lateinit var client: RfbClient
            client = RfbClient("127.0.0.1", server.port, null, listener(connected = { client.resume() }))
            client.pause()
            thread { client.run() }
            server.accept()
            assertFalse("connected without asking for the whole display", server.nextRequestIsIncremental())
            client.close()
        }
    }

    @Test fun pastedTextArrivesAsKeyEventsInOrder() {
        ScriptedServer().use { server ->
            val connected = CountDownLatch(1)
            val client = RfbClient("127.0.0.1", server.port, null, listener(connected = { connected.countDown() }))
            thread { client.run() }
            server.accept()
            assertFalse(server.nextRequestIsIncremental())
            assertTrue(connected.await(5, TimeUnit.SECONDS))

            val plan = planPaste("aB\n") as PastePlan.Keys
            assertTrue(runBlocking { client.typeKeys(plan.combos, millisPerEvent = 1) })
            val expected = listOf(
                true to 'a'.code, false to 'a'.code,
                true to Keysyms.SHIFT_L, true to 'B'.code, false to 'B'.code, false to Keysyms.SHIFT_L,
                true to Keysyms.RETURN, false to Keysyms.RETURN,
            )
            assertEquals(expected, expected.map { server.nextKey() })
            client.close()
        }
    }

    @Test fun pastingStopsAfterClose() {
        ScriptedServer().use { server ->
            val connected = CountDownLatch(1)
            val client = RfbClient("127.0.0.1", server.port, null, listener(connected = { connected.countDown() }))
            thread { client.run() }
            server.accept()
            assertFalse(server.nextRequestIsIncremental())
            assertTrue(connected.await(5, TimeUnit.SECONDS))

            val plan = planPaste("x".repeat(1000)) as PastePlan.Keys
            val done = CountDownLatch(1)
            var complete = true
            thread {
                complete = runBlocking { client.typeKeys(plan.combos, millisPerEvent = 10) } // 20 s in full
                done.countDown()
            }
            assertEquals(true to 'x'.code, server.nextKey())
            client.close()
            assertTrue("still typing after close()", done.await(5, TimeUnit.SECONDS))
            assertFalse(complete)
            assertTrue(server.bytesUntilClosed() < 1000 * 2 * 8)
        }
    }
}
