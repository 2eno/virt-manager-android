package dev.virtmanager.android.ui.host

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.virtmanager.android.VirtManagerApp
import dev.virtmanager.android.data.ConnectionManager
import dev.virtmanager.android.data.DomainMetrics
import dev.virtmanager.android.data.HostCpuTracker
import dev.virtmanager.android.data.MetricsTracker
import dev.virtmanager.android.data.UnreadableDataException
import dev.virtmanager.android.libvirt.DomainStats
import dev.virtmanager.android.libvirt.NetworkDetails
import dev.virtmanager.android.libvirt.NodeMemStats
import dev.virtmanager.android.libvirt.QemuAccess
import dev.virtmanager.android.libvirt.StoragePool
import dev.virtmanager.android.libvirt.StorageVolume
import dev.virtmanager.android.libvirt.VirshClient
import dev.virtmanager.android.libvirt.VirtualNetwork
import dev.virtmanager.android.libvirt.runSuspendCatching
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * A delete confirmation in progress; [candidates] is null until the VM's disk images have been
 * looked up, [lookupError] says why that failed.
 */
data class DeleteRequest(
    val name: String,
    val running: Boolean,
    val candidates: VirshClient.DeletionCandidates? = null,
    val lookupError: String? = null,
)

data class HostUiState(
    val title: String = "",
    val uri: String = "",
    val loading: Boolean = true,
    val domains: List<DomainStats> = emptyList(),
    val metrics: Map<String, DomainMetrics> = emptyMap(),
    val details: VirshClient.HostDetails? = null,
    val hostCpuPercent: Double = 0.0,
    val hostCpuHistory: List<Float> = emptyList(),
    val hostMem: NodeMemStats? = null,
    val hostMemHistory: List<Float> = emptyList(),
    val networks: List<Pair<VirtualNetwork, NetworkDetails?>>? = null,
    val pools: List<StoragePool>? = null,
    val volumes: Map<String, List<StorageVolume>> = emptyMap(),
    val busy: Set<String> = emptySet(),
    val deleteRequest: DeleteRequest? = null,
    /** Files a deletion couldn't remove. */
    val deleteReport: VirshClient.DeleteReport? = null,
    /** Shut-off VMs whose setup ("Customize configuration before install") isn't finished. */
    val pendingSetup: Set<String> = emptySet(),
    val error: String? = null,
    /** The last poll failed: offer to try again. */
    val canRetry: Boolean = false,
    val message: String? = null,
)

