package dev.virtmanager.android.ssh

import com.jcraft.jsch.ChannelDirectStreamLocal
import com.jcraft.jsch.ChannelDirectTCPIP
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSch
import com.jcraft.jsch.KeyPair
import com.jcraft.jsch.Session
import com.jcraft.jsch.UserInfo
import dev.virtmanager.android.libvirt.CommandRunner
import dev.virtmanager.android.libvirt.ExecResult
import dev.virtmanager.android.util.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.util.OpenSSHPrivateKeyUtil
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

data class SshTarget(
    val host: String,
    val port: Int,
    val username: String,
    val password: String?,
    val privateKey: String?,
    val keyPassphrase: String?,
    val compression: Boolean,
) {
    // Never print secrets, e.g. in an exception message or a log.
    override fun toString() = "SshTarget($username@$host:$port)"
}

/** Asks the user whether to trust a host key the app has not seen before. Called on an IO thread. */
fun interface HostKeyVerifier {
    /** @param changed true if a *different* key was stored for this host before (possible MITM). */
    fun verify(host: String, port: Int, keyType: String, fingerprint: String, changed: Boolean): Boolean
}

/**
 * Stores trusted host keys. Implemented on top of the app's private storage; see [KnownHostsStore].
 */
interface KnownHosts {
    fun lookup(hostId: String): Pair<String, String>?   // keyType to base64 key
    fun save(hostId: String, keyType: String, key: String)
}

object SshCrypto {
    @Volatile private var configured = false

    /**
     * Android does not honour multi-release jars, so JSch's JDK 11+/15+ implementations of
     * X25519/Ed25519 are unavailable. Route those algorithms to the Bouncy Castle ones instead.
     */
    fun configure() {
        if (configured) return
        synchronized(this) {
            if (configured) return
            JSch.setConfig("xdh", "com.jcraft.jsch.bc.XDH")
            JSch.setConfig("keypairgen.eddsa", "com.jcraft.jsch.bc.KeyPairGenEdDSA")
            JSch.setConfig("keypairgen_fromprivate.eddsa", "com.jcraft.jsch.bc.KeyPairGenEdDSA")
            JSch.setConfig("ssh-ed25519", "com.jcraft.jsch.bc.SignatureEd25519")
            JSch.setConfig("ssh-ed448", "com.jcraft.jsch.bc.SignatureEd448")
            JSch.setConfig("PreferredAuthentications", "publickey,keyboard-interactive,password")
            configured = true
        }
    }

    data class GeneratedKey(val privateKeyPem: String, val publicKeyLine: String, val fingerprint: String)

    /**
     * Makes a new Ed25519 key, unencrypted, in the OpenSSH format, laid out as ssh-keygen writes
     * it but with no comment inside. JSch can't write Ed25519 private keys (its
     * KeyPairEdDSA.getPrivateKey throws), so Bouncy Castle makes and encodes the key, as JSch's
     * own generator would. The key is then read back the way a connection loads it, which gives
     * the public key line and fingerprint.
     */
    fun generateEd25519(comment: String): GeneratedKey {
        configure()
        val blob = OpenSSHPrivateKeyUtil.encodePrivateKey(Ed25519PrivateKeyParameters(SecureRandom()))
        // "\n" on every platform: OpenSSH doesn't read this format with CRLF line ends.
        val body = Base64.getEncoder().encodeToString(blob).chunked(70).joinToString("\n")
        val priv = "-----BEGIN OPENSSH PRIVATE KEY-----\n$body\n-----END OPENSSH PRIVATE KEY-----\n"
        val kp = KeyPair.load(JSch(), priv.toByteArray(), null)
        try {
            val pub = ByteArrayOutputStream().also { kp.writePublicKey(it, comment) }.toString(Charsets.UTF_8.name()).trim()
            return GeneratedKey(priv, pub, kp.fingerPrint ?: "")
        } finally {
            kp.dispose()
        }
    }

    fun publicKeyFor(privateKey: String, passphrase: String?, comment: String): String? = runCatching {
        configure()
        val kp = KeyPair.load(JSch(), privateKey.toByteArray(), null)
        if (kp.isEncrypted && !kp.decrypt(passphrase?.takeIf { it.isNotEmpty() }?.toByteArray())) return null
        ByteArrayOutputStream().also { kp.writePublicKey(it, comment) }.toString(Charsets.UTF_8.name()).trim()
    }.getOrNull()
}

