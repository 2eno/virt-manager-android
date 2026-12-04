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

    private class Result(val error: Throwable?, val connected: Boolean, val clipboard: List<String>, val size: Pair<Int, Int>)

    /** Plays [script] (after a 3.8 handshake without auth) to a client, which then sees EOF. */
    private fun play(width: Int = 4, height: Int = 2, name: ByteArray = "vm".toByteArray(), nameLen: Int = name.size, script: DataOutputStream.() -> Unit = {}): Result {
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
        val transport = object : RfbClient.Transport {
            override val input: InputStream = ByteArrayInputStream(bytes.toByteArray())
            override val output: OutputStream = OutputStream.nullOutputStream()
            override fun close() = Unit
        }
        val client = RfbClient({ transport }, null, object : RfbClient.Listener {
            override fun onConnected(width: Int, height: Int, name: String) { connected = true }
            override fun onResize(width: Int, height: Int) = Unit
            override fun onFrame() = Unit
            override fun onClipboard(text: String) { clipboard += text }
            override fun onDisconnected(e: Throwable?) { error = e }
        })
        client.run()
        val (_, w, h) = client.snapshot(null)
        return Result(error, connected, clipboard, w to h)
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
}
