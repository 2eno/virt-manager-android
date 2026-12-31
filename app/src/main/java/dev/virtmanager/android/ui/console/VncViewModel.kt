package dev.virtmanager.android.ui.console

import android.graphics.Bitmap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.virtmanager.android.VirtManagerApp
import dev.virtmanager.android.data.ConnectionManager
import dev.virtmanager.android.vnc.PastePlan
import dev.virtmanager.android.vnc.RfbClient
import dev.virtmanager.android.vnc.typeKeys
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.concurrent.thread

data class VncUiState(
    val status: String = "Connecting…",
    val connected: Boolean = false,
    val needsPassword: Boolean = false,
    val error: String? = null,
    val desktopName: String? = null,
    val width: Int = 0,
    val height: Int = 0,
    val frame: Bitmap? = null,
    val frameId: Long = 0,
    /** Whether pasted text is still being typed. */
    val pasting: Boolean = false,
)

class VncViewModel internal constructor(
    val vmName: String,
    /**
     * Opens a stream to the VM's display, or returns null if it needs a password and none was
     * given. If its caller is cancelled meanwhile, it must close what it opened and throw, as
     * SshSession's channels do: the stream of an attempt replaced by a newer one is never used.
     */
    private val openDisplay: suspend (password: String?) -> RfbClient.Transport?,
) : ViewModel() {
    constructor(app: VirtManagerApp, connectionId: String, vmName: String) :
        this(vmName, { password -> openVncDisplay(app, connectionId, vmName, password) })

    private val _state = MutableStateFlow(VncUiState())
    val state = _state.asStateFlow()

    var client: RfbClient? = null
        private set
    private val frames = Channel<Unit>(Channel.CONFLATED)
    private val bitmaps = arrayOfNulls<Bitmap>(2)
    private var pixels: IntArray? = null
    private var back = 0

    /** The connection attempt in progress, if any. Declared before init, which starts the first one. */
    private var attempt: Job? = null

    private var pasteJob: Job? = null

    /** Whether the display is off screen, between [pause] and [resume]. */
    private var paused = false

    init {
        viewModelScope.launch(Dispatchers.Default) {
            for (unit in frames) render()
        }
        start(null)
    }

    /**
     * Starts a connection attempt. An attempt still in progress is cancelled first: two attempts
     * finishing one after the other would each start a client, and only the last one is ever closed.
     */
    private fun start(password: String?) {
        attempt?.cancel()
        attempt = viewModelScope.launch {
            _state.update { it.copy(status = "Opening tunnel…", error = null, needsPassword = false) }
            try {
                val transport = openDisplay(password)
                if (transport == null) {
                    _state.update { it.copy(needsPassword = true, status = "Password required") }
                    return@launch
                }
                _state.update { it.copy(status = "Connecting to display…") }
                val c = RfbClient({ transport }, password, listener(++generation))
                // The app may have gone to the background while the connection was opening.
                if (paused) c.pause()
                client = c
                thread(name = "vnc-$vmName", isDaemon = true) { c.run() }
            } catch (e: CancellationException) {
                throw e // replaced by a newer attempt, or the screen is gone: not a failure to show
            } catch (t: Throwable) {
                _state.update { it.copy(status = "Failed", error = ConnectionManager.friendly(t)) }
            }
        }
    }

    /** Bumped per client, so a closed client's late events can't overwrite the new one's state. */
    @Volatile private var generation = 0

    private fun listener(gen: Int) = object : RfbClient.Listener {
        private val current get() = gen == generation

        override fun onConnected(width: Int, height: Int, name: String) {
            if (!current) return
            _state.update { it.copy(connected = true, status = "Connected", desktopName = name, width = width, height = height) }
        }

        override fun onResize(width: Int, height: Int) {
            if (current) _state.update { it.copy(width = width, height = height) }
        }

        override fun onFrame() {
            if (current) frames.trySend(Unit)
        }

        override fun onDisconnected(error: Throwable?) {
            if (!current) return
            val auth = error is RfbClient.AuthException
            _state.update {
                it.copy(
                    connected = false,
                    status = "Disconnected",
                    needsPassword = auth,
                    error = error?.let { e -> if (auth) e.message else ConnectionManager.friendly(e) },
                )
            }
        }
    }

    /** Double-buffered: write pixels into the back bitmap off the main thread, then publish it. */
    private fun render() {
        val c = client ?: return
        try {
            draw(c)
        } catch (t: Throwable) {
            // Runs on a plain coroutine: an uncaught error here would take the whole app down.
            pixels = null
            bitmaps.fill(null)
            c.close()
            _state.update { it.copy(connected = false, status = "Disconnected", error = "Can't show the display: ${t.message ?: t.javaClass.simpleName}") }
        }
    }

    private fun draw(c: RfbClient) {
        val (buf, w, h) = c.snapshot(pixels)
        pixels = buf
        if (w <= 0 || h <= 0) return
        var bmp = bitmaps[back]
        if (bmp == null || bmp.width != w || bmp.height != h) {
            bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            bitmaps[back] = bmp
        }
        bmp!!.setPixels(buf, 0, w, 0, 0, w, h)
        _state.update { it.copy(frame = bmp, frameId = it.frameId + 1) }
        back = 1 - back
    }

    /** Types [keys] into the guest. Ignored while an earlier paste is still being typed. */
    fun paste(keys: PastePlan.Keys) {
        val c = client ?: return
        if (pasteJob?.isActive == true) return
        _state.update { it.copy(pasting = true) }
        pasteJob = viewModelScope.launch(Dispatchers.Default) { c.typeKeys(keys.combos) }
            .apply { invokeOnCompletion { _state.update { it.copy(pasting = false) } } }
    }

    /**
     * Stops the display while it is off screen (app in the background, screen off): no frame is
     * asked for, so none is sent, and the connection stays open for [resume]. A paste stops too:
     * nothing is typed into a guest that can't be seen.
     */
    fun pause() {
        paused = true
        pasteJob?.cancel()
        client?.pause()
    }

    /** Shows the display again, with what changed while it was paused. */
    fun resume() {
        paused = false
        client?.resume()
    }

    fun reconnect(password: String?) {
        generation++ // the old client's "disconnected" must not show over the new attempt
        client?.close()
        start(password)
    }

    override fun onCleared() {
        client?.close()
        frames.close()
    }
}

