package dev.virtmanager.android.data

import dev.virtmanager.android.libvirt.VirshClient
import dev.virtmanager.android.libvirt.VirshException
import dev.virtmanager.android.ssh.HostKeyVerifier
import dev.virtmanager.android.ssh.SshChain
import dev.virtmanager.android.ssh.SshHop
import dev.virtmanager.android.ssh.SshHopException
import dev.virtmanager.android.ssh.SshSession
import dev.virtmanager.android.ssh.SshTarget
import dev.virtmanager.android.ssh.TunnelOpenException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

sealed interface ConnectionStatus {
    data object Disconnected : ConnectionStatus
    data object Connecting : ConnectionStatus
    data object Connected : ConnectionStatus
    data class Failed(val message: String) : ConnectionStatus
}

data class HostKeyPrompt(
    val host: String,
    val port: Int,
    val keyType: String,
    val fingerprint: String,
    val changed: Boolean,
    /** Which hop asks, e.g. "Jump host nas"; null without jump hosts. */
    val hop: String?,
    internal val answer: CompletableDeferred<Boolean>,
) {
    fun respond(trust: Boolean) { answer.complete(trust) }
}

class LiveConnection(
    val profile: ConnectionProfile,
    val ssh: SshSession,
    val virsh: VirshClient,
)