class HostViewModel(
    private val app: VirtManagerApp,
    val connectionId: String,
    private val connect: suspend (automatic: Boolean) -> VirshClient =
        { app.connections.connect(connectionId, automatic = it).virsh },
) : ViewModel() {
    private val _state = MutableStateFlow(HostUiState())
    val state = _state.asStateFlow()

    private val tracker = MetricsTracker()
    private val cpuTracker = HostCpuTracker()
    private var pollJob: Job? = null
    private var pollCount = 0
    /** Whether the error shown came from polling (and so goes away when polling works again). */
    private var pollFailed = false
    private var checkedInactive: Set<String>? = null

    /** [automatic] is true for what the user did not ask for, see [ConnectionManager.connect]. */
    private suspend fun conn(automatic: Boolean = false): VirshClient = connect(automatic)

    init {
        viewModelScope.launch {
            try {
                app.repository.get(connectionId)?.let { p ->
                    _state.update { it.copy(title = p.name, uri = p.displayUri) }
                }
            } catch (_: UnreadableDataException) {
                // Polling can't connect either and shows the error.
            }
            loadDetails()
        }
    }

    private suspend fun loadDetails() {
        runSuspendCatching { conn(automatic = true).hostDetails() }
            .onSuccess { d -> _state.update { it.copy(details = d) } }
    }

    fun startPolling() {
        if (pollJob?.isActive == true) return
        pollJob = viewModelScope.launch {
            while (isActive) {
                poll(automatic = true)
                delay(2000)
            }
        }
    }

    fun stopPolling() {
        pollJob?.cancel()
        pollJob = null
    }

    // Polls come from the loop and from every action; one at a time, so that an older answer
    // can't overwrite a newer one and the tracker doesn't see two samples a few ms apart.
    private val pollLock = Mutex()

    private suspend fun poll(automatic: Boolean = false) = pollLock.withLock {
        try {
            val sentAt = System.nanoTime()
            val snap = conn(automatic).pollHost()
            val metrics = tracker.update(snap.domains, sentAt)
            snap.cpu?.let(cpuTracker::update)
            _state.update { s ->
                s.copy(
                    loading = false,
                    domains = snap.domains,
                    metrics = metrics,
                    hostCpuPercent = cpuTracker.percent,
                    hostCpuHistory = cpuTracker.history,
                    hostMem = snap.mem ?: s.hostMem,
                    hostMemHistory = snap.mem?.let { m ->
                        (s.hostMemHistory + (m.usedKiB.toFloat() / m.totalKiB.coerceAtLeast(1))).takeLast(60)
                    } ?: s.hostMemHistory,
                    // Clear only a polling error; an action's error stays until dismissed.
                    error = if (pollFailed) null else s.error,
                    canRetry = false,
                )
            }
            // Back after a failure: what couldn't be loaded when the screen opened.
            if (pollFailed && _state.value.details == null) loadDetails()
            pollFailed = false
        } catch (e: CancellationException) {
            throw e // the screen went away mid-poll: not an error to show
        } catch (t: Throwable) {
            pollFailed = true
            _state.update { it.copy(loading = false, error = ConnectionManager.friendly(t), canRetry = true) }
            return@withLock
        }
        refreshPendingSetups()
    }

    /**
     * Looks for unfinished setups among the shut-off VMs: whenever that set changes (a VM was
     * created, started or deleted) and otherwise about every half minute.
     */
    private suspend fun refreshPendingSetups() {
        val inactive = _state.value.domains.filter { !it.state.isActive }.map { it.name }.toSet()
        val due = inactive != checkedInactive || pollCount++ % 15 == 0
        if (!due) return
        checkedInactive = inactive
        runSuspendCatching { conn(automatic = true).pendingSetups(inactive.toList()) }
            .onSuccess { pending -> _state.update { it.copy(pendingSetup = pending) } }
    }

    /** The user's refresh or retry: connects even after a failure, then runs [then]. */
    fun refresh(then: () -> Unit = {}) = viewModelScope.launch {
        poll()
        then()
    }

    fun dismissError() = _state.update { it.copy(error = null) }
    fun dismissMessage() = _state.update { it.copy(message = null) }

    /** Runs a lifecycle action on a domain, tracking it as busy for the UI. */
    fun domainAction(
        name: String,
        label: String,
        successMessage: String = "$label: $name",
        action: suspend VirshClient.(String) -> Unit,
    ) {
        // Guard: ignore a second action for a VM that is already busy.
        if (name in _state.value.busy) return
        _state.update { it.copy(busy = it.busy + name) }
        viewModelScope.launch {
            try {
                // Leaving the page must not stop a start half-way (networks, VM, setup marker).
                withContext(NonCancellable) { conn().action(name) }
                _state.update { it.copy(message = successMessage) }
                poll()
            } catch (t: Throwable) {
                // The VM's page can diagnose and fix folder permissions; point there.
                val hint = if (QemuAccess.isPermissionError(t.message)) "\nStart it from its page to see why and how to fix it." else ""
                _state.update { it.copy(error = "$label failed: ${ConnectionManager.friendly(t)}$hint") }
            } finally {
                _state.update { it.copy(busy = it.busy - name) }
            }
        }
    }

    fun requestDelete(domain: DomainStats) {
        _state.update { it.copy(deleteRequest = DeleteRequest(domain.name, domain.state.isActive)) }
        viewModelScope.launch {
            val update: (DeleteRequest) -> DeleteRequest = try {
                val candidates = conn().deletionCandidates(domain.name)
                ({ it.copy(candidates = candidates) })
            } catch (t: Throwable) {
                // Still allow deleting the definition; the dialog says why no disks are offered.
                val why = ConnectionManager.friendly(t)
                ({ it.copy(candidates = VirshClient.DeletionCandidates(),lookupError = why) })
            }
            _state.update { s -> if (s.deleteRequest?.name == domain.name) s.copy(deleteRequest = update(s.deleteRequest)) else s }
        }
    }

    fun cancelDelete() = _state.update { it.copy(deleteRequest = null) }

    fun confirmDelete(deletePaths: List<String>) {
        val request = _state.value.deleteRequest ?: return
        _state.update { it.copy(deleteRequest = null) }
        // Finish even if the screen is closed meanwhile: a half-done deletion helps nobody.
        viewModelScope.launch(NonCancellable) {
            val name = request.name
            _state.update { it.copy(busy = it.busy + name) }
            try {
                val report = conn().deleteDomain(name, deletePaths)
                _state.update {
                    it.copy(
                        message = "Deleted $name",
                        deleteReport = report.takeIf { r -> r.notDeleted.isNotEmpty() },
                        pendingSetup = it.pendingSetup - name,
                    )
                }
                poll()
            } catch (t: Throwable) {
                _state.update { it.copy(error = "Delete failed: ${ConnectionManager.friendly(t)}") }
            } finally {
                _state.update { it.copy(busy = it.busy - name) }
            }
        }
    }

    fun dismissDeleteReport() = _state.update { it.copy(deleteReport = null) }

    fun loadNetworks() = viewModelScope.launch {
        try {
            val v = conn(automatic = true)
            val list = v.networks().map { n -> n to runSuspendCatching { v.networkDetails(n.name) }.getOrNull() }
            _state.update { it.copy(networks = list) }
        } catch (t: Throwable) {
            _state.update { it.copy(networks = it.networks ?: emptyList(), error = ConnectionManager.friendly(t)) }
        }
    }

    fun networkAction(name: String, action: suspend VirshClient.() -> Unit) = viewModelScope.launch {
        try {
            conn().action()
        } catch (t: Throwable) {
            _state.update { it.copy(error = ConnectionManager.friendly(t)) }
        }
        loadNetworks()
    }

    fun loadPools() = viewModelScope.launch {
        try {
            val pools = conn(automatic = true).pools()
            _state.update { it.copy(pools = pools) }
        } catch (t: Throwable) {
            _state.update { it.copy(pools = it.pools ?: emptyList(), error = ConnectionManager.friendly(t)) }
        }
    }

    fun loadVolumes(pool: String) = viewModelScope.launch {
        try {
            val vols = conn(automatic = true).volumes(pool)
            _state.update { it.copy(volumes = it.volumes + (pool to vols)) }
        } catch (t: Throwable) {
            _state.update { it.copy(error = ConnectionManager.friendly(t)) }
        }
    }

    fun poolAction(name: String, action: suspend VirshClient.() -> Unit) = viewModelScope.launch {
        try {
            conn().action()
        } catch (t: Throwable) {
            _state.update { it.copy(error = ConnectionManager.friendly(t)) }
        }
        loadPools()
        if (_state.value.volumes.containsKey(name)) loadVolumes(name)
    }

    fun disconnect() = app.connections.disconnect(connectionId)

    override fun onCleared() {
        stopPolling()
    }
}
