package dev.virtmanager.android.data

import com.jcraft.jsch.JSchException
import dev.virtmanager.android.ssh.HostKeyVerifier
import dev.virtmanager.android.ssh.SshChain
import dev.virtmanager.android.ssh.SshHop
import dev.virtmanager.android.ssh.SshHopException
import dev.virtmanager.android.ssh.SshTarget
import dev.virtmanager.android.ssh.openOnIo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * [ConnectionPool] with fake connections, without a network: one lock per connection, which
 * errors forget a password, and cancellation.
 */
class ConnectionPoolTest {
    private class Fake(val name: String, val via: Fake? = null) {
        /** False once the server or the network dropped it. */
        @Volatile var alive = true
        @Volatile var closed = false
    }

    private val pool = ConnectionPool<Fake>(isAlive = { it.alive && !it.closed }, close = { it.closed = true })

    /**
     * What a cancellation must leave: [opened] closed, nothing live, the password kept, status
     * Disconnected. Compared as one list so that a failure shows every difference at once.
     */
    private fun assertCancelledCleanly(opened: List<Fake>) = assertEquals(
        listOf(opened.map { it.name to true }, null, "secret", ConnectionStatus.Disconnected),
        listOf(opened.map { it.name to it.closed }, pool.get("kvm"), pool.password("kvm"), pool.status.value["kvm"]),
    )

    private val noVerifier = HostKeyVerifier { _, _, _, _, _ -> false }
    private fun hop(name: String) = SshHop(name, name, SshTarget("$name.lan", 22, "zeno", null, null, null, false), noVerifier)
    private val nas = hop("nas")
    private val kvm = hop("kvm")

    /**
     * Connects [id], reading the passwords of [hops] like ConnectionManager does, then fails
     * with [error], and checks that the error comes back unchanged.
     */
    private suspend fun failWith(id: String, error: Throwable, hops: List<String> = listOf(id)) {
        val thrown = runCatching {
            pool.connect(id, null) { passwordOf -> hops.forEach { passwordOf(it) }; throw error }
        }.exceptionOrNull()
        assertSame(error, thrown)
    }

    /**
     * Connects [id] from a caller that is cancelled during the attempt, which then fails with
     * [error] anyway, and returns what the caller got.
     */
    private suspend fun cancelThenFail(id: String, error: Throwable): Throwable? = coroutineScope {
        var thrown: Throwable? = null
        launch {
            thrown = runCatching {
                pool.connect(id, null) { passwordOf ->
                    passwordOf(id)
                    currentCoroutineContext()[Job]!!.cancel()
                    throw error
                }
            }.exceptionOrNull()
        }.join()
        thrown
    }

    @Test fun aBlockedHostDoesNotHoldUpTheOthers() = runBlocking<Unit> {
        val live = pool.connect("kvm", null) { Fake("kvm") }
        val opening = CompletableDeferred<Unit>()
        // An unreachable host, whose handshake does not end.
        val stuck = launch { pool.connect("down", null) { opening.complete(Unit); awaitCancellation() } }
        opening.await()
        try {
            val again = withTimeout(2_000) { pool.connect("kvm", null) { error("kvm is alive, it must not reconnect") } }
            assertSame(live, again)
            val other = withTimeout(2_000) { pool.connect("nas", null) { Fake("nas") } }
            assertEquals("nas", other.name)
            assertEquals(ConnectionStatus.Connecting, pool.status.value["down"])
        } finally {
            stuck.cancel()
        }
    }

    @Test fun callsForTheSameIdOpenOneConnection() = runBlocking<Unit> {
        val release = CompletableDeferred<Unit>()
        var opened = 0
        val first = async { pool.connect("kvm", null) { opened++; release.await(); Fake("kvm") } }
        val second = async { pool.connect("kvm", null) { opened++; release.await(); Fake("kvm") } }
        yield()
        release.complete(Unit)
        assertSame(first.await(), second.await())
        assertEquals(1, opened)
    }

    @Test fun aDeadConnectionIsClosedAndReplaced() = runBlocking<Unit> {
        val old = pool.connect("kvm", null) { Fake("kvm") }
        old.alive = false
        val new = pool.connect("kvm", null) { Fake("kvm") }
        assertTrue(new !== old)
        assertTrue("the dead connection must be closed", old.closed)
        assertSame(new, pool.get("kvm"))
    }

    @Test fun aTimeoutOrALostNetworkKeepsThePasswordARefusalForgetsIt() = runBlocking<Unit> {
        pool.rememberPassword("kvm", "secret")

        failWith("kvm", JSchException("timeout: socket is not established", SocketTimeoutException("Read timed out")))
        assertEquals("secret", pool.password("kvm"))
        assertEquals(ConnectionStatus.Failed("Connection timed out"), pool.status.value["kvm"])

        // Wi-Fi to 4G: the name no longer resolves for a moment.
        failWith("kvm", UnknownHostException("kvm.lan"))
        assertEquals("secret", pool.password("kvm"))

        failWith("kvm", JSchException("Auth fail for methods 'publickey,password'"))
        assertNull(pool.password("kvm"))
        assertEquals(ConnectionStatus.Failed("Authentication failed"), pool.status.value["kvm"])
    }

    @Test fun theServerHangingUpOnTooManyAttemptsForgetsThePassword() = runBlocking<Unit> {
        pool.rememberPassword("kvm", "typo")
        // What JSch throws when OpenSSH reaches MaxAuthTries.
        failWith("kvm", JSchException("SSH_MSG_DISCONNECT: 2 Too many authentication failures "))
        assertNull(pool.password("kvm"))
        assertEquals(ConnectionStatus.Failed("Authentication failed"), pool.status.value["kvm"])
    }