/** Owns the SSH sessions for all open connections (the "connection list" of virt-manager). */
class ConnectionManager(
    private val repository: ConnectionRepository,
    private val decrypt: (String?) -> String? = SecretCipher::decrypt,
) {

    private val pool = ConnectionPool<LiveConnection>(isAlive = { it.ssh.isConnected }, close = { it.ssh.close() })
    private val prompts = HostKeyPrompts()

    val status: StateFlow<Map<String, ConnectionStatus>> = pool.status

    val hostKeyPrompt: StateFlow<HostKeyPrompt?> = prompts.current

    /**
     * Asks the user about an unknown host key. The question is withdrawn (key rejected) if
     * [caller] is cancelled: the screen that wanted the connection is gone.
     */
    private fun verifier(hop: String?, caller: Job?) = HostKeyVerifier { host, port, type, fp, changed ->
        prompts.ask(host, port, type, fp, changed, hop, caller)
    }

    /** Whether the user must type the password of [profile]: none is saved, or it can't be read any more. */
    fun needsPassword(profile: ConnectionProfile): Boolean =
        profile.authMethod == AuthMethod.PASSWORD && pool.password(profile.id) == null &&
            (profile.encryptedPassword == null || isUnreadable(profile.encryptedPassword, decrypt))

    /** The first profile on the way to [profile] (jump hosts first) that still needs a password. */
    fun passwordNeededFor(profile: ConnectionProfile, all: List<ConnectionProfile>): ConnectionProfile? =
        runCatching { JumpChain.resolve(profile) { id -> all.firstOrNull { it.id == id } } }
            .getOrDefault(listOf(profile)).firstOrNull(::needsPassword)

    /**
     * Keeps a password the user typed for [id] until the server refuses it or the app ends.
     */
    fun rememberPassword(id: String, password: String) = pool.rememberPassword(id, password)

    fun get(id: String): LiveConnection? = pool.get(id)

    /**
     * Returns an open connection, (re)connecting if necessary. [password] is a one-off password
     * entered by the user for profiles that don't store one.
     *
     * A live connection is returned at once. Otherwise only a connection attempt to the same
     * [id] is waited for: an unreachable host does not hold up connections to other hosts. The one
     * thing they share is the host key dialog, which asks one question at a time. See
     * [ConnectionPool.connect] for errors and cancellation.
     *
     * @param automatic true if the user did not ask for this attempt (polling, loading a screen):
     * after a failure it may then be refused, see [ReconnectGate].
     */
    suspend fun connect(id: String, password: String? = null, automatic: Boolean = false): LiveConnection =
        pool.connect(id, password, automatic) { passwordOf -> open(id, passwordOf) }

    /**
     * Opens the SSH session to [id] through its jump hosts, then checks that virsh works on it
     * unless the profile is SSH only. If the check fails or the caller is cancelled, the session is
     * closed; [SshChain.connect] and [SshSession.connect] close what they open themselves.
     *
     * @param passwordOf the passwords typed by the user, by profile id.
     */
    private suspend fun open(id: String, passwordOf: (String) -> String?): LiveConnection {
        val profile = repository.get(id) ?: error("Unknown connection")
        val all = repository.connections.first().orEmpty()
        val chain = JumpChain.resolve(profile) { jumpId -> all.firstOrNull { it.id == jumpId } }
        val caller = currentCoroutineContext()[Job]
        val hops = chain.mapIndexed { i, p ->
            val label = when {
                chain.size == 1 -> null
                i < chain.lastIndex -> "Jump host ${p.name}"
                else -> "Host ${p.name}"
            }
            SshHop(p.id, p.name, sshTarget(p, passwordOf), verifier(label, caller))
        }
        val ssh = SshChain.connect(hops, repository)
        try {
            val conn = LiveConnection(profile, ssh, VirshClient(ssh, profile.libvirtUri, profile.useSudo))
            // Validate that virsh works before declaring success.
            // A cancellation is not a virsh failure: it goes on unchanged.
            if (!profile.sshOnly) {
                try {
                    conn.virsh.virsh("uri")
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    throw virshCheckFailed(t)
                }
            }
            return conn
        } catch (t: Throwable) {
            // Closing writes to the network: not on the caller's (main) thread, even once cancelled.
            withContext(NonCancellable + Dispatchers.IO) { ssh.close() }
            throw t
        }
    }

    /**
     * @throws UnreadableCredentialException if a saved credential that [p] logs in with can't be
     * decrypted, unless it is a password the user has typed meanwhile.
     */
    private fun sshTarget(p: ConnectionProfile, passwordOf: (String) -> String?): SshTarget {
        val password = decrypt(p.encryptedPassword) ?: passwordOf(p.id)
        fun check(encrypted: String?, what: String) {
            if (isUnreadable(encrypted, decrypt)) throw UnreadableCredentialException(what, p.name)
        }
        when (p.authMethod) {
            AuthMethod.PASSWORD -> if (password == null) check(p.encryptedPassword, "password")
            AuthMethod.KEY -> {
                check(p.encryptedPrivateKey, "private key")
                check(p.encryptedKeyPassphrase, "key passphrase")
            }
        }
        return SshTarget(
            host = p.host,
            port = p.port,
            username = p.username,
            password = password,
            privateKey = if (p.authMethod == AuthMethod.KEY) decrypt(p.encryptedPrivateKey) else null,
            keyPassphrase = decrypt(p.encryptedKeyPassphrase),
            compression = p.compression,
        )
    }

    fun disconnect(id: String) = pool.disconnect(id)

    fun disconnectAll() = pool.disconnectAll()

    companion object {
        /** The error for a connection whose `virsh uri` check failed with [t]. */
        internal fun virshCheckFailed(t: Throwable) =
            IllegalStateException("Connected via SSH but virsh failed: ${t.message}", t)

        fun friendly(t: Throwable): String {
            if (t is SshHopException) {
                val target = "${t.hop.target.host}" + if (t.hop.target.port != 22) ":${t.hop.target.port}" else ""
                return "${if (t.isJump) "Jump host" else "Host"} ${t.hop.name} ($target): ${friendly(t.cause ?: t)}"
            }
            generateSequence(t) { it.cause }.filterIsInstance<TunnelOpenException>().firstOrNull()?.let { return it.message ?: "Jump host tunnel failed" }
            // JSch wraps what the known hosts throw.
            generateSequence(t) { it.cause }.filterIsInstance<UnreadableDataException>().firstOrNull()?.let { return it.message.orEmpty() }
            val msg = t.message ?: t.javaClass.simpleName
            return when {
                // First: these contain names and libvirt's own errors, which may look like one of the SSH errors below.
                t is UnreadableCredentialException -> msg
                generateSequence(t) { it.cause }.any { it is VirshException } -> msg
                isAuthFailure(msg) -> "Authentication failed"
                msg.contains("UnknownHostException", true) || t is java.net.UnknownHostException -> "Unknown host"
                msg.contains("timeout", true) || msg.contains("timed out", true) -> "Connection timed out"
                msg.contains("Connection refused", true) -> "Connection refused"
                msg.contains("EHOSTUNREACH", true) || msg.contains("No route to host", true) ->
                    "The host can't be reached (no route to host): it is down, hanging, rebooting or not on this network"
                isHostKeyRejected(msg) -> "Host key rejected"
                else -> msg
            }
        }

        /**
         * Whether [t] means that the server refused the credentials: JSch's "Auth fail" or
         * "Auth cancel", or the server hanging up with "Too many authentication failures"
         * (OpenSSH's MaxAuthTries). [friendly] shows such an error as "Authentication failed"; it
         * is the only error that makes [ConnectionPool] forget the password, so that the user is
         * asked again. [t] is the error of one hop: unwrap a [SshHopException] first.
         */
        internal fun isAuthFailure(t: Throwable): Boolean = isAuthFailure(t.message ?: t.javaClass.simpleName)

        /** Whether the host key behind [t], one hop's error, was not accepted. */
        internal fun isHostKeyRejected(t: Throwable): Boolean = isHostKeyRejected(t.message ?: t.javaClass.simpleName)

        private fun isHostKeyRejected(msg: String): Boolean =
            msg.contains("reject HostKey", true) || msg.contains("HostKey has been changed", true)

        private fun isAuthFailure(msg: String): Boolean =
            msg.contains("Auth fail", true) || msg.contains("Auth cancel", true) ||
                msg.contains("Too many authentication failures", true)
    }
}

