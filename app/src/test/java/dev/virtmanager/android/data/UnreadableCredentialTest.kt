package dev.virtmanager.android.data

import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * A saved credential that can no longer be decrypted (the Keystore key is lost) is asked for again
 * or reported before any SSH attempt, and stays stored as it is. "bad…" stands for such a
 * ciphertext; anything else decrypts to itself.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UnreadableCredentialTest {
    private val repository = ConnectionRepository(ApplicationProvider.getApplicationContext())
    private val manager = ConnectionManager(repository) { it?.takeUnless { c -> c.startsWith("bad") } }

    /** Counts the connections made to it and hangs up at once. */
    private val attempts = AtomicInteger()
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).also { s ->
        thread(isDaemon = true) {
            runCatching { while (true) s.accept().also { attempts.incrementAndGet() }.close() }
        }
    }

    @After fun closeServer() = server.close()

    /** The store outlives a test: other classes expect it without connections. */
    @After fun deleteProfiles() = runBlocking {
        repository.connections.first().orEmpty().forEach { repository.delete(it.id) }
    }

    private fun profile(
        auth: AuthMethod,
        password: String? = null,
        key: String? = null,
        passphrase: String? = null,
        jumpHostId: String? = null,
        name: String = "kvm",
    ) = ConnectionProfile(
        name = name, host = "127.0.0.1", port = server.localPort, username = "admin", authMethod = auth,
        encryptedPassword = password, encryptedPrivateKey = key, encryptedKeyPassphrase = passphrase,
        jumpHostId = jumpHostId, sshOnly = true,
    )

    /**
     * Saves [profiles], fails to connect to the last one, checks that they are still stored
     * unchanged, and returns the message shown for the failure.
     */
    private fun failureOf(vararg profiles: ConnectionProfile): String = runBlocking {
        profiles.forEach { repository.upsert(it) }
        val id = profiles.last().id
        val error = runCatching { manager.connect(id) }.exceptionOrNull()!!
        val message = ConnectionManager.friendly(error)
        assertEquals(ConnectionStatus.Failed(message), manager.status.value[id])
        val stored = repository.connections.first().orEmpty()
        profiles.forEach { p -> assertEquals(p, stored.first { it.id == p.id }) }
        message
    }

    @Test fun anUnreadablePasswordIsAskedForUntilTyped() {
        val p = profile(AuthMethod.PASSWORD, password = "bad-password")
        assertEquals(p, manager.passwordNeededFor(p, listOf(p)))
        manager.rememberPassword(p.id, "typed")
        assertNull(manager.passwordNeededFor(p, listOf(p)))
    }

    @Test fun aReadablePasswordIsNotAskedFor() =
        assertFalse(manager.needsPassword(profile(AuthMethod.PASSWORD, password = "saved")))

    @Test fun anUnreadablePasswordOfAJumpHostIsAskedFor() {
        val jump = profile(AuthMethod.PASSWORD, password = "bad-password", name = "nas")
        val p = profile(AuthMethod.PASSWORD, password = "saved", jumpHostId = jump.id)
        assertEquals(jump, manager.passwordNeededFor(p, listOf(p, jump)))
    }

    @Test fun anUnreadablePasswordNobodyTypedIsReportedBeforeConnecting() {
        val message = failureOf(profile(AuthMethod.PASSWORD, password = "bad-password"))
        assertTrue(message, message.startsWith("The saved password of kvm can't be read"))
        assertEquals(0, attempts.get())
    }

    @Test fun aTypedPasswordReplacesAnUnreadableOne() {
        val p = profile(AuthMethod.PASSWORD, password = "bad-password")
        manager.rememberPassword(p.id, "typed")
        val message = failureOf(p)
        assertFalse(message, message.contains("can't be read"))
    }

    @Test fun anUnreadableKeyIsReportedBeforeConnecting() {
        val message = failureOf(profile(AuthMethod.KEY, key = "bad-key"))
        assertTrue(message, message.startsWith("The saved private key of kvm can't be read"))
        assertEquals(0, attempts.get())
    }

    @Test fun anUnreadablePassphraseIsReportedBeforeConnecting() {
        val message = failureOf(profile(AuthMethod.KEY, key = "key", passphrase = "bad-passphrase"))
        assertTrue(message, message.startsWith("The saved key passphrase of kvm can't be read"))
        assertEquals(0, attempts.get())
    }

    @Test fun anUnreadableKeyOfTheHostIsReportedBeforeConnectingToItsJumpHost() {
        val jump = profile(AuthMethod.PASSWORD, password = "saved", name = "nas")
        val message = failureOf(jump, profile(AuthMethod.KEY, key = "bad-key", jumpHostId = jump.id))
        assertTrue(message, message.startsWith("The saved private key of kvm can't be read"))
        assertEquals(0, attempts.get())
    }

    @Test fun theMessageIsShownUnchangedWhateverTheProfileIsCalled() {
        val message = failureOf(profile(AuthMethod.KEY, key = "bad-key", name = "timeout lab"))
        assertTrue(message, message.startsWith("The saved private key of timeout lab can't be read"))
    }
}
