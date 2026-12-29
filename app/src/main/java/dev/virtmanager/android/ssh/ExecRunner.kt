package dev.virtmanager.android.ssh

import com.jcraft.jsch.ChannelExec
import dev.virtmanager.android.libvirt.CommandRunner
import dev.virtmanager.android.libvirt.ExecResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlin.concurrent.thread

/** An SSH "exec" channel that runs one command, reduced to what [ExecRunner] needs. */
internal interface ExecChannel {
    /**
     * Opens the channel and starts the command, then writes [stdin] to it, if not null, and
     * closes the command's stdin. Blocking: JSch waits up to 15 s for the server to open the
     * channel, then up to 15 s for it to accept the command.
     *
     * @throws IOException or [com.jcraft.jsch.JSchException] if the channel can't be opened or
     *   was closed meanwhile.
     */
    fun start(stdin: ByteArray?)

    /**
     * Waits for the command to end and returns its result. Blocking, with no time limit of its
     * own: [close], called from another thread, makes it return soon.
     *
     * @throws CommandOutputTooLargeException if the command wrote more than the app keeps. It was
     *   then stopped, like a command whose time is up.
     */
    fun await(): ExecResult

    /**
     * Asks the SSH server to send the signal [name], such as "TERM", to the command. Blocking.
     * May throw: servers older than OpenSSH 7.9 refuse the request.
     */
    fun signal(name: String)

    /** Closes the channel. Can be called from any thread, more than once. */
    fun close()
}

/**
 * Runs each command on its own channel from [open], with at most [maxChannels] channels at a
 * time. A command waits for a free channel without blocking a thread, and its caller can be
 * cancelled while it waits.
 *
 * A command has [timeoutMs] from the moment it gets a channel. Past that, it is sent a TERM
 * signal, its channel is closed and [CommandTimeoutException] is thrown. Closing alone would
 * leave the command running on the host, where the SSH server counts it against MaxSessions
 * until it ends.
 *
 * A cancelled caller stops waiting at once, but its command keeps its channel until it ends or
 * its time is up, like any other. The command would go on on the host anyway: giving its channel
 * back earlier would let commands pile up on the server beyond [maxChannels], until it refuses
 * every new channel, the serial console's included.
 */
internal class ExecRunner(
    maxChannels: Int,
    private val timeoutMs: Long,
    private val open: (command: String) -> ExecChannel,
) : CommandRunner {
    private val permits = Semaphore(maxChannels)

    // Commands run here rather than in their caller, which may stop waiting for them.
    private val running = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override suspend fun run(command: String, stdin: String?): ExecResult {
        permits.acquire()
        val execution = running.async { execute(command, stdin) }
        // Runs even if the execution never started.
        execution.invokeOnCompletion { permits.release() }
        return execution.await()
    }

    private suspend fun execute(command: String, stdin: String?): ExecResult {
        val channel = open(command)
        return coroutineScope {
            // Never fails: an error caused by the signal or by closing the channel, such as JSch's
            // "channel is broken" while it writes stdin, must not replace the timeout.
            val result = async { runCatching { channel.start(stdin?.toByteArray()); channel.await() } }
            try {
                val done = withTimeoutOrNull(timeoutMs) { result.await() }
                if (done == null) {
                    runCatching { channel.signal("TERM") }
                    throw CommandTimeoutException(timeoutMs)
                }
                done.getOrThrow()
            } finally {
                // Makes the blocking part return; this scope then waits for it.
                channel.close()
            }
        }
    }
}

/**
 * A command didn't end within its time limit. Its channel was closed and, if the SSH server
 * allows it (OpenSSH 7.9 or later), the command was sent a TERM signal.
 */
class CommandTimeoutException(val timeoutMs: Long) : IOException(
    // Without the word "timeout": ConnectionManager.friendly would show "Connection timed out".
    "The host didn't finish the command within ${duration(timeoutMs)}.",
)

/**
 * A command wrote more than [maxBytes] to its stdout or its stderr. It was stopped as for a
 * [CommandTimeoutException]; what it wrote is dropped, since half an XML document or a list cut
 * short must not pass for the whole.
 */
class CommandOutputTooLargeException(val maxBytes: Int) : IOException(
    "The host sent more than ${maxBytes / (1024 * 1024)} MiB of output for one command, so the app stopped it.",
)