class SshSession private constructor(
    private val target: SshTarget,
    private val session: Session,
    /** The jump host session this one runs over; owned by this session. */
    private val via: SshSession? = null,
) : CommandRunner {

    // libvirtd/sshd limit concurrent sessions (MaxSessions defaults to 10); keep headroom.
    private val commands = ExecRunner(maxChannels = 6, timeoutMs = COMMAND_TIMEOUT_MS) { command ->
        JschExecChannel(session.openChannel("exec") as ChannelExec, command)
    }

    val isConnected: Boolean get() = session.isConnected && (via?.isConnected ?: true)

    override suspend fun run(command: String, stdin: String?): ExecResult =
        commands.run(command, stdin).also {
            if (it.exitCode != 0) AppLog.d(TAG, "exec on $target ended with exit code ${it.exitCode} (stderr ${it.stderr.length} chars)")
        }

    /** An interactive channel with a PTY, used for the serial console. */
    class PtyChannel internal constructor(private val channel: ChannelExec) {
        val input: InputStream = channel.inputStream
        val output: OutputStream = channel.outputStream
        val isOpen: Boolean get() = !channel.isClosed
        fun resize(cols: Int, rows: Int) = channel.setPtySize(cols, rows, cols * 8, rows * 16)
        fun close() = channel.disconnect()
    }

    suspend fun openPty(command: String, cols: Int = 100, rows: Int = 30): PtyChannel = withContext(Dispatchers.IO) {
        val channel = session.openChannel("exec") as ChannelExec
        channel.setCommand(command)
        channel.setPty(true)
        channel.setPtyType("xterm", cols, rows, cols * 8, rows * 16)
        val pty = PtyChannel(channel)
        channel.connect(15_000)
        pty
    }

    /**
     * A connection to [host]:[port] as seen from the SSH server, over a "direct-tcpip" channel.
     * Unlike a local port forward, no other app on the device can reach it.
     */
    suspend fun openStream(host: String, port: Int): TcpChannel =
        open(JschTcpChannel(session.getStreamForwarder(host, port) as ChannelDirectTCPIP), "$host:$port", socket = false)

    /** Like [openStream], to a UNIX socket on the server (needs AllowStreamLocalForwarding). */
    suspend fun openSocketStream(socketPath: String): TcpChannel {
        val channel = session.openChannel("direct-streamlocal@openssh.com") as ChannelDirectStreamLocal
        channel.socketPath = socketPath
        return open(JschTcpChannel(channel), socketPath, socket = true)
    }

    /**
     * Opens [channel] on IO. On a refusal, an error or the caller's cancellation (withContext
     * would otherwise drop the open channel) it is closed again, on IO since closing writes to
     * the network.
     */
    private suspend fun open(channel: TcpChannel, target: String, socket: Boolean): TcpChannel {
        try {
            val reason = withContext(Dispatchers.IO) { channel.open(15_000) } ?: return channel
            throw IOException(channelFailure(target, socket, reason))
        } catch (t: Throwable) {
            withContext(NonCancellable + Dispatchers.IO) { runCatching { channel.close() } }
            throw t
        }
    }

    /** Forwards a free local port to [remoteHost]:[remotePort] as seen from the SSH server. */
    suspend fun forwardLocal(remoteHost: String, remotePort: Int): Int = withContext(Dispatchers.IO) {
        session.setPortForwardingL("127.0.0.1", 0, remoteHost, remotePort)
    }

    /** Forwards a free local port to a UNIX socket on the server (VNC over socket). */
    suspend fun forwardLocalSocket(socketPath: String): Int = withContext(Dispatchers.IO) {
        session.setSocketForwardingL("127.0.0.1", 0, socketPath, null, 15_000)
    }

    fun removeForward(localPort: Int) {
        runCatching { session.delPortForwardingL("127.0.0.1", localPort) }
    }

    fun close() {
        runCatching { session.disconnect() }
        via?.close()
    }

    companion object {
        private const val KEEPALIVE_MS = 20_000
        private const val TAG = "Ssh"

        /**
         * How long a command may run. The slowest legitimate ones write the VM's used RAM to
         * disk (a snapshot with memory, a managed save, a start that restores it): about the RAM
         * divided by the disk's speed, 5 min for 30 GB at 100 MB/s. A command stuck on storage
         * that doesn't answer (an unreachable NFS or iSCSI server) gives up after it.
         *
         * Shortcut: one limit for every command. If 5 min proves wrong, give reads a shorter one
         * and the long actions a longer one, where VirshClient builds them.
         */
        private const val COMMAND_TIMEOUT_MS = 5 * 60_000L

        /**
         * Connects to [target], over a "direct-tcpip" channel of [via] if given (ProxyJump).
         * The new session takes ownership of [via] only once it is connected. JSch cannot
         * interrupt the handshake: if the caller is cancelled meanwhile, the session it opens is
         * closed (not [via], which stays the caller's) and the CancellationException goes on.
         */
        suspend fun connect(
            target: SshTarget,
            knownHosts: KnownHosts,
            via: SshSession? = null,
            verifier: HostKeyVerifier,
        ): SshSession {
            AppLog.i(TAG, "connecting to $target${if (via != null) " via jump host" else ""}, auth: ${authMethods(target)}")
            try {
                return connectOnIo(target, knownHosts, via, verifier).also { AppLog.i(TAG, "connected to $target") }
            } catch (t: Throwable) {
                AppLog.w(TAG, "connecting to $target failed", t)
                throw t
            }
        }

        private fun authMethods(t: SshTarget) = listOfNotNull(
            "key".takeIf { !t.privateKey.isNullOrBlank() },
            "password".takeIf { !t.password.isNullOrEmpty() },
        ).joinToString("+").ifEmpty { "none" }

        private suspend fun connectOnIo(
            target: SshTarget,
            knownHosts: KnownHosts,
            via: SshSession?,
            verifier: HostKeyVerifier,
        ): SshSession = openOnIo(close = { it.session.disconnect() }) {
            SshCrypto.configure()
            // Whatever ends up in an exception message or a log line must not show these.
            AppLog.registerSecret(target.password)
            AppLog.registerSecret(target.keyPassphrase)
            AppLog.registerSecret(target.privateKey)
            val jsch = JSch()
            if (!target.privateKey.isNullOrBlank()) {
                jsch.addIdentity(
                    "key",
                    target.privateKey.toByteArray(),
                    null,
                    target.keyPassphrase?.takeIf { it.isNotEmpty() }?.toByteArray(),
                )
            }
            jsch.hostKeyRepository = TofuRepository(jsch, knownHosts, verifier, target.port)
            val session = jsch.getSession(target.username, target.host, target.port)
            // JSch keeps its own copy of the password and clears it when connect() ends.
            target.password?.takeIf { it.isNotEmpty() }?.toByteArray()?.let { session.setPassword(it); it.fill(0) }
            session.userInfo = TargetUserInfo(target)
            session.setConfig("StrictHostKeyChecking", "yes")
            if (target.compression) {
                session.setConfig("compression.s2c", "zlib@openssh.com,zlib,none")
                session.setConfig("compression.c2s", "zlib@openssh.com,zlib,none")
                session.setConfig("compression_level", "6")
            }
            val proxy = via?.let { jump ->
                ChannelProxy { host, port -> JschTcpChannel(jump.session.getStreamForwarder(host, port) as ChannelDirectTCPIP) }
                    .also(session::setProxy)
            }
            session.setServerAliveInterval(KEEPALIVE_MS)
            session.setServerAliveCountMax(3)
            session.connect(20_000)
            // Over a channel, keepalives are driven by this read timeout (see ChannelProxy).
            proxy?.readTimeoutMs = KEEPALIVE_MS
            SshSession(target, session, via)
        }
    }
}

