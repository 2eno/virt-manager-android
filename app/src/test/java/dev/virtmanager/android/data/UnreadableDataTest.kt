package dev.virtmanager.android.data

import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.test.core.app.ApplicationProvider
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSch
import dev.virtmanager.android.VirtManagerApp
import dev.virtmanager.android.ssh.HostKeyVerifier
import dev.virtmanager.android.ssh.TofuRepository
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.ByteBuffer

/**
 * Saved connections or host keys that can't be decoded are reported as such, never treated as
 * empty, and stay as they are until a reset, which keeps a copy.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = VirtManagerApp::class)
class UnreadableDataTest {
    private val app: VirtManagerApp = ApplicationProvider.getApplicationContext()
    private val repository get() = app.repository
    private val profile = ConnectionProfile(id = "nas", name = "nas", host = "nas.lan", username = "admin")

    // An ssh-ed25519 host key blob as a server sends it: the type, then the 32-byte key.
    private val hostKey: ByteArray = ByteBuffer.allocate(4 + 11 + 4 + 32)
        .putInt(11).put("ssh-ed25519".toByteArray()).putInt(32).put(ByteArray(32) { it.toByte() })
        .array()

    // The DataStore outlives a test, so each one starts and ends with an empty one.
    @Before @After fun clear() { runBlocking { app.dataStore.edit { it.clear() } } }

    private fun raw(key: String): String? = runBlocking { app.dataStore.data.first()[stringPreferencesKey(key)] }

    private fun store(key: String, value: String) {
        runBlocking { app.dataStore.edit { it[stringPreferencesKey(key)] = value } }
    }

    private fun assertUnreadable(data: StoredData, block: suspend () -> Unit) {
        try {
            runBlocking { block() }
        } catch (e: UnreadableDataException) {
            assertEquals(data, e.data)
            return
        }
        fail("No UnreadableDataException")
    }

    @Test fun readableDataIsNotReported() = runBlocking {
        assertEquals(emptyList<ConnectionProfile>(), repository.connections.first())
        repository.upsert(profile)
        repository.save("[nas.lan]:22", "ssh-ed25519", "AAAA")
        assertEquals(listOf(profile), repository.connections.first())
        assertEquals("ssh-ed25519" to "AAAA", repository.lookup("[nas.lan]:22"))
        assertEquals(emptySet<StoredData>(), repository.unreadable.first())
    }

    @Test fun malformedConnectionsAreReportedAndKept() {
        store("connections", BROKEN)
        assertEquals(setOf(StoredData.CONNECTIONS), runBlocking { repository.unreadable.first() })
        assertNull(runBlocking { repository.connections.first() })
        assertUnreadable(StoredData.CONNECTIONS) { repository.get("nas") }
        assertUnreadable(StoredData.CONNECTIONS) { repository.upsert(profile) }
        assertUnreadable(StoredData.CONNECTIONS) { repository.delete("nas") }
        assertEquals(BROKEN, raw("connections"))
    }

    @Test fun malformedKnownHostsAreReportedAndKept() {
        store("known_hosts", BROKEN)
        assertEquals(setOf(StoredData.KNOWN_HOSTS), runBlocking { repository.unreadable.first() })
        assertUnreadable(StoredData.KNOWN_HOSTS) { repository.lookup("[nas.lan]:22") }
        assertUnreadable(StoredData.KNOWN_HOSTS) { repository.save("[nas.lan]:22", "ssh-ed25519", "AAAA") }
        assertUnreadable(StoredData.KNOWN_HOSTS) { repository.forgetHostKeys("nas.lan", 22) }
        assertEquals(BROKEN, raw("known_hosts"))
    }

    @Test fun malformedKnownHostsAcceptNoHostAndAskNothing() {
        store("known_hosts", BROKEN)
        var asked = 0
        val tofu = TofuRepository(JSch(), repository, HostKeyVerifier { _, _, _, _, _ -> asked++; true }, 22)
        assertUnreadable(StoredData.KNOWN_HOSTS) { tofu.check("nas.lan", hostKey) }
        assertUnreadable(StoredData.KNOWN_HOSTS) { tofu.getHostKey("nas.lan", null) }
        assertEquals(0, asked)
        assertEquals(BROKEN, raw("known_hosts"))
    }

    @Test fun afterResettingKnownHostsAHostIsVerifiedAgain() {
        store("known_hosts", BROKEN)
        runBlocking { repository.reset(StoredData.KNOWN_HOSTS) }
        assertEquals(BROKEN, raw("known_hosts_unreadable_1"))
        val tofu = TofuRepository(JSch(), repository, HostKeyVerifier { _, _, _, _, _ -> false }, 22)
        assertEquals(HostKeyRepository.NOT_INCLUDED, tofu.check("nas.lan", hostKey))
    }

    @Test fun aResetKeepsEveryUnreadableValue() = runBlocking {
        store("connections", BROKEN)
        repository.reset(StoredData.CONNECTIONS)
        assertEquals(emptyList<ConnectionProfile>(), repository.connections.first())
        store("connections", "[{}]")
        repository.reset(StoredData.CONNECTIONS)
        assertEquals(BROKEN, raw("connections_unreadable_1"))
        assertEquals("[{}]", raw("connections_unreadable_2"))
        repository.upsert(profile)
        assertEquals(listOf(profile), repository.connections.first())
    }

    @Test fun aResetLeavesReadableDataAlone() = runBlocking {
        repository.upsert(profile)
        repository.reset(StoredData.CONNECTIONS)
        assertEquals(listOf(profile), repository.connections.first())
        assertNull(raw("connections_unreadable_1"))
    }

    @Test fun aConnectionErrorNamesTheUnreadableHostKeys() {
        val cause = UnreadableDataException(StoredData.KNOWN_HOSTS, IllegalArgumentException("Unexpected JSON"))
        assertEquals(cause.message, ConnectionManager.friendly(RuntimeException("Session.connect: $cause", cause)))
    }

    private companion object {
        const val BROKEN = "[{\"id\":\"nas\",\"name\":"
    }
}
