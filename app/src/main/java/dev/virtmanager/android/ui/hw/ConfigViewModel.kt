package dev.virtmanager.android.ui.hw

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.virtmanager.android.data.ConnectionManager
import dev.virtmanager.android.libvirt.DomainState
import dev.virtmanager.android.libvirt.StoragePool
import dev.virtmanager.android.libvirt.StorageVolume
import dev.virtmanager.android.libvirt.VirshClient
import dev.virtmanager.android.libvirt.VirshException
import dev.virtmanager.android.libvirt.VirtualNetwork
import dev.virtmanager.android.libvirt.config.DeviceSettings
import dev.virtmanager.android.libvirt.config.DiskSettings
import dev.virtmanager.android.libvirt.runSuspendCatching
import dev.virtmanager.android.libvirt.config.DomainCapabilities
import dev.virtmanager.android.libvirt.config.DomainConfig
import dev.virtmanager.android.libvirt.config.HostDevice
import dev.virtmanager.android.libvirt.config.OsVariant
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class ConfigState(
    val config: DomainConfig? = null,
    /** Bumped on every (re)load so forms re-initialise from the saved configuration. */
    val version: Int = 0,
    val caps: DomainCapabilities = DomainCapabilities.UNKNOWN,
    val state: DomainState = DomainState.NO_STATE,
    val autostart: Boolean = false,
    val busy: Boolean = false,
    val error: String? = null,
    val message: String? = null,
    /** Set when an apply/add/remove finished; pages navigate back on it. */
    val done: Boolean = false,
    // Lazily loaded host data for pickers.
    val osVariants: List<OsVariant>? = null,
    val cpuModels: List<String>? = null,
    val networks: List<VirtualNetwork>? = null,
    val bridges: List<String>? = null,
    val pools: List<StoragePool>? = null,
    val volumes: Map<String, List<StorageVolume>> = emptyMap(),
    val hostDevices: Map<String, List<HostDevice>> = emptyMap(),
) {
    val running: Boolean get() = state.isActive
}

/** Which device, in which load of the configuration, an unsaved draft belongs to. */
data class DraftKey(val index: Int, val version: Int)

/**
 * Loads a VM's persistent configuration and saves edits to it, for the Hardware list and every
 * details page. Each save re-reads the current XML first, so concurrent changes made elsewhere
 * (virsh, virt-manager on a desktop) aren't overwritten with stale data.
 */