/**
 * Runs the blocking [open] on [Dispatchers.IO] and returns what it opened. When the caller is
 * cancelled while [open] runs, withContext drops the result once [open] returns: [close] then
 * releases it before the CancellationException goes on, so that nothing is left open. [open]
 * itself is not interrupted; it runs to its end or to its own timeout first.
 *
 * @param close releases what [open] returned; its own errors are ignored.
 * @throws kotlinx.coroutines.CancellationException if the caller was cancelled, after [close].
 */
internal suspend fun <T : Any> openOnIo(close: (T) -> Unit, open: () -> T): T {
    val opened = AtomicReference<T?>(null)
    try {
        return withContext(Dispatchers.IO) { open().also { opened.set(it) } }
    } catch (t: Throwable) {
        // Once open() has returned, only the caller's cancellation makes withContext throw.
        // Closing writes to the network: on IO, not on the caller's (main) thread.
        opened.get()?.let { withContext(NonCancellable + Dispatchers.IO) { runCatching { close(it) } } }
        throw t
    }
}

/**
 * Gives JSch the secrets of [target]. The password is set on the session beforehand and is
 * tried once: [promptPassword] refuses a retry. A retry would send the same password again, up to
 * 6 times (JSch's max_auth_tries), each one counted by the server's MaxAuthTries, fail2ban or
 * account lockout, and would end with "Too many authentication failures". Refused once, the
 * password ends with JSch's "Auth cancel" instead, which the app reads as an authentication
 * failure and asks for the password again.
 */
