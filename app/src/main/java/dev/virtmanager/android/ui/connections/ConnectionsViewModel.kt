package dev.virtmanager.android.ui.connections

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.virtmanager.android.VirtManagerApp
import dev.virtmanager.android.data.ConnectionManager
import dev.virtmanager.android.data.ConnectionProfile
import dev.virtmanager.android.data.BLOCK_SCREENSHOTS_DEFAULT
import dev.virtmanager.android.data.StoredData
import dev.virtmanager.android.data.ThemeMode
import dev.virtmanager.android.data.UnreadableDataException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class ConnectionsViewModel(private val app: VirtManagerApp) : ViewModel() {
    /** Null until loaded, and while the saved connections can't be read (see [unreadable]). */
    val profiles: StateFlow<List<ConnectionProfile>?> =
        app.repository.connections.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)
    val unreadable: StateFlow<Set<StoredData>> =
        app.repository.unreadable.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptySet())
    val status = app.connections.status
    val blockScreenshots = app.repository.blockScreenshots
        .stateIn(viewModelScope, SharingStarted.Eagerly, BLOCK_SCREENSHOTS_DEFAULT)
    val themeMode = app.repository.themeMode.stateIn(viewModelScope, SharingStarted.Eagerly, ThemeMode.SYSTEM)

    /** A connection waiting for the user to type the password of [hop] (it or one of its jump hosts). */
    data class PasswordRequest(val profile: ConnectionProfile, val hop: ConnectionProfile)

    val passwordRequest = MutableStateFlow<PasswordRequest?>(null)
    val error = MutableStateFlow<String?>(null)

    private val _opened = Channel<String>(Channel.BUFFERED)
    val opened = _opened.receiveAsFlow()

    private var autoConnected = false

    fun autoConnect(list: List<ConnectionProfile>) {
        if (autoConnected) return
        autoConnected = true
        list.filter { it.autoConnect && app.connections.passwordNeededFor(it, list) == null }.forEach { p ->
            viewModelScope.launch { runCatching { app.connections.connect(p.id) } }
        }
    }

    fun open(profile: ConnectionProfile) {
        if (app.connections.get(profile.id) != null) {
            if (!profile.sshOnly) _opened.trySend(profile.id)
            return
        }
        app.connections.passwordNeededFor(profile, profiles.value.orEmpty())?.let { hop ->
            passwordRequest.value = PasswordRequest(profile, hop)
            return
        }
        connect(profile)
    }

    /** The user typed the password asked for by [request]; asks for the next hop's or connects. */
    fun passwordEntered(request: PasswordRequest, password: String) {
        passwordRequest.value = null
        app.connections.rememberPassword(request.hop.id, password)
        open(request.profile)
    }

    private fun connect(profile: ConnectionProfile) {
        viewModelScope.launch {
            try {
                app.connections.connect(profile.id)
                // A plain SSH host has no hypervisor to show; its card just turns "Connected".
                if (!profile.sshOnly) _opened.send(profile.id)
            } catch (t: Throwable) {
                error.value = "${profile.name}: ${ConnectionManager.friendly(t)}"
            }
        }
    }

    fun disconnect(id: String) = app.connections.disconnect(id)

    fun delete(profile: ConnectionProfile) {
        app.connections.disconnect(profile.id)
        viewModelScope.launch {
            try {
                app.repository.delete(profile.id)
                // The trusted key belongs to host:port; another profile may still use it.
                val others = profiles.value.orEmpty().filter { it.id != profile.id }
                if (others.none { it.host == profile.host && it.port == profile.port }) {
                    app.repository.forgetHostKeys(profile.host, profile.port)
                }
            } catch (e: UnreadableDataException) {
                error.value = "${profile.name}: ${e.message}"
            }
        }
    }

    /** The user confirmed to start over with empty [data]; the unreadable value is kept as a backup. */
    fun reset(data: StoredData) {
        viewModelScope.launch { app.repository.reset(data) }
    }

    fun setBlockScreenshots(block: Boolean) {
        viewModelScope.launch { app.repository.setBlockScreenshots(block) }
    }

    fun setTheme(mode: ThemeMode) {
        viewModelScope.launch { app.repository.setThemeMode(mode) }
    }
}
