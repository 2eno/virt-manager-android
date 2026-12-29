package dev.virtmanager.android.ssh

import dev.virtmanager.android.data.ConnectionManager
import dev.virtmanager.android.libvirt.ExecResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.InputStream

/** The caps on buffered command output: stdout via [readCapped], stderr via [CappedSink]. */
class OutputLimitTest {
    /** Endless zeros; counts what was read so a test can see that reading stopped early. */
    private class Endless : InputStream() {
        var served = 0L
        override fun read() = 0.also { served++ }
        override fun read(b: ByteArray, off: Int, len: Int): Int { served += len; return len }
    }

    @Test fun stdoutWithinLimitIsKept() {
        val data = ByteArray(1000) { it.toByte() }
        assertArrayEquals(data, readCapped(data.inputStream(), 1000))
    }

    @Test fun stdoutOverLimitFailsAndStopsReading() {
        val source = Endless()
        try {
            readCapped(source, 100_000)
            fail("expected OutputLimitExceededException")
        } catch (e: OutputLimitExceededException) {
            assertEquals("stdout", e.stream)
            assertTrue(e.message!!.contains("stdout"))
        }
        // Bounded: at most one buffer past the cap was ever read.
        assertTrue("served ${source.served}", source.served <= 100_000 + 16 * 1024)
    }

    @Test fun stderrOverLimitIsDroppedAndReportedOnce() {
        var calls = 0
        val sink = CappedSink(10) { calls++ }
        sink.write(ByteArray(10) { 'a'.code.toByte() })
        assertFalse(sink.exceeded)
        sink.write(byteArrayOf(1, 2, 3), 0, 3)
        sink.write(byteArrayOf(4), 0, 1)
        assertTrue(sink.exceeded)
        assertEquals(1, calls)
        assertEquals("aaaaaaaaaa", sink.text())
    }

    @Test fun runnerPropagatesTheException() {
        var closed = false
        val channel = object : ExecChannel {
            override fun start(stdin: ByteArray?) {}
            override fun await(): ExecResult = readCapped(Endless(), 1000).let { ExecResult(0, "", "") }
            override fun signal(name: String) {}
            override fun close() { closed = true }
        }
        val runner = ExecRunner(maxChannels = 1, timeoutMs = 10_000) { channel }
        val error = runCatching { runBlocking { runner.run("virsh dumpxml x", null) } }.exceptionOrNull()
        assertTrue("got $error", error is OutputLimitExceededException)
        assertTrue(closed)
    }

    @Test fun theMessageIsShownAsItIs() {
        val e = OutputLimitExceededException("stdout", MAX_STDOUT_BYTES)
        assertEquals("The command was stopped: its stdout exceeded the limit of 16 MiB.", e.message)
        assertEquals(e.message, ConnectionManager.friendly(e))
    }

    @Test fun defaults() {
        assertEquals(16L * 1024 * 1024, MAX_STDOUT_BYTES)
        assertEquals(1024L * 1024, MAX_STDERR_BYTES)
    }
}