private fun duration(ms: Long): String = if (ms % 60_000 == 0L) "${ms / 60_000} min" else "$ms ms"

internal class JschExecChannel(private val channel: ChannelExec, command: String) : ExecChannel {
    private enum class State { NEW, OPENING, OPEN, CLOSED }

    private val out = BoundedOutput(MAX_STDOUT_BYTES, ::stopTooLarge)
    private val err = BoundedOutput(MAX_STDERR_BYTES, ::stopTooLarge)
    private val stdout: InputStream
    @Volatile private var tooLarge: CommandOutputTooLargeException? = null
    private var state = State.NEW // guarded by this

    init {
        channel.setCommand(command)
        channel.setErrStream(err, true)
        // JSch wants the streams before connect().
        stdout = channel.inputStream
    }

    override fun start(stdin: ByteArray?) {
        val input = if (stdin != null) channel.outputStream else null
        synchronized(this) {
            if (state == State.CLOSED) throw IOException(STOPPED)
            state = State.OPENING
        }
        channel.connect(15_000)
        synchronized(this) {
            if (state == State.CLOSED) {
                channel.disconnect()
                throw IOException(STOPPED)
            }
            state = State.OPEN
        }
        input?.use { it.write(stdin!!); it.flush() }
    }

    override fun await(): ExecResult {
        // Ends when the command has closed its stdout, or when close() closed the channel. Past the
        // limit it goes on reading until then, and [out] drops the rest: once its buffer is full,
        // JSch would stop reading the connection, the answer to the TERM signal included.
        stdout.copyTo(out, 16 * 1024)
        // The exit status arrives just before the server closes the channel.
        while (!channel.isClosed) Thread.sleep(5)
        tooLarge?.let { throw it }
        return ExecResult(channel.exitStatus, out.text(), err.text())
    }

    /**
     * Stops the command because it wrote more than [maxBytes]. On a thread of its own: JSch writes
     * to [err] on the one thread that reads the connection, which the signal waits for.
     */
    private fun stopTooLarge(maxBytes: Int) {
        tooLarge = CommandOutputTooLargeException(maxBytes)
        thread(name = "stop-command", isDaemon = true) {
            runCatching { signal("TERM") }
            close()
        }
    }

    override fun signal(name: String) {
        // OpenSSH drops the whole connection on a request for a channel it has already freed.
        // This check leaves a short window, when the command ends by itself at the moment of its
        // timeout: the connection is then lost, with the consoles and VNC tunnels on it, and the
        // next command reconnects.
        if (channel.isConnected && !channel.isClosed) channel.sendSignal(name)
    }

    override fun close() = synchronized(this) {
        // Not while JSch opens the channel: it would drop the channel from its list before the
        // server confirms it, and leave it open on the server. start() closes it once open.
        if (state != State.OPENING) channel.disconnect()
        state = State.CLOSED
    }

    internal companion object {
        private const val STOPPED = "The command was stopped before it started"

        /**
         * The most a command may write. Meant to be far above any legitimate output: the XML of a
         * VM takes a few KiB, and the largest commands read that of every VM or snapshot at once.
         */
        const val MAX_STDOUT_BYTES = 16 * 1024 * 1024

        /** Error messages only. */
        const val MAX_STDERR_BYTES = 1024 * 1024
    }
}

/**
 * Keeps up to [maxBytes] bytes. A write past that is dropped, and the first one calls
 * [onTooLarge] with [maxBytes].
 *
 * Never throws: JSch lets an exception from a command's stderr stream end its reading loop, and
 * with it the whole connection, consoles and VNC tunnels included.
 */
internal class BoundedOutput(private val maxBytes: Int, private val onTooLarge: (Int) -> Unit) : OutputStream() {
    private var kept = ByteArrayOutputStream()
    private var full = false

    override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

    @Synchronized override fun write(b: ByteArray, off: Int, len: Int) {
        if (full) return
        if (len > maxBytes - kept.size()) {
            full = true
            // Frees the memory now: the command may take a while to stop.
            kept = ByteArrayOutputStream()
            onTooLarge(maxBytes)
        } else {
            kept.write(b, off, len)
        }
    }

    @Synchronized fun text(): String = kept.toString(Charsets.UTF_8.name())
}