/**
 * The state of the connections behind [ConnectionManager], kept apart from SSH so that it can
 * be tested without a network: the open connections, their [ConnectionStatus], and the passwords
 * the user typed. Each id has its own lock: an unreachable host never holds up the others, and a
 * live connection is returned without taking any lock. The maps are concurrent because
 * connections to different ids run at the same time.
 *
 * @param isAlive whether an open connection still works.
 * @param close closes a connection; must not throw.
 * @param now a monotonic clock in milliseconds, for the delays between automatic attempts.
 */
internal class ConnectionPool<C : Any>(
    private val isAlive: (C) -> Boolean,
    private val close: (C) -> Unit,
    now: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private val gate = ReconnectGate(now)
    private val live = ConcurrentHashMap<String, C>()
    private val passwords = ConcurrentHashMap<String, String>()

    // Shortcut: one Mutex per id ever connected, never removed; the saved profiles bound their
    // number. Switch to reference-counted locks if ids ever become unbounded.
    private val locks = ConcurrentHashMap<String, Mutex>()

    private val _status = MutableStateFlow<Map<String, ConnectionStatus>>(emptyMap())
    val status: StateFlow<Map<String, ConnectionStatus>> = _status.asStateFlow()

    private fun setStatus(id: String, s: ConnectionStatus) = _status.update { it + (id to s) }

    /** The password the user typed for [id], if any. */
    fun password(id: String): String? = passwords[id]

    /**
     * Keeps [password] for [id] until the server refuses it.
     */
    fun rememberPassword(id: String, password: String) {
        passwords[id] = password
    }

    /** The connection [id] if it is open and alive, without waiting. */
    fun get(id: String): C? = live[id]?.takeIf(isAlive)

    /**
     * Returns the live connection [id], or opens one with [open] while holding [id]'s lock
     * only: calls for other ids do not wait. Calls for the same id wait for each other: a later one
     * returns the connection the earlier one opened, or makes its own attempt if that one failed.
     * A dead connection is closed and replaced. A non-null [password] is kept like
     * [rememberPassword]. [open] gets the typed passwords through its argument, by profile id.
     *
     * If [open] fails, the status becomes [ConnectionStatus.Failed] and the error is rethrown. A
     * password is forgotten only if the server refused it ([ConnectionManager.isAuthFailure]): the
     * one [open] read for the failing hop of a [SshHopException], else for [id], and only if the
     * user has not typed another one meanwhile. A timeout or a lost network keeps it, so that the
     * next attempt does not fail with "Authentication failed".
     *
     * If the caller is cancelled, it gets its [CancellationException] and the status goes back to
     * [ConnectionStatus.Disconnected], even when [open] then ends in an error: a host key question
     * withdrawn from the caller ends in JSch's "reject HostKey". A cancellation forgets no
     * password; a refusal by the server still does. [open] must close what it opened when it
     * fails or is cancelled.
     *
     * An [automatic] call makes no attempt while [ReconnectGate] holds [id] back after a failure:
     * it throws that failure's error again. After a refusal by the server or a rejected host key
     * that lasts until a call which is not automatic succeeds, or [disconnect].
     */
    suspend fun connect(
        id: String,
        password: String?,
        automatic: Boolean = false,
        open: suspend (passwordOf: (String) -> String?) -> C,
    ): C {
        get(id)?.let { return it }
        return locks.getOrPut(id) { Mutex() }.withLock {
            // Checked under the lock: the attempt waited for may just have failed.
            get(id) ?: run {
                if (automatic) gate.blocking(id)?.let { throw it }
                openLocked(id, password, open)
            }
        }
    }

    private suspend fun openLocked(id: String, password: String?, open: suspend (passwordOf: (String) -> String?) -> C): C {
        live.remove(id)?.let(close)
        if (password != null) passwords[id] = password
        setStatus(id, ConnectionStatus.Connecting)
        // The passwords this attempt used, to forget only a refused one, not one typed since.
        val used = ConcurrentHashMap<String, String>()
        try {
            val conn = open { hopId -> passwords[hopId]?.also { used[hopId] = it } }
            live[id] = conn
            gate.reset(id)
            setStatus(id, ConnectionStatus.Connected)
            return conn
        } catch (e: CancellationException) {
            setStatus(id, ConnectionStatus.Disconnected)
            throw e
        } catch (t: Throwable) {
            val (hopId, cause) = if (t is SshHopException) t.hop.id to (t.cause ?: t) else id to t
            val refused = ConnectionManager.isAuthFailure(cause)
            if (refused) {
                used[hopId]?.let { passwords.remove(hopId, it) }
                // Even if the caller is gone: the server counted the attempt.
                gate.failed(id, t, needsUser = true)
            }
            // The caller is gone: what follows its cancellation is not a failure to show.
            val context = currentCoroutineContext()
            if (!context.isActive) {
                setStatus(id, ConnectionStatus.Disconnected)
                context.ensureActive()
            }
            if (!refused) gate.failed(id, t, needsUser = ConnectionManager.isHostKeyRejected(cause))
            setStatus(id, ConnectionStatus.Failed(ConnectionManager.friendly(t)))
            throw t
        }
    }

    fun disconnect(id: String) {
        gate.reset(id)
        live.remove(id)?.let(close)
        setStatus(id, ConnectionStatus.Disconnected)
    }

    fun disconnectAll() {
        live.keys.toList().forEach(::disconnect)
    }
}

