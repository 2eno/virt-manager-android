package dev.virtmanager.android.ui.console

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.virtmanager.android.VirtManagerApp
import dev.virtmanager.android.data.ConnectionManager
import dev.virtmanager.android.ssh.SshSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.OutputStream

data class SerialUiState(
    val lines: List<String> = emptyList(),
    val connected: Boolean = false,
    val error: String? = null,
)

class SerialViewModel(
    private val app: VirtManagerApp,
    private val connectionId: String,
    val vmName: String,
    private val openPty: suspend () -> SshSession.PtyChannel = {
        val conn = app.connections.connect(connectionId)
        conn.ssh.openPty(conn.virsh.consoleCommand(vmName))
    },
) : ViewModel() {
    private val _state = MutableStateFlow(SerialUiState())
    val state = _state.asStateFlow()
    @Volatile private var pty: SshSession.PtyChannel? = null
    @Volatile private var writer: SerialWriter? = null
    private var connection: Job? = null
    private val terminal = LineTerminal()

    init {
        connect()
    }

    /** Opens the console, unless it is already open or opening: a second channel would be lost. */
    fun connect() {
        if (connection?.isActive == true) return
        connection = viewModelScope.launch(Dispatchers.IO) { runConsole() }
    }

    private suspend fun CoroutineScope.runConsole() {
        try {
            val channel = openPty()
            pty = channel
            val input = SerialWriter(channel.output)
            try {
                // onCleared may have run before it could see the channel.
                ensureActive()
                _state.update { it.copy(connected = true, error = null) }
                launch {
                    input.run { e ->
                        _state.update { it.copy(error = ConnectionManager.friendly(e)) }
                        // No more input gets through: end the read loop too, so the user can reconnect.
                        runCatching { channel.close() }
                    }
                }
                writer = input
                // A Reader decodes UTF-8 sequences that straddle read boundaries correctly.
                val reader = channel.input.reader(Charsets.UTF_8)
                val buf = CharArray(8192)
                var shown = 0L
                while (true) {
                    val n = reader.read(buf)
                    if (n < 0) break
                    val text = String(buf, 0, n)
                    synchronized(terminal) { terminal.feed(text) }
                    // Copying the whole scrollback for every read is quadratic under a flood of
                    // output; show at most every 50 ms while more is waiting.
                    val now = System.nanoTime()
                    if (!reader.ready() || now - shown > 50_000_000) {
                        shown = now
                        _state.update { it.copy(lines = synchronized(terminal) { terminal.snapshot() }) }
                    }
                }
                _state.update { it.copy(lines = synchronized(terminal) { terminal.snapshot() }) }
                _state.update { it.copy(connected = false) }
            } finally {
                input.close()
                channel.close()
            }
        } catch (t: Throwable) {
            _state.update { it.copy(connected = false, error = ConnectionManager.friendly(t)) }
        }
    }

    fun send(text: String) = write(text.toByteArray(Charsets.UTF_8))

    fun write(bytes: ByteArray) {
        writer?.write(bytes)
    }

    fun clear() {
        synchronized(terminal) { terminal.clear() }
        _state.update { it.copy(lines = emptyList()) }
    }

    override fun onCleared() {
        // Closing writes to the network, and onCleared runs on the main thread.
        val p = pty ?: return
        closing.launch { runCatching { p.close() } }
    }

    private companion object {
        /** Outlives the view models, whose own scope is already cancelled in onCleared. */
        val closing = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}

/**
 * Writes console input to [output] in the order of the [write] calls. [run] is the only place that
 * touches the stream and must be started once, so chunks can neither overtake nor interleave.
 */
class SerialWriter(private val output: OutputStream) {
    private val queue = Channel<ByteArray>(Channel.UNLIMITED)

    /** Queues [bytes] without blocking; dropped once the writer is closed. */
    fun write(bytes: ByteArray) {
        queue.trySend(bytes)
    }

    /** Writes queued input until [close]. The first failure closes the writer and goes to [onError]. */
    suspend fun run(onError: (Exception) -> Unit) {
        for (bytes in queue) {
            try {
                output.write(bytes)
                output.flush()
            } catch (e: Exception) {
                close()
                onError(e)
                return
            }
        }
    }

    /** Drops input that is still queued and ends [run]; does not close [output]. */
    fun close() = queue.cancel()
}

/**
 * A deliberately tiny terminal model: tracks lines and a cursor column, understands CR, LF,
 * backspace, tabs and the ANSI erase sequences, and drops all other escape sequences. Enough for
 * boot logs, getty logins and shells on a serial line without pulling in a full VT100 emulator.
 */
class LineTerminal(private val maxLines: Int = 2000, private val maxColumns: Int = 1024) {
    private val lines = ArrayDeque<StringBuilder>().apply { add(StringBuilder()) }
    private var col = 0
    private var escState = 0 // 0 none, 1 after ESC, 2 CSI, 3 OSC, 4 charset or line attribute
    private var escLength = 0
    private val csiParams = StringBuilder() // bounded by MAX_ESCAPE
    private var cursorHome = false // the last thing received was "cursor home"

    fun feed(text: String) {
        for (ch in text) {
            // An escape sequence that never ends must not swallow all later output.
            if (escState >= 2 && ++escLength > MAX_ESCAPE) escState = 0
            when (escState) {
                1 -> {
                    escLength = 0
                    csiParams.setLength(0)
                    escState = when (ch) {
                        '[' -> 2
                        ']' -> 3
                        '(', ')', '*', '+', '#' -> 4
                        else -> 0
                    }
                }
                2 -> if (ch in '@'..'~') {
                    escState = 0
                    csi(ch)
                } else {
                    csiParams.append(ch)
                }
                3 -> if (ch == '\u0007') escState = 0 else if (ch == '\u001b') escState = 1
                4 -> escState = 0 // the one byte naming the charset or attribute
                else -> handle(ch)
            }
        }
    }

    private fun csi(final: Char) {
        val params = csiParams.toString()
        val mode = params.removePrefix("?").substringBefore(';').ifEmpty { "0" }.toIntOrNull()
        when (final) {
            'J' -> when (mode) {
                // The cursor is always on the last line, so nothing is below it. From "cursor home"
                // it is the whole screen: that is what `clear` sends on vt100, vt220 and linux.
                0 -> if (cursorHome) clear() else eraseToEndOfLine()
                1 -> eraseFromStartOfLine() // earlier lines are kept
                2, 3 -> clear()
            }
            'K' -> when (mode) {
                0 -> eraseToEndOfLine()
                1 -> eraseFromStartOfLine()
                2 -> lines.last().setLength(0)
            }
        }
        cursorHome = (final == 'H' || final == 'f') && params.split(';').all { it == "" || it == "1" }
    }

    private fun eraseToEndOfLine() {
        val line = lines.last()
        if (col < line.length) line.setLength(col)
    }

    /** Blanks the line up to and including the cursor; the text after it stays in place. */
    private fun eraseFromStartOfLine() {
        val line = lines.last()
        for (i in 0 until minOf(col + 1, line.length)) line.setCharAt(i, ' ')
    }

    private fun handle(ch: Char) {
        if (ch != '\u001b') cursorHome = false
        when (ch) {
            '\u001b' -> escState = 1
            '\n' -> newLine()
            '\r' -> col = 0
            '\b' -> if (col > 0) col--
            '\t' -> repeat(8 - col % 8) { put(' ') }
            '\u0007' -> Unit
            else -> if (ch >= ' ') put(ch)
        }
    }

    private fun put(ch: Char) {
        // Wrap instead of growing one line without limit (e.g. output without newlines).
        if (col >= maxColumns) newLine()
        val line = lines.last()
        while (line.length < col) line.append(' ')
        if (col < line.length) line.setCharAt(col, ch) else line.append(ch)
        col++
    }

    private fun newLine() {
        lines.addLast(StringBuilder())
        col = 0
        while (lines.size > maxLines) lines.removeFirst()
    }

    fun clear() {
        lines.clear()
        lines.add(StringBuilder())
        col = 0
    }

    fun snapshot(): List<String> = lines.map { it.toString() }

    private companion object {
        const val MAX_ESCAPE = 256
    }
}