class ConfigViewModel(
    private val name: String,
    private val connect: suspend () -> VirshClient,
) : ViewModel() {
    private val _state = MutableStateFlow(ConfigState())
    val state = _state.asStateFlow()

    // Unsaved input of the pages. Held here because it has to survive activity recreation, and not
    // in saved instance state, which must not get VNC/SPICE passwords. It goes away with the page.
    // A device draft of an earlier load is ignored, see [DraftKey].
    var formDraft by mutableStateOf<Pair<DraftKey, DeviceSettings>?>(null)
    var xmlDraft by mutableStateOf<Pair<DraftKey, String>?>(null)

    // Add Hardware. [addType] is the label of the chosen type.
    var addType by mutableStateOf<String?>(null)
    var addDraft by mutableStateOf<DeviceSettings?>(null)
    var createImage by mutableStateOf(true)
    var sizeGiB by mutableStateOf("20")
    var pool by mutableStateOf<String?>(null)

    fun discardDeviceDrafts() {
        formDraft = null
        xmlDraft = null
    }

    private suspend fun virsh(): VirshClient = connect()

    init { reload() }

    fun reload() = viewModelScope.launch {
        try {
            load(virsh())
        } catch (t: Throwable) {
            _state.update { it.copy(error = ConnectionManager.friendly(t)) }
        }
    }

    private suspend fun load(v: VirshClient) {
        val cfg = v.inactiveConfig(name)
        val info = runSuspendCatching { v.domInfo(name) }.getOrNull()
        val caps = if (_state.value.caps === DomainCapabilities.UNKNOWN) v.domainCapabilities(cfg) else _state.value.caps
        _state.update {
            it.copy(
                config = cfg, version = it.version + 1, caps = caps,
                state = info?.state ?: it.state, autostart = info?.autostart ?: it.autostart,
            )
        }
    }

    /**
     * Applies [edit] to a fresh copy of the saved configuration and defines it, then runs [after]
     * (e.g. the same change in the running VM). Does nothing while another change is being saved.
     */
    fun apply(
        message: String,
        after: (suspend VirshClient.() -> Unit)? = null,
        edit: DomainConfig.() -> Unit,
    ) = save(message, createDisk = null, after = after) { edit() }

    /** Creates a [sizeGiB] image in [pool] and adds it to the VM as a disk with [settings]. */
    fun addNewDisk(settings: DiskSettings, pool: String, sizeGiB: Int) = save(
        "Storage added",
        createDisk = {
            val format = settings.format ?: "qcow2"
            val volume = uniqueVolumeName(pool, "$name." + if (format == "qcow2") "qcow2" else "img")
            NewDisk(pool, volume, createVolume(pool, volume, sizeGiB, format))
        },
        after = null,
    ) { disk -> addDevice(settings.copy(source = disk!!.path).toXml(this)) }

    /** A disk image created for the change being saved. */
    private data class NewDisk(val pool: String, val volume: String, val path: String)

    private fun save(
        message: String,
        createDisk: (suspend VirshClient.() -> NewDisk)?,
        after: (suspend VirshClient.() -> Unit)?,
        edit: DomainConfig.(NewDisk?) -> Unit,
    ) {
        // Set before launching, so that a second tap can't start a second change. After success
        // the page is about to close.
        if (_state.value.busy || _state.value.done) return
        _state.update { it.copy(busy = true, error = null) }
        viewModelScope.launch {
            // Leaving the page must not stop a change half-way: a started command finishes on the
            // host anyway, and its result decides whether a new disk image may be deleted.
            withContext(NonCancellable) { saveSteps(message, createDisk, after, edit) }
        }
    }

    private suspend fun saveSteps(
        message: String,
        createDisk: (suspend VirshClient.() -> NewDisk)?,
        after: (suspend VirshClient.() -> Unit)?,
        edit: DomainConfig.(NewDisk?) -> Unit,
    ) {
        val v = try { virsh() } catch (t: Throwable) {
            _state.update { it.copy(busy = false, error = ConnectionManager.friendly(t)) }
            return
        }
        var disk: NewDisk? = null
        var defining = false
        try {
            disk = createDisk?.invoke(v)
            val cfg = v.inactiveConfig(name)
            cfg.edit(disk)
            defining = true
            v.saveConfig(name, cfg)
        } catch (t: Throwable) {
            // Only an error from virsh itself says that the definition was refused. After a timeout
            // or a lost connection, libvirt may still save it later.
            val refused = !defining || t is VirshException
            val kept = disk?.let { discardUnlessUsed(v, it, refused) }
            _state.update { it.copy(busy = false, error = listOfNotNull(reason(t), kept).joinToString("\n")) }
            return
        }

        // From here on the configuration is saved, whatever else fails.
        try {
            after?.invoke(v)
        } catch (t: Throwable) {
            runCatching { load(v) } // before the error, which it must not replace
            _state.update {
                it.copy(busy = false, error = "The configuration was saved, but the follow-up step failed: ${reason(t)}")
            }
            return
        }
        val note = if (_state.value.running) " (takes effect after the next shutdown and start)" else ""
        _state.update { it.copy(busy = false, message = message + note, done = true) }
        reload()
    }

    /**
     * Deletes [disk] after a failed save, but only if the VM certainly doesn't use it: the
     * definition was [refused] and the saved configuration, read again, doesn't mention the image.
     *
     * @return what to tell the user about an image that is still there; null if it was deleted.
     */
    private suspend fun discardUnlessUsed(v: VirshClient, disk: NewDisk, refused: Boolean): String? {
        val used = runCatching { v.inactiveConfig(name).mentions(disk.path) }.getOrNull()
        return when {
            used == true -> "The new disk image ${disk.path} was kept because the VM's saved configuration uses it."
            used == null || !refused -> "The new disk image ${disk.path} was kept because the VM may use it."
            else -> runCatching { v.deleteVolume(disk.pool, disk.volume) }.exceptionOrNull()
                ?.let { "The new disk image ${disk.path} could not be deleted: ${reason(it)}" }
        }
    }

    private fun reason(t: Throwable): String = t.message ?: ConnectionManager.friendly(t)

    fun setAutostart(on: Boolean) = viewModelScope.launch {
        try {
            virsh().setAutostart(name, on)
            _state.update { it.copy(autostart = on) }
        } catch (t: Throwable) {
            _state.update { it.copy(error = ConnectionManager.friendly(t)) }
        }
    }

    fun loadOsVariants() = loadOnce(_state.value.osVariants) { v -> _state.update { it.copy(osVariants = v.osVariants()) } }

    fun loadCpuModels() = loadOnce(_state.value.cpuModels) { v ->
        val arch = _state.value.config?.arch ?: "x86_64"
        _state.update { it.copy(cpuModels = v.cpuModels(arch)) }
    }

    fun loadNetworks() = loadOnce(_state.value.networks) { v ->
        val nets = v.networks()
        val own = nets.mapNotNull { n -> runSuspendCatching { v.networkDetails(n.name).bridge }.getOrNull() }.toSet()
        _state.update { it.copy(networks = nets, bridges = v.hostBridges(own)) }
    }

    fun loadPools() = loadOnce(_state.value.pools) { v -> _state.update { it.copy(pools = v.pools().filter { p -> p.active }) } }

    fun loadVolumes(pool: String) = viewModelScope.launch {
        runSuspendCatching { virsh().volumes(pool) }
            .onSuccess { vols -> _state.update { it.copy(volumes = it.volumes + (pool to vols)) } }
            .onFailure { t -> _state.update { it.copy(error = ConnectionManager.friendly(t)) } }
    }

    private val hostDeviceLoads = mutableSetOf<String>()

    fun loadHostDevices(type: String) {
        if (_state.value.hostDevices[type] != null || !hostDeviceLoads.add(type)) return
        viewModelScope.launch {
            // An empty list instead of a spinner forever when the host can't be asked.
            val devs = try { virsh().hostDevices(type) } catch (t: Throwable) {
                _state.update { it.copy(error = ConnectionManager.friendly(t)) }
                emptyList()
            }
            _state.update { it.copy(hostDevices = it.hostDevices + (type to devs)) }
            hostDeviceLoads.remove(type)
        }
    }

    private fun loadOnce(current: Any?, block: suspend (VirshClient) -> Unit) {
        if (current != null) return
        viewModelScope.launch {
            try { block(virsh()) } catch (t: Throwable) { _state.update { it.copy(error = ConnectionManager.friendly(t)) } }
        }
    }

    fun dismissError() = _state.update { it.copy(error = null) }
    fun consumeMessage() = _state.update { it.copy(message = null) }
    fun consumeDone() = _state.update { it.copy(done = false) }
}