/**
 * Opens a stream to [vmName]'s VNC display over the connection [connectionId], or returns null if
 * the display has a password and [password] is null.
 */
private suspend fun openVncDisplay(
    app: VirtManagerApp,
    connectionId: String,
    vmName: String,
    password: String?,
): RfbClient.Transport? {
    val conn = app.connections.connect(connectionId)
    val def = conn.virsh.definition(vmName)
    val vnc = def.vnc ?: error("This VM has no VNC display")
    if (vnc.hasPassword && password == null) return null
    // Look the display up afresh on every (re)connect: after a restart of the VM its
    // automatic port may have changed. The display is reached over an SSH channel, not a
    // local port forward, which any other app on the device could connect to.
    val channel = if (vnc.socket != null) {
        conn.ssh.openSocketStream(vnc.socket)
    } else {
        val remote = vnc.port ?: conn.virsh.vncDisplay(vmName)?.let { d ->
            d.substringAfterLast(':').toIntOrNull()?.let { 5900 + it }
        } ?: error("The VM's VNC port is unknown (is it running?)")
        val listen = vnc.listen?.takeUnless { it == "0.0.0.0" || it == "::" || it.isBlank() } ?: "127.0.0.1"
        conn.ssh.openStream(listen, remote)
    }
    return object : RfbClient.Transport {
        override val input = channel.input
        override val output = channel.output
        override fun close() = channel.close()
    }
}