    @Test fun aPasswordTypedDuringARefusedAttemptIsKept() = runBlocking<Unit> {
        pool.rememberPassword("kvm", "old")
        val thrown = runCatching {
            pool.connect("kvm", null) { passwordOf ->
                assertEquals("old", passwordOf("kvm"))
                pool.rememberPassword("kvm", "new")
                throw JSchException("Auth fail for methods 'password'")
            }
        }.exceptionOrNull()
        assertTrue("got $thrown", thrown is JSchException)
        assertEquals("new", pool.password("kvm"))
    }

    @Test fun throughAJumpHostOnlyTheRefusedPasswordIsForgotten() = runBlocking<Unit> {
        pool.rememberPassword("nas", "jump")
        pool.rememberPassword("kvm", "target")
        val chain = listOf("nas", "kvm")

        failWith("kvm", SshHopException(kvm, isJump = false, JSchException("timeout: socket is not established")), chain)
        assertEquals("jump", pool.password("nas"))
        assertEquals("target", pool.password("kvm"))

        failWith("kvm", SshHopException(nas, isJump = true, JSchException("Auth fail for methods 'password'")), chain)
        assertNull(pool.password("nas"))
        assertEquals("target", pool.password("kvm"))
    }

    @Test fun cancellingClosesTheSessionKeepsThePasswordAndIsNoFailure() = runBlocking<Unit> {
        pool.rememberPassword("kvm", "secret")
        val handshaking = CountDownLatch(1)
        val release = CountDownLatch(1)
        val opened = CopyOnWriteArrayList<Fake>()
        val job = launch(Dispatchers.Default) {
            pool.connect("kvm", null) { _ ->
                // Like SshSession.connect: JSch's blocking handshake.
                openOnIo(close = { it.closed = true }) {
                    handshaking.countDown()
                    release.await()
                    Fake("kvm").also { opened.add(it) }
                }
            }
        }
        assertTrue(withContext(Dispatchers.IO) { handshaking.await(5, TimeUnit.SECONDS) })
        job.cancel()
        release.countDown()
        withTimeout(5_000) { job.join() }

        assertEquals(1, opened.size)
        assertCancelledCleanly(opened)
    }

    @Test fun cancellingDuringTheLastHopClosesEveryHop() = runBlocking<Unit> {
        pool.rememberPassword("kvm", "secret")
        val handshaking = CountDownLatch(1)
        val release = CountDownLatch(1)
        val opened = CopyOnWriteArrayList<Fake>()
        val closeChain: (Fake) -> Unit = { f -> var c: Fake? = f; while (c != null) { c.closed = true; c = c.via } }
        val job = launch(Dispatchers.Default) {
            pool.connect("kvm", null) { _ ->
                SshChain.connect<Fake>(listOf(nas, kvm), closeChain) { hop, via ->
                    // Like SshSession.connect, a cancelled hop closes its own session, not [via].
                    openOnIo(close = { it.closed = true }) {
                        if (hop === kvm) {
                            handshaking.countDown()
                            release.await()
                        }
                        Fake(hop.name, via).also { opened.add(it) }
                    }
                }
            }
        }
        assertTrue(withContext(Dispatchers.IO) { handshaking.await(5, TimeUnit.SECONDS) })
        job.cancel()
        release.countDown()
        withTimeout(5_000) { job.join() }

        assertEquals(listOf("nas", "kvm"), opened.map { it.name })
        assertCancelledCleanly(opened)
    }

    @Test fun aHostKeyQuestionWithdrawnFromACancelledCallerIsNoFailure() = runBlocking<Unit> {
        pool.rememberPassword("kvm", "secret")
        // What JSch throws once HostKeyPrompts has answered no for the cancelled caller.
        val thrown = cancelThenFail("kvm", JSchException("reject HostKey: kvm.lan"))
        assertTrue("got $thrown", thrown is CancellationException)
        assertCancelledCleanly(emptyList())
    }

    @Test fun aRefusalDuringACancellationStillForgetsThePassword() = runBlocking<Unit> {
        pool.rememberPassword("kvm", "typo")
        val thrown = cancelThenFail("kvm", JSchException("Auth cancel"))
        assertTrue("got $thrown", thrown is CancellationException)
        assertEquals(listOf(null, ConnectionStatus.Disconnected), listOf(pool.password("kvm"), pool.status.value["kvm"]))
    }

    @Test fun cancellingWhileWaitingForTheSameIdChangesNothing() = runBlocking<Unit> {
        val release = CompletableDeferred<Unit>()
        val first = async { pool.connect("kvm", null) { release.await(); Fake("kvm") } }
        yield()
        val waiting = launch { pool.connect("kvm", null) { error("the first attempt is still running") } }
        yield()
        waiting.cancel()
        waiting.join()
        assertEquals(ConnectionStatus.Connecting, pool.status.value["kvm"])
        release.complete(Unit)
        assertSame(first.await(), pool.get("kvm"))
        assertEquals(ConnectionStatus.Connected, pool.status.value["kvm"])
    }

    @Test fun disconnectClosesTheConnection() = runBlocking<Unit> {
        val conn = pool.connect("kvm", null) { Fake("kvm") }
        pool.disconnect("kvm")
        assertTrue(conn.closed)
        assertNull(pool.get("kvm"))
        assertEquals(ConnectionStatus.Disconnected, pool.status.value["kvm"])
    }
}
