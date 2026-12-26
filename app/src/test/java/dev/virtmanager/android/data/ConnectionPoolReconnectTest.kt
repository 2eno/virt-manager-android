package dev.virtmanager.android.data

import com.jcraft.jsch.JSchException
import dev.virtmanager.android.ssh.HostKeyVerifier
import dev.virtmanager.android.ssh.SshHop
import dev.virtmanager.android.ssh.SshHopException
import dev.virtmanager.android.ssh.SshTarget
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import java.net.SocketTimeoutException

/** When [ConnectionPool] lets polling reconnect after a failure, on a virtual clock. */
class ConnectionPoolReconnectTest {
    private var now = 0L
    private val pool = ConnectionPool<Any>(isAlive = { true }, close = {}, now = { now })

    /** The times of the attempts made. */
    private val attempts = mutableListOf<Long>()

    private val unreachable = JSchException("timeout: socket is not established", SocketTimeoutException())

    private suspend fun connect(error: Throwable?, automatic: Boolean = true): Result<Any> =
        runCatching {
            pool.connect("kvm", null, automatic) {
                attempts += now
                if (error != null) throw error
                Any()
            }
        }

    /** Polls every 2 s from [now] on for [millis], as the screens do. */
    private suspend fun poll(millis: Long, error: Throwable?) {
        val end = now + millis
        while (now < end) {
            connect(error)
            now += 2_000
        }
    }

    private fun assertOnlyTheFirstAttemptUntilARetry(error: Throwable) = runBlocking<Unit> {
        poll(600_000, error)
        assertEquals(listOf(0L), attempts)
        // The screen keeps getting the same error to show.
        assertSame(error, connect(null).exceptionOrNull())

        connect(error, automatic = false)
        poll(600_000, error)
        assertEquals(2, attempts.size)

        connect(null, automatic = false).getOrThrow()
        assertEquals(ConnectionStatus.Connected, pool.status.value["kvm"])
    }

    @Test fun noReconnectAfterAnAuthenticationFailure() =
        assertOnlyTheFirstAttemptUntilARetry(JSchException("Auth fail for methods 'publickey,password'"))

    @Test fun noReconnectAfterARefusedPassword() =
        assertOnlyTheFirstAttemptUntilARetry(JSchException("Auth cancel"))

    @Test fun noReconnectAfterARejectedHostKey() =
        assertOnlyTheFirstAttemptUntilARetry(JSchException("reject HostKey: kvm.lan"))

    @Test fun noReconnectAfterARejectedChangedHostKey() =
        assertOnlyTheFirstAttemptUntilARetry(JSchException("HostKey has been changed: kvm.lan"))

    @Test fun noReconnectAfterAJumpHostRefusesTheCredentials() {
        val nas = SshHop("nas", "nas", SshTarget("nas.lan", 22, "zeno", null, null, null, false), HostKeyVerifier { _, _, _, _, _ -> false })
        assertOnlyTheFirstAttemptUntilARetry(SshHopException(nas, isJump = true, JSchException("Auth fail")))
    }

    @Test fun anAuthenticationFailureOfALeftScreenIsNotRetriedEither() = runBlocking<Unit> {
        launch {
            pool.connect("kvm", null, automatic = true) {
                currentCoroutineContext()[Job]!!.cancel()
                throw JSchException("Auth fail")
            }
        }.join()
        poll(60_000, null)
        assertEquals(emptyList<Long>(), attempts)
    }

    @Test fun anUnreachableHostIsRetriedWithExponentialBackoffUpTo60s() = runBlocking<Unit> {
        poll(60_000, unreachable)
        assertEquals(listOf(0L, 2_000L, 6_000L, 14_000L, 30_000L), attempts)

        poll(180_000, unreachable)
        assertEquals(listOf(62_000L, 122_000L, 182_000L), attempts.drop(5))
    }

    @Test fun aSuccessResetsTheDelay() = runBlocking<Unit> {
        poll(30_000, unreachable)
        connect(null, automatic = false).getOrThrow()
        pool.disconnect("kvm")
        attempts.clear()
        val start = now

        poll(8_000, unreachable)
        assertEquals(listOf(start, start + 2_000, start + 6_000), attempts)
    }

    @Test fun disconnectingLetsAnEditedProfileConnectAgain() = runBlocking<Unit> {
        connect(JSchException("Auth fail"))
        pool.disconnect("kvm")
        connect(null).getOrThrow()
        assertEquals(2, attempts.size)
    }
}
