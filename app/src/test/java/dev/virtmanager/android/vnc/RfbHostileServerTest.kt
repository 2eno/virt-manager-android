package dev.virtmanager.android.vnc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** A VNC server is untrusted (a compromised guest): bad input must end the session, not the app. */
class RfbHostileServerTest {

    private class Result(val error: Throwable?, val connected: Boolean, val clipboard: List<String>, val bells: List<Unit>, val size: Pair<Int, Int>)

    /** Plays [script] (after a 3.8 handshake without auth) to a client, which then sees EOF. */
    private fun play(width: Int = 4, height: Int = 2, name: ByteArray = "vm".toByteArray(), nameLen: Int = name.size, noSkip: Boolean = false, script: DataOutputStream.() -> Unit = {}): Result {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).apply {
            write("RFB 003.008\n".toByteArray())
            writeByte(1); writeByte(1) // security types: None
            writeInt(0)                // SecurityResult OK
            writeShort(width); writeShort(height)
            write(ByteArray(16))
            writeInt(nameLen); write(name)
            script()
        }
        var error: Throwable? = null
        var connected = false
        val clipboard = mutableListOf<String>()
        val bells = mutableListOf<Unit>()
        val transport = object : RfbClient.Transport {
            override val input: InputStream = object : ByteArrayInputStream(bytes.toByteArray()) {
                override fun skip(n: Long): Long = if (noSkip) 0 else super.skip(n)
            }
            override val output: OutputStream = OutputStream.nullOutputStream()
            override fun close() = Unit
        }
        val client = RfbClient({ transport }, null, object : RfbClient.Listener {
            override fun onConnected(width: Int, height: Int, name: String) { connected = true }
            override fun onResize(width: Int, height: Int) = Unit
            override fun onFrame() = Unit
            override fun onBell() { bells += Unit }
            override fun onClipboard(text: String) { clipboard += text }
            override fun onDisconnected(e: Throwable?) { error = e }
        })
        client.run()
        val (_, w, h) = client.snapshot(null)
        return Result(error, connected, clipboard, bells, w to h)
    }

    private fun assertClean(r: Result, message: String) {
        assertTrue("expected a protocol error, got ${r.error}", r.error is IOException)
        assertTrue(r.error!!.message!!, r.error.message!!.contains(message))
    }

    @Test fun hugeDesktopNameIsRefusedWithoutAllocatingIt() {
        // 0xFFFFFFFF as length: used to be a NegativeArraySizeException, 2 GB an OutOfMemoryError.
        assertClean(play(name = ByteArray(0), nameLen = -1), "desktop name")
    }

    @Test fun oversizedDisplayIsRefused() {
        val r = play(width = 65535, height = 65535)
        assertClean(r, "oversized display")
        assertEquals(0 to 0, r.size)
    }

    @Test fun desktopSizeChangeToAnOversizedDisplayKeepsTheOldOne() {
        val r = play {
            writeByte(0); writeByte(0); writeShort(1)
            writeShort(0); writeShort(0); writeShort(40000); writeShort(40000); writeInt(-223)
        }
        assertClean(r, "oversized display")
        assertEquals(4 to 2, r.size)
    }

    @Test fun copyRectOutsideTheDisplayIsRefused() {
        assertClean(
            play {
                writeByte(0); writeByte(0); writeShort(1)
                writeShort(0); writeShort(0); writeShort(100); writeShort(100); writeInt(1)
                writeShort(0); writeShort(0)
            },
            "outside the display",
        )
    }

    @Test fun overlongClipboardIsSkippedAndTheSessionGoesOn() {
        val big = ByteArray(RfbClient.MAX_CLIPBOARD + 1)
        val r = play {
            writeByte(3); write(ByteArray(3)); writeInt(big.size); write(big)
            writeByte(3); write(ByteArray(3)); writeInt(2); write("ok".toByteArray())
        }
        assertEquals(listOf("ok"), r.clipboard)
        assertTrue(r.connected)
        // The session ended at the end of the script (EOF), not because of the clipboard.
        assertTrue(r.error.toString(), r.error is java.io.EOFException)
    }

    @Test fun closeBeforeTheTransportIsOpenStopsTheClient() {
        var error: Throwable? = Exception("not called")
        var transportClosed = false
        lateinit var client: RfbClient
        client = RfbClient({
            client.close() // e.g. the user left the screen while connecting
            object : RfbClient.Transport {
                override val input: InputStream = ByteArrayInputStream(ByteArray(0))
                override val output: OutputStream = OutputStream.nullOutputStream()
                override fun close() { transportClosed = true }
            }
        }, null, object : RfbClient.Listener {
            override fun onConnected(width: Int, height: Int, name: String) = Unit
            override fun onResize(width: Int, height: Int) = Unit
            override fun onFrame() = Unit
            override fun onDisconnected(e: Throwable?) { error = e }
        })
        client.run()
        assertTrue(transportClosed)
        assertNull("closed by the user is not an error", error)
    }

    /** Type 3 with a normal-sized payload: readString returns the string, listener is called. */
    @Test fun normalServerCutTextDeliversClipboard() {
        val r = play {
            writeByte(3); write(ByteArray(3)); writeInt(5); write("hello".toByteArray())
        }
        assertEquals(listOf("hello"), r.clipboard)
        assertTrue(r.connected)
        assertTrue(r.error is java.io.EOFException)
    }

    /** Type 2 Bell has no payload: onBell is called and the loop continues. */
    @Test fun bellMessageIsDeliveredAndTheLoopContinues() {
        val r = play {
            writeByte(2)                                 // Bell (no payload)
            writeByte(3); write(ByteArray(3)); writeInt(2); write("ok".toByteArray())
        }
        assertEquals(listOf("ok"), r.clipboard)
        assertEquals(1, r.bells.size)
        assertTrue(r.error is java.io.EOFException)
    }

    /** Type 1 SetColourMapEntries with a positive count: skipFully consumes n * 6 bytes. */
    @Test fun colourMapEntriesAreSkippedAndTheLoopContinues() {
        // 2 entries × 6 bytes each = 12 bytes to skip
        val r = play {
            writeByte(1); writeByte(0); writeShort(0); writeShort(2)
            repeat(2) { // 2 entries, each 6 bytes: RH,RL,GH,GL,BH,BL
                writeByte(0xFF); writeByte(0); writeByte(0xFF); writeByte(0); writeByte(0xFF); writeByte(0)
            }
            writeByte(2)                                      // Bell to prove loop continued
        }
        assertEquals(1, r.bells.size)
        assertTrue(r.error is java.io.EOFException)
    }

    /** Type 1 with n = 0: skipFully(0) returns immediately. */
    @Test fun colourMapZeroEntriesIsConsumed() {
        val r = play {
            writeByte(1); writeByte(0); writeShort(0); writeShort(0)
            writeByte(2)
        }
        assertEquals(1, r.bells.size)
        assertTrue(r.error is java.io.EOFException)
    }

    /** Unknown message type throws IOException with the type value. */
    @Test fun unknownMessageTypeThrowsIOException() {
        val r = play {
            writeByte(42); writeByte(0) // not a valid message type
        }
        assertClean(r, "Unknown server message 42")
    }

    /** Maximum colour-map count (65535 * 6 bytes) on a truncated stream ends the session with an EOFException. */
    @Test fun hugeColourMapCountThrowsIOException() {
        val r = play {
            writeByte(1); writeByte(0); writeShort(0); writeShort(-1)
        }
        assertTrue(r.error.toString(), r.error is java.io.EOFException)
    }

    /**
     * A stream whose skip() always returns 0 still gets its colour-map bytes consumed. The entries
     * must exceed the client's 256 KiB read buffer, which otherwise skips them without asking the stream.
     */
    @Test fun colourMapIsSkippedOnAStreamThatCannotSkip() {
        val r = play(noSkip = true) {
            writeByte(1); writeByte(0); writeShort(0); writeShort(65535)
            write(ByteArray(65535 * 6))
            writeByte(2)
        }
        assertEquals(1, r.bells.size)
        assertTrue(r.error.toString(), r.error is java.io.EOFException)
    }
}
