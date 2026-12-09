package dev.virtmanager.android.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dev.virtmanager.android.ssh.KnownHosts
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

internal val Context.dataStore by preferencesDataStore(name = "virt_manager")

class ConnectionRepository(private val context: Context) : KnownHosts {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val profilesKey = stringPreferencesKey(StoredData.CONNECTIONS.key)
    private val knownHostsKey = stringPreferencesKey(StoredData.KNOWN_HOSTS.key)
    private val themeKey = stringPreferencesKey("theme")

    private val blockScreenshotsKey = booleanPreferencesKey("block_screenshots")

    private val listSerializer = ListSerializer(ConnectionProfile.serializer())
    private val hostsSerializer = MapSerializer(String.serializer(), String.serializer())

    /** The saved connections, or null while they can't be read (see [unreadable]). */
    val connections: Flow<List<ConnectionProfile>?> = context.dataStore.data.map { prefs ->
        try {
            prefs.profiles()
        } catch (_: UnreadableDataException) {
            null
        }
    }

    /** What is saved but can't be read. It is neither used nor overwritten until a [reset]. */
    val unreadable: Flow<Set<StoredData>> = context.dataStore.data
        .map { prefs -> StoredData.entries.filterTo(mutableSetOf()) { prefs.isUnreadable(it) }.toSet() }
        .distinctUntilChanged()

    /** Every read of saved JSON goes through here: a value that can't be decoded is never taken for an empty one. */
    private fun <T> Preferences.decode(data: StoredData, serializer: KSerializer<T>): T? {
        val raw = this[stringPreferencesKey(data.key)] ?: return null
        return try {
            json.decodeFromString(serializer, raw)
        } catch (e: IllegalArgumentException) { // includes SerializationException
            throw UnreadableDataException(data, e)
        }
    }

    private fun Preferences.profiles() = decode(StoredData.CONNECTIONS, listSerializer) ?: emptyList()

    private fun Preferences.hosts() = decode(StoredData.KNOWN_HOSTS, hostsSerializer) ?: emptyMap()

    private fun Preferences.isUnreadable(data: StoredData): Boolean = try {
        when (data) {
            StoredData.CONNECTIONS -> profiles()
            StoredData.KNOWN_HOSTS -> hosts()
        }
        false
    } catch (_: UnreadableDataException) {
        true
    }

    /**
     * Starts over with empty [data] after the user confirmed it. The unreadable value is kept
     * under the first free "<key>_unreadable_<n>", in the same write. Readable data is left alone.
     */
    suspend fun reset(data: StoredData) {
        context.dataStore.edit { prefs ->
            if (!prefs.isUnreadable(data)) return@edit
            val key = stringPreferencesKey(data.key)
            val backup = generateSequence(1) { it + 1 }
                .map { stringPreferencesKey("${data.key}_unreadable_$it") }
                .first { it !in prefs }
            prefs[backup] = prefs[key]!!
            prefs.remove(key)
        }
    }

    val themeMode: Flow<ThemeMode> = context.dataStore.data.map { prefs ->
        prefs[themeKey]?.let { runCatching { ThemeMode.valueOf(it) }.getOrNull() } ?: ThemeMode.SYSTEM
    }

    suspend fun setThemeMode(mode: ThemeMode) {
        context.dataStore.edit { it[themeKey] = mode.name }
    }

    val blockScreenshots: Flow<Boolean> = context.dataStore.data.map { prefs ->
        prefs[blockScreenshotsKey] ?: BLOCK_SCREENSHOTS_DEFAULT
    }

    suspend fun setBlockScreenshots(block: Boolean) {
        context.dataStore.edit { it[blockScreenshotsKey] = block }
    }

    /** @throws UnreadableDataException like every function here that needs data which can't be read. */
    suspend fun get(id: String): ConnectionProfile? =
        context.dataStore.data.first().profiles().firstOrNull { it.id == id }

    suspend fun upsert(profile: ConnectionProfile) {
        context.dataStore.edit { prefs ->
            val current = prefs.profiles()
            val updated = if (current.any { it.id == profile.id }) current.map { if (it.id == profile.id) profile else it }
            else current + profile
            prefs[profilesKey] = json.encodeToString(listSerializer, updated)
        }
    }

    suspend fun delete(id: String) {
        context.dataStore.edit { prefs ->
            val current = prefs.profiles()
            prefs[profilesKey] = json.encodeToString(listSerializer, current.filterNot { it.id == id })
        }
    }

    // --- Known hosts (called from JSch on an IO thread, so blocking is fine) ---------------

    /** Throws if the known hosts can't be read: "unknown" would let the user trust any key anew. */
    override fun lookup(hostId: String): Pair<String, String>? =
        runBlocking { context.dataStore.data.first() }.hosts()[hostId]
            ?.let { it.substringBefore(' ') to it.substringAfter(' ') }

    override fun save(hostId: String, keyType: String, key: String) {
        runBlocking {
            context.dataStore.edit { prefs ->
                val map = prefs.hosts()
                prefs[knownHostsKey] = json.encodeToString(hostsSerializer, map + (hostId to "$keyType $key"))
            }
        }
    }

    suspend fun forgetHostKeys(host: String, port: Int) {
        context.dataStore.edit { prefs ->
            val map = prefs.hosts()
            prefs[knownHostsKey] = json.encodeToString(hostsSerializer, map - "[$host]:$port")
        }
    }
}

enum class ThemeMode { SYSTEM, LIGHT, DARK }

/** FLAG_SECURE on the console and credential screens is on unless the user opts out. */
const val BLOCK_SCREENSHOTS_DEFAULT = true