/** Why the SSH server didn't open a channel to [target]; [reason] as from [TcpChannel.open]. */
internal fun channelFailure(target: String, socket: Boolean, reason: Int): String = when {
    reason == -1 -> "The SSH server didn't open a channel to $target in time"
    reason == -2 -> "The SSH connection was closed"
    // OpenSSH answers "connect failed" both for a missing socket and AllowStreamLocalForwarding no.
    socket && (reason == 1 || reason == 2) ->
        "The SSH server can't open the socket $target (missing, or AllowStreamLocalForwarding is off in sshd_config)"
    reason == 1 -> "The SSH server doesn't allow TCP forwarding (AllowTcpForwarding in sshd_config)"
    reason == 2 -> "The SSH server can't connect to $target"
    else -> "The SSH server refused the channel to $target (reason $reason)"
}

internal class TargetUserInfo(private val target: SshTarget) : UserInfo {
    override fun getPassphrase() = target.keyPassphrase
    override fun getPassword() = target.password
    override fun promptPassword(message: String?) = false
    override fun promptPassphrase(message: String?) = !target.keyPassphrase.isNullOrEmpty()
    override fun promptYesNo(message: String?) = false
    override fun showMessage(message: String?) = Unit
}

/**
 * Trust-on-first-use host key repository. Unknown keys are shown to the user via [verifier];
 * a changed key is reported loudly and only accepted on explicit confirmation.
 *
 * Connections run in parallel: two of them through the same new host (two VMs behind one jump
 * host) would both ask about its key. Asking is done under a lock per host, and the store is read
 * again once the lock is held, so the second connection finds the key the user just accepted.
 */
internal class TofuRepository(
    private val jsch: JSch,
    private val store: KnownHosts,
    private val verifier: HostKeyVerifier,
    private val port: Int,
) : HostKeyRepository {

    private fun hostId(host: String): String = if (host.startsWith("[")) host else "[$host]:$port"

    override fun check(host: String, key: ByteArray): Int {
        val hk = HostKey(host, key)
        val id = hostId(host)
        val encoded = hk.key
        if (store.lookup(id)?.second == encoded) return HostKeyRepository.OK
        synchronized(asking.getOrPut(id) { Any() }) {
            val stored = store.lookup(id)
            if (stored != null && stored.second == encoded) return HostKeyRepository.OK
            val name = host.removePrefix("[").substringBefore("]")
            val changed = stored != null
            AppLog.i("Ssh", "host key prompt for $name:$port (${hk.type}, ${if (changed) "CHANGED key" else "new key"})")
            val accepted = verifier.verify(name, port, hk.type, hk.getFingerPrint(jsch), changed = changed)
            AppLog.i("Ssh", "host key for $name:$port ${if (accepted) "accepted" else "rejected"}")
            if (!accepted) return if (stored != null) HostKeyRepository.CHANGED else HostKeyRepository.NOT_INCLUDED
            store.save(id, hk.type, encoded)
            return HostKeyRepository.OK
        }
    }

    private companion object {
        // Shortcut: one lock per host id ever asked about, never removed; the hosts the user
        // connects to bound their number. Use reference-counted locks if that ever grows unbounded.
        val asking = ConcurrentHashMap<String, Any>()
    }

    override fun add(hostkey: HostKey, ui: UserInfo?) = store.save(hostId(hostkey.host), hostkey.type, hostkey.key)
    override fun remove(host: String, type: String?) = Unit
    override fun remove(host: String, type: String?, key: ByteArray?) = Unit
    override fun getKnownHostsRepositoryID() = "virt-manager-android"
    override fun getHostKey(): Array<HostKey> = emptyArray()
    override fun getHostKey(host: String, type: String?): Array<HostKey> {
        val stored = store.lookup(hostId(host)) ?: return emptyArray()
        if (type != null && stored.first != type) return emptyArray()
        return runCatching {
            arrayOf(HostKey(host, java.util.Base64.getDecoder().decode(stored.second)))
        }.getOrDefault(emptyArray())
    }
}