/**
 * Shows the host key questions of [HostKeyVerifier] to the user one at a time. Connections to
 * different hosts run in parallel, but the app has a single dialog, [current]: a second question
 * waits, first come first served, until the one shown is answered.
 */
internal class HostKeyPrompts {
    private companion object {
        const val HOST_KEY_PROMPT_TIMEOUT_MS = 5 * 60_000L
    }

    private val turn = ReentrantLock(true)
    private val _current = MutableStateFlow<HostKeyPrompt?>(null)
    val current: StateFlow<HostKeyPrompt?> = _current.asStateFlow()

    /**
     * Shows the question once the previous one is answered, and blocks the calling thread (a
     * JSch IO thread) until the user answers with [HostKeyPrompt.respond], or until [caller] is
     * cancelled: the question is then withdrawn, or never shown, and the key rejected.
     *
     * @param caller the job of the coroutine that wants the connection, if any.
     * @return true if the user trusts the key.
     */
    fun ask(
        host: String,
        port: Int,
        keyType: String,
        fingerprint: String,
        changed: Boolean,
        hop: String?,
        caller: Job? = null,
    ): Boolean = turn.withLock {
        val answer = CompletableDeferred<Boolean>()
        // A child job is cancelled as soon as the caller is. The caller itself completes only
        // after this thread returns, so waiting for its completion would wait for the user.
        val watch = caller?.let { Job(it) }
        watch?.invokeOnCompletion { answer.complete(false) }
        try {
            if (!answer.isCompleted) {
                _current.value = HostKeyPrompt(host, port, keyType, fingerprint, changed, hop, answer)
            }
            // A question nobody answers must not hold the turn of every later one forever:
            // after a while it counts as "don't trust".
            runBlocking { withTimeoutOrNull(HOST_KEY_PROMPT_TIMEOUT_MS) { answer.await() } ?: false }
        } finally {
            // Detach from the caller, which would otherwise wait for this child forever.
            watch?.complete()
            _current.value = null
        }
    }
}
