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

    private class Result(val error: Throwable?, val connected: Boolean, val clipboard: List<String>, val bells: List<Unit>, val size: Pair<Int, Int>, val pixels: IntArray = IntArray(0))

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
        val (px, w, h) = client.snapshot(null)
        return Result(error, connected, clipboard, bells, w to h, px)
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

    // --- Hextile and ZRLE ---

    private fun DataOutputStream.update(x: Int, y: Int, w: Int, h: Int, enc: Int, body: DataOutputStream.() -> Unit) {
        writeByte(0); writeByte(0); writeShort(1)
        writeShort(x); writeShort(y); writeShort(w); writeShort(h); writeInt(enc)
        body()
    }

    private fun DataOutputStream.px(b: Int, g: Int, r: Int) { writeByte(b); writeByte(g); writeByte(r); writeByte(0) }
    private fun argb(r: Int, g: Int, b: Int) = (0xFF shl 24) or (r shl 16) or (g shl 8) or b

    private fun zlib(deflater: java.util.zip.Deflater, data: ByteArray): ByteArray {
        deflater.setInput(data)
        val out = ByteArray(1024)
        val n = deflater.deflate(out, 0, out.size, java.util.zip.Deflater.SYNC_FLUSH)
        return out.copyOf(n)
    }

    @Test fun hextileRawBackgroundAndColouredSubrectsDecode() {
        // 20x1 display: tile 1 is 16 wide (bg + one coloured subrect), tile 2 is 4 wide (raw).
        val r = play(width = 20, height = 1) {
            update(0, 0, 20, 1, 5) {
                writeByte(2 or 8 or 16); px(0, 0, 255) /* red bg */; writeByte(1)
                px(255, 0, 0) /* blue */; writeByte(0x30); writeByte(0x10) // x=3 y=0, 2x1
                writeByte(1); for (i in 0 until 4) px(0, 255, 0)
            }
        }
        assertTrue(r.error.toString(), r.error is java.io.EOFException)
        val red = argb(255, 0, 0); val blue = argb(0, 0, 255); val green = argb(0, 255, 0)
        val want = IntArray(20) { if (it in 3..4) blue else if (it < 16) red else green }
        assertEquals(want.toList(), r.pixels.toList())
    }

    @Test fun hextileForegroundSubrectsKeepBackgroundAcrossTiles() {
        val r = play(width = 32, height = 1) {
            update(0, 0, 32, 1, 5) {
                writeByte(2 or 4 or 8); px(0, 0, 255); px(255, 0, 0); writeByte(1); writeByte(0); writeByte(0)
                writeByte(8); writeByte(1); writeByte(0x00); writeByte(0x00) // reuses bg and fg
            }
        }
        val red = argb(255, 0, 0); val blue = argb(0, 0, 255)
        assertEquals(blue, r.pixels[0]); assertEquals(red, r.pixels[1])
        assertEquals(blue, r.pixels[16]); assertEquals(red, r.pixels[17])
    }

    @Test fun hextileRectOutsideTheDisplayIsRefused() {
        assertClean(play { update(0, 0, 100, 100, 5) {} }, "outside the display")
        assertClean(play { update(3, 0, 4, 1, 5) {} }, "outside the display")
    }

    @Test fun hextileSubrectOutsideItsTileIsRefused() {
        assertClean(play(width = 4, height = 2) {
            update(0, 0, 4, 2, 5) { writeByte(2 or 8); px(0, 0, 0); writeByte(1); writeByte(0x30); writeByte(0x30) }
        }, "outside its tile")
    }

    @Test fun truncatedHextileTileIsAnIOException() {
        val r = play { update(0, 0, 4, 2, 5) { writeByte(1); px(1, 2, 3) } }
        assertTrue(r.error.toString(), r.error is java.io.IOException)
    }

    @Test fun zrleDecodesSolidPaletteAndRawTilesOnOnePersistentStream() {
        val d = java.util.zip.Deflater()
        // First rect: 4x2 raw tile (type 0), 3-byte CPIXELs.
        val raw = ByteArrayOutputStream().also { o ->
            o.write(0)
            for (i in 0 until 8) { o.write(i); o.write(0); o.write(0) } // blue = i
        }.toByteArray()
        val z1 = zlib(d, raw)
        // Second rect (same stream): 4x2 packed palette, 2 colours, 1 bit per pixel.
        val pal = byteArrayOf(2, 0, 0, 255.toByte(), 0, 255.toByte(), 0, 0b1010_0000.toByte(), 0b0101_0000.toByte())
        val z2 = zlib(d, pal)
        val r = play {
            update(0, 0, 4, 2, 16) { writeInt(z1.size); write(z1) }
            update(0, 0, 4, 2, 16) { writeInt(z2.size); write(z2) }
        }
        assertTrue(r.error.toString(), r.error is java.io.EOFException)
        val red = argb(255, 0, 0); val green = argb(0, 255, 0)
        assertEquals(listOf(green, red, green, red, red, green, red, green), r.pixels.toList())
    }

    @Test fun zrleSolidAndRunLengthTilesDecode() {
        val d = java.util.zip.Deflater()
        val z = zlib(d, byteArrayOf(1, 7, 8, 9)) // solid: B=7 G=8 R=9
        val rle = zlib(d, byteArrayOf(128.toByte(), 1, 2, 3, 3, /* run 4 */ 4, 5, 6, 3)) // 2 runs of 4 over 4x2
        val r = play {
            update(0, 0, 4, 2, 16) { writeInt(z.size); write(z) }
            update(0, 0, 4, 2, 16) { writeInt(rle.size); write(rle) }
        }
        val a = argb(3, 2, 1); val b = argb(6, 5, 4)
        assertEquals(listOf(a, a, a, a, b, b, b, b), r.pixels.toList())
    }

    @Test fun oversizedZrleLengthIsRefusedWithoutAllocatingIt() {
        assertClean(play { update(0, 0, 4, 2, 16) { writeInt(RfbClient.MAX_ZRLE_COMPRESSED + 1) } }, "oversized ZRLE")
        assertClean(play { update(0, 0, 4, 2, 16) { writeInt(-1) } }, "oversized ZRLE")
    }

    @Test fun zrleRectOutsideTheDisplayIsRefused() {
        assertClean(play { update(0, 0, 100, 100, 16) { writeInt(0) } }, "outside the display")
    }

    @Test fun truncatedAndCorruptZrleDataIsAnIOException() {
        val d = java.util.zip.Deflater()
        val z = zlib(d, byteArrayOf(0, 1, 2, 3)) // raw tile needs 24 bytes, has 3
        val r = play { update(0, 0, 4, 2, 16) { writeInt(z.size); write(z) } }
        assertClean(r, "truncated ZRLE")
        val bad = byteArrayOf(1, 2, 3, 4, 5, 6)
        assertClean(play { update(0, 0, 4, 2, 16) { writeInt(bad.size); write(bad) } }, "corrupt ZRLE")
    }

    @Test fun zrleRunPastTheEndOfItsTileIsRefused() {
        val z = zlib(java.util.zip.Deflater(), byteArrayOf(128.toByte(), 1, 2, 3, 9)) // run of 10 > 8
        assertClean(play { update(0, 0, 4, 2, 16) { writeInt(z.size); write(z) } }, "past the end")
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
