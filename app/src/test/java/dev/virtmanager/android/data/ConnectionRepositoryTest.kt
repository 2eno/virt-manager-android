package dev.virtmanager.android.data

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.test.core.app.ApplicationProvider
import dev.virtmanager.android.screenshots.FakeAndroidKeyStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Damaged or foreign stored data must give an empty/clear state, never an exception. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ConnectionRepositoryTest {
    private lateinit var context: Context
    private lateinit var repo: ConnectionRepository
    private val connectionsKey = stringPreferencesKey("connections")
    private val hostsKey = stringPreferencesKey("known_hosts")

    @Before fun setUp() {
        FakeAndroidKeyStore.install()
        FakeAndroidKeyStore.reset()
        context = ApplicationProvider.getApplicationContext()
        repo = ConnectionRepository(context)
        runBlocking { context.dataStore.edit { it.clear() } }
    }

    private fun raw(key: androidx.datastore.preferences.core.Preferences.Key<String>, value: String) =
        runBlocking { context.dataStore.edit { it[key] = value } }

    private fun profile(id: String = "a") = ConnectionProfile(id = id, name = "n$id", host = "h")

    @Test fun profileWithSecretsRoundtrips() = runBlocking {
        val p = profile().copy(encryptedPassword = SecretCipher.encrypt("pw"))
        repo.upsert(p)
        val loaded = repo.get("a")!!
        assertEquals(p, loaded)
        assertEquals("pw", SecretCipher.decrypt(loaded.encryptedPassword))
    }

    @Test fun upsertReplacesAndDeleteRemoves() = runBlocking {
        repo.upsert(profile("a")); repo.upsert(profile("b"))
        repo.upsert(profile("a").copy(name = "renamed"))
        assertEquals(listOf("renamed", "nb"), repo.connections.first().map { it.name })
        repo.delete("a")
        assertEquals(listOf("b"), repo.connections.first().map { it.id })
    }

    @Test fun unknownJsonFieldsAreIgnored() = runBlocking {
        raw(connectionsKey, """[{"id":"x","name":"N","host":"h","fromTheFuture":{"a":[1,2]},"port":2222}]""")
        val p = repo.connections.first().single()
        assertEquals(2222, p.port)
        assertEquals(ConnectionProfile(name = "N", host = "h").username, p.username)
    }

    @Test fun missingOptionalFieldsUseDefaults() = runBlocking {
        raw(connectionsKey, """[{"name":"N","host":"h"}]""")
        val p = repo.connections.first().single()
        assertEquals(22, p.port)
        assertEquals(AuthMethod.PASSWORD, p.authMethod)
        assertNull(p.encryptedPassword)
        assertFalse(p.id.isEmpty())
    }

    @Test fun corruptProfilesReadAsEmpty() = runBlocking {
        for (bad in listOf("", "{", "not json", "{}", """[{"name":"no host"}]""", """[{"name":"N","host":"h","port":"x"}]""", """[{"name":"N","host":"h","authMethod":"TELEPATHY"}]""")) {
            raw(connectionsKey, bad)
            assertEquals(bad, emptyList<ConnectionProfile>(), repo.connections.first())
            assertNull(repo.get("x"))
        }
    }

    @Test fun writesOverCorruptProfilesDoNotThrow() = runBlocking {
        raw(connectionsKey, "{ broken")
        repo.delete("a")
        raw(connectionsKey, "{ broken")
        repo.upsert(profile("a"))
        assertEquals(listOf("a"), repo.connections.first().map { it.id })
    }

    @Test fun corruptKnownHostsAreEmptyAndCanBeRewritten() {
        raw(hostsKey, "][ garbage")
        assertNull(repo.lookup("[h]:22"))
        repo.save("[h]:22", "ssh-ed25519", "AAAA")
        assertEquals("ssh-ed25519" to "AAAA", repo.lookup("[h]:22"))
        raw(hostsKey, "garbage")
        runBlocking { repo.forgetHostKeys("h", 22) }
        assertNull(repo.lookup("[h]:22"))
    }

    @Test fun unknownThemeFallsBackToSystem() = runBlocking {
        raw(stringPreferencesKey("theme"), "NEON")
        assertEquals(ThemeMode.SYSTEM, repo.themeMode.first())
    }
}
