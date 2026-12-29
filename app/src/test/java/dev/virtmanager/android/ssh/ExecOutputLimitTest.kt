package dev.virtmanager.android.ssh

import com.jcraft.jsch.ChannelExec
import dev.virtmanager.android.data.ConnectionManager
import dev.virtmanager.android.libvirt.ExecResult
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** The limit on what [JschExecChannel] keeps of a command's output, with a fake JSch channel. */
class ExecOutputLimitTest {
    /**
     * A command that writes [stdoutBytes] and [stderrBytes] bytes, then ends with exit status 3.
     * With [FLOOD], it writes until it is stopped, or gives up if the app takes 64 MiB without
     * stopping it: code without a limit then fails the test rather than the JVM.
     *
     * Like JSch, it writes to stderr on one thread, "the connection", and [sendSignal] waits for
     * an answer that only comes while the app goes on reading the output: from stdout, or on the
     * connection's thread. [disconnect] ends both streams.
     */
    private class FakeJschChannel(private val stdoutBytes: Long, private val stderrBytes: Long = 0) : ChannelExec() {
        val events = CopyOnWriteArrayList<String>()
        @Volatile var connectionError: Throwable? = null
        @Volatile private var err: OutputStream? = null
        @Volatile private var closed = false
        private val connection = CountDownLatch(1)
        private val signalled = CountDownLatch(1)
        private val answered = CountDownLatch(1)

        /** How much to write now, out of [max], to a stream that got [written] of [total] bytes. */
        private fun next(max: Int, written: Long, total: Long): Int = when {
            closed -> 0
            total != FLOOD -> minOf(max.toLong(), total - written).toInt()
            written < 64L * 1024 * 1024 || signalled.await(2, TimeUnit.SECONDS) -> max
            else -> 0
        }

        /** The app took some more output. */
        private fun progress() {
            if (signalled.count == 0L) answered.countDown()
        }

        private val stdout = object : InputStream() {
            private var written = 0L

            override fun read(): Int = throw UnsupportedOperationException("read by blocks")

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                progress()
                val n = next(len, written, stdoutBytes)
                if (n == 0) {
                    // stdout stays open, and silent, until the command has written its stderr.
                    connection.await()
                    return -1
                }
                b.fill('o'.code.toByte(), off, off + n)
                written += n
                return n
            }
        }

        override fun setErrStream(out: OutputStream, dontclose: Boolean) { err = out }
        override fun getInputStream(): InputStream = stdout

        override fun connect(connectTimeout: Int) {
            thread(isDaemon = true) {
                try {
                    val block = ByteArray(16 * 1024) { 'e'.code.toByte() }
                    var written = 0L
                    while (true) {
                        val n = next(block.size, written, stderrBytes)
                        if (n == 0) break
                        err!!.write(block, 0, n)
                        written += n
                        progress()
                    }
                } catch (t: Throwable) {
                    connectionError = t
                } finally {
                    connection.countDown()
                }
            }
        }

        override fun sendSignal(signal: String) {
            signalled.countDown()
            events += if (answered.await(3, TimeUnit.SECONDS)) "signal $signal" else "signal $signal without an answer"
        }

        override fun disconnect() {
            if (!closed) events += "disconnect"
            closed = true
            connection.countDown()
        }

        override fun isConnected() = !closed
        override fun isClosed() = closed || (connection.count == 0L && stdoutBytes != FLOOD)
        override fun getExitStatus() = 3
    }

    private val channels = CopyOnWriteArrayList<FakeJschChannel>()

    @After fun closeChannels() = channels.forEach { it.disconnect() }

    private fun channel(stdout: Long, stderr: Long = 0) = FakeJschChannel(stdout, stderr).also { channels += it }

    /** Runs a command on [channel] as the app does. */
    private fun run(channel: FakeJschChannel): Result<ExecResult> = runBlocking {
        val runner = ExecRunner(maxChannels = 1, timeoutMs = 60_000) { JschExecChannel(channel, it) }
        withTimeout(30_000) { runCatching { runner.run("virsh list", null) } }
    }

    private fun assertTooLarge(maxBytes: Int, outcome: Result<ExecResult>) {
        val error = outcome.exceptionOrNull()
        assertTrue("got ${error ?: "a result of ${outcome.getOrNull()?.stdout?.length} chars"}", error is CommandOutputTooLargeException)
        assertEquals(maxBytes, (error as CommandOutputTooLargeException).maxBytes)
    }

    @Test fun aCommandThatFloodsStdoutIsStopped() {
        val channel = channel(stdout = FLOOD)
        assertTooLarge(MAX_OUT, run(channel))
        // The signal got its answer: the output was read, and dropped, until the channel closed.
        assertEquals(listOf("signal TERM", "disconnect"), channel.events)
    }

    @Test fun aCommandThatFloodsStderrIsStoppedWithoutBreakingTheConnection() {
        val channel = channel(stdout = 0, stderr = FLOOD)
        assertTooLarge(MAX_ERR, run(channel))
        // An exception here would end JSch's reading loop, and a signal sent from its thread
        // would wait in vain for the answer.
        assertEquals(null, channel.connectionError)
        assertEquals(listOf("signal TERM", "disconnect"), channel.events)
    }

    @Test fun outputUpToTheLimitIsKeptWhole() {
        val result = run(channel(stdout = MAX_OUT.toLong(), stderr = MAX_ERR.toLong())).getOrThrow()
        assertEquals(3, result.exitCode)
        assertEquals(MAX_OUT, result.stdout.length)
        assertEquals(MAX_ERR, result.stderr.length)
        assertTrue(result.stdout.all { it == 'o' } && result.stderr.all { it == 'e' })
    }

    @Test fun oneByteOverTheLimitIsTooMuch() {
        assertTooLarge(MAX_OUT, run(channel(stdout = MAX_OUT + 1L)))
        assertTooLarge(MAX_ERR, run(channel(stdout = 0, stderr = MAX_ERR + 1L)))
    }

    @Test fun aStoppedCommandGivesItsChannelBack() = runBlocking<Unit> {
        val runner = ExecRunner(maxChannels = 1, timeoutMs = 60_000) {
            JschExecChannel(if (it == "flood") channel(FLOOD) else channel(stdout = 2, stderr = 1), it)
        }
        withTimeout(30_000) {
            assertTooLarge(MAX_OUT, runCatching { runner.run("flood", null) })
            assertEquals(ExecResult(3, "oo", "e"), runner.run("next", null))
        }
    }

    @Test fun nothingIsKeptPastTheLimit() {
        val calls = mutableListOf<Int>()
        val output = BoundedOutput(10) { calls += it }
        output.write(ByteArray(10))
        assertEquals(10, output.text().length)
        repeat(3) { output.write(1) }
        assertEquals("", output.text())
        assertEquals("reported once", listOf(10), calls)
    }

    @Test fun theMessageGivesTheLimitAndIsShownAsItIs() {
        val e: IOException = CommandOutputTooLargeException(MAX_OUT)
        assertEquals("The host sent more than 16 MiB of output for one command, so the app stopped it.", e.message)
        assertEquals(e.message, ConnectionManager.friendly(e))
    }

    private companion object {
        const val MAX_OUT = JschExecChannel.MAX_STDOUT_BYTES
        const val MAX_ERR = JschExecChannel.MAX_STDERR_BYTES

        const val FLOOD = Long.MAX_VALUE
    }
}
