package dev.virtmanager.android.ui.vm

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.virtmanager.android.VirtManagerApp
import dev.virtmanager.android.data.ConnectionManager
import dev.virtmanager.android.data.DomainMetrics
import dev.virtmanager.android.data.MetricsTracker
import dev.virtmanager.android.libvirt.DomainDefinition
import dev.virtmanager.android.libvirt.DomainInfo
import dev.virtmanager.android.libvirt.DomainStats
import dev.virtmanager.android.libvirt.Snapshot
import dev.virtmanager.android.libvirt.Parsers
import dev.virtmanager.android.libvirt.QemuAccess
import dev.virtmanager.android.libvirt.VirshClient
import dev.virtmanager.android.libvirt.runSuspendCatching
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class VmUiState(
    val name: String,
    val info: DomainInfo? = null,
    val stats: DomainStats? = null,
    val metrics: DomainMetrics = DomainMetrics(),
    val definition: DomainDefinition? = null,
    val xml: String? = null,
    val snapshots: List<Snapshot>? = null,
    val busy: Boolean = false,
    val error: String? = null,
    /** The last poll failed: offer to try again. */
    val canRetry: Boolean = false,
    val message: String? = null,
    val deleted: Boolean = false,
    /** Disk images offered by the delete dialog; null while loading. */
    val deleteCandidates: VirshClient.DeletionCandidates? = null,
    val deleteLookupError: String? = null,
    /** Files a deletion couldn't remove, shown before leaving the page. */
    val deleteReport: VirshClient.DeleteReport? = null,
    /**
     * The VM's setup isn't finished (created with "Customize configuration before install" and
     * never started); comes from the marker in its metadata, so it survives leaving the page.
     */
    val customizing: Boolean = false,
    /** Set after Begin installation succeeds; the screen opens the console and clears it. */
    val openConsole: Boolean = false,
    /** A snapshot that can only be deleted with the VM shut off. */
    val snapshotNeedsShutdown: String? = null,
    /** QEMU was refused an image file itself; shows the commands to fix it on the host. */
    val fileProblem: QemuAccess.FileProblem? = null,
    /** A start failed because QEMU can't reach image files; offered to fix with setfacl. */
    val accessProblem: QemuAccess.Problem? = null,
)


class VmDetailViewModel(
    private val app: VirtManagerApp,
    private val connectionId: String,
    initialName: String,
    notice: String? = null,
    customize: Boolean = false,
    private val connect: suspend (automatic: Boolean) -> VirshClient =
        { app.connections.connect(connectionId, automatic = it).virsh },
) : ViewModel() {
    private val _state = MutableStateFlow(VmUiState(initialName, error = notice, customizing = customize))
    val state = _state.asStateFlow()
    private val tracker = MetricsTracker()
    private var pollJob: Job? = null
    private val name get() = _state.value.name

    /** Whether the last poll failed, so that its error goes away when polling works again. */
    private var pollFailed = false

    /** [automatic] is true for what the user did not ask for, see [ConnectionManager.connect]. */
    private suspend fun virsh(automatic: Boolean = false): VirshClient = connect(automatic)

    init {
        reloadDefinition()
        // The wizard's start failed: it may be QEMU being refused the ISO's folder.
        if (QemuAccess.isPermissionError(notice)) diagnoseAccess(notice)
    }

    fun startPolling() {
        if (pollJob?.isActive == true) return
        // Coming back from a hardware page: the configuration may have changed.
        reloadDefinition()
        pollJob = viewModelScope.launch {
            var tick = 0
            while (isActive) {
                poll(withInfo = tick % 5 == 0)
                tick++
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

    private suspend fun poll(withInfo: Boolean, automatic: Boolean = true) {
        // Set under the lock, started after it is released.
        var reload = false
        var reloadSnapshots = false
        pollLock.withLock {
            try {
                val v = virsh(automatic)
                val sentAt = System.nanoTime()
                val stats = v.domStats(name)
                val metrics = stats?.let { tracker.update(listOf(it), sentAt)[name] } ?: DomainMetrics()
                val previousState = _state.value.stats?.state
                val info = if (withInfo || previousState != stats?.state) v.domInfo(name) else _state.value.info
                val recovered = pollFailed
                pollFailed = false
                _state.update {
                    it.copy(
                        stats = stats,
                        metrics = metrics,
                        info = info,
                        canRetry = false,
                        // Clear only a polling error; an action's error stays until dismissed.
                        error = if (recovered) null else it.error,
                    )
                }
                // Live XML changes when a VM starts (VNC port, interface targets) — refresh it.
                // After a failure, also load what couldn't be loaded meanwhile.
                reload = recovered || previousState != null && stats != null && previousState != stats.state
                reloadSnapshots = recovered && _state.value.snapshots != null
            } catch (e: CancellationException) {
                throw e // polling stopped mid-call: not an error to show
            } catch (t: Throwable) {
                pollFailed = true
                _state.update { it.copy(error = ConnectionManager.friendly(t), canRetry = true) }
            }
        }
        if (reload) reloadDefinition()
        if (reloadSnapshots) loadSnapshots()
    }

    /** The user's retry: connects even after a failure. */
    fun retry() = viewModelScope.launch { poll(withInfo = true, automatic = false) }

    // Reloads can overlap (start, after an action, state change): only the newest one counts.
    private var definitionRequest = 0

    fun reloadDefinition() = viewModelScope.launch {
        val mine = ++definitionRequest
        try {
            val xml = virsh(automatic = true).dumpXml(name)
            val def = Parsers.parseDomainXml(xml)
            if (mine == definitionRequest) _state.update { it.copy(xml = xml, definition = def, customizing = def.setupPending) }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            _state.update { it.copy(error = ConnectionManager.friendly(t)) }
        }
    }

    // Changes to the VM run in NonCancellable: leaving the page must not stop them half-way, as
    // a started command finishes on the host anyway but the following steps would never be sent.
    // Loads and polls stay cancellable.

    private fun run(label: String?, reload: Boolean = true, block: suspend VirshClient.() -> Unit): Job {
        _state.update { it.copy(busy = true) }
        return viewModelScope.launch { runSteps(label, reload, block) }
    }

    private suspend fun runSteps(label: String?, reload: Boolean, block: suspend VirshClient.() -> Unit) {
        try {
            withContext(NonCancellable) { virsh().block() }
            if (label != null) _state.update { it.copy(message = label) }
            poll(withInfo = true)
            if (reload) reloadDefinition()
        } catch (t: Throwable) {
            _state.update { it.copy(error = ConnectionManager.friendly(t)) }
            if (QemuAccess.isPermissionError(t.message)) diagnoseAccess(t.message)
        } finally {
            _state.update { it.copy(busy = false) }
        }
    }

    fun action(label: String, action: suspend VirshClient.(String) -> Unit) = run(label) { action(name) }

    fun setAutostart(on: Boolean) = run(if (on) "Autostart enabled" else "Autostart disabled", reload = false) { setAutostart(name, on) }

    fun rename(newName: String) = viewModelScope.launch {
        _state.update { it.copy(busy = true) }
        try {
            virsh().rename(name, newName)
            _state.update { it.copy(name = newName, message = "Renamed to $newName") }
            reloadDefinition()
        } catch (t: Throwable) {
            _state.update { it.copy(error = ConnectionManager.friendly(t)) }
        } finally {
            _state.update { it.copy(busy = false) }
        }
    }

    /** Looks up the disk images the delete dialog offers (current config, shared-use check). */
    fun loadDeleteCandidates() = viewModelScope.launch {
        _state.update { it.copy(deleteCandidates = null, deleteLookupError = null) }
        try {
            _state.update { it.copy(deleteCandidates = virsh().deletionCandidates(name)) }
        } catch (t: Throwable) {
            _state.update { it.copy(deleteLookupError = ConnectionManager.friendly(t), deleteCandidates = VirshClient.DeletionCandidates()) }
        }
    }

    /** Deletes the VM and the disk images at [deletePaths]. */
    fun delete(deletePaths: List<String>) = viewModelScope.launch {
        // Finish even if the user leaves the page meanwhile: half a deletion helps nobody.
        withContext(NonCancellable) {
            _state.update { it.copy(busy = true, error = null) }
            stopPolling()
            try {
                val report = virsh().deleteDomain(name, deletePaths)
                _state.update { it.copy(busy = false, deleted = true, deleteReport = report.takeIf { r -> r.notDeleted.isNotEmpty() }) }
            } catch (t: Throwable) {
                _state.update { it.copy(error = ConnectionManager.friendly(t), busy = false) }
                startPolling()
            }
        }
    }

    fun dismissDeleteReport() = _state.update { it.copy(deleteReport = null) }

    fun loadSnapshots() = viewModelScope.launch {
        try {
            val snaps = virsh(automatic = true).snapshots(name)
            _state.update { it.copy(snapshots = snaps) }
        } catch (t: Throwable) {
            _state.update { it.copy(snapshots = it.snapshots ?: emptyList(), error = ConnectionManager.friendly(t)) }
        }
    }

    /** Runs a snapshot action; [block] may return a message that replaces [label]. */
    private fun snapshotOp(label: String, block: suspend VirshClient.() -> String?): Job {
        _state.update { it.copy(busy = true) }
        return viewModelScope.launch {
            try {
                val message = withContext(NonCancellable) { virsh().block() } ?: label
                _state.update { it.copy(message = message) }
            } catch (t: Throwable) {
                _state.update { it.copy(error = ConnectionManager.friendly(t)) }
            } finally {
                _state.update { it.copy(busy = false) }
                loadSnapshots()
                poll(withInfo = true)
            }
        }
    }

    fun createSnapshot(snap: String, description: String?) = snapshotOp("Snapshot \"$snap\" created") {
        when (createSnapshot(name, snap, description)) {
            VirshClient.SnapshotKind.INTERNAL -> null
            VirshClient.SnapshotKind.EXTERNAL -> "Snapshot \"$snap\" created as an external snapshot (UEFI firmware rules out internal ones)"
            VirshClient.SnapshotKind.DISKS_ONLY ->
                "Snapshot \"$snap\" holds the disks only: the memory of a VM with passed-through PCI devices can't be saved"
        }
    }
    fun revertSnapshot(snap: String) = snapshotOp("Reverted to \"$snap\"") {
        revertSnapshot(name, snap)?.let { "Reverted to \"$snap\", but the CD-ROM settings could not be repaired: $it" }
    }
    fun deleteSnapshot(snap: String): Job {
        _state.update { it.copy(busy = true) }
        return viewModelScope.launch {
            try {
                withContext(NonCancellable) { virsh().deleteSnapshot(name, snap) }
                _state.update { it.copy(message = "Snapshot \"$snap\" deleted") }
            } catch (t: Throwable) {
                // A running VM merges an external snapshot itself (block-commit), which needs write
                // access to the image below it; hosts with AppArmor only give QEMU read access to
                // that one. Shut off, libvirt merges the files and it works.
                val running = _state.value.stats?.state?.isActive == true
                if (running && t.message?.contains("block-commit") == true) _state.update { it.copy(snapshotNeedsShutdown = snap) }
                else {
                    _state.update { it.copy(error = ConnectionManager.friendly(t)) }
                    if (QemuAccess.isPermissionError(t.message)) diagnoseAccess(t.message)
                }
            } finally {
                _state.update { it.copy(busy = false) }
                loadSnapshots()
                poll(withInfo = true)
            }
        }
    }

    fun dismissSnapshotNeedsShutdown() = _state.update { it.copy(snapshotNeedsShutdown = null) }

    /** Shuts the guest down, waits until it is off (up to 3 minutes), then deletes [snap]. */
    fun shutDownAndDeleteSnapshot(snap: String) = viewModelScope.launch {
        _state.update { it.copy(snapshotNeedsShutdown = null, busy = true, message = "Shutting down to delete \"$snap\"…") }
        try {
            val v = virsh()
            v.shutdown(name)
            val deadline = System.currentTimeMillis() + 180_000
            while (v.domInfo(name).state.isActive) {
                if (System.currentTimeMillis() > deadline) {
                    _state.update { it.copy(error = "The guest didn't shut down within 3 minutes; shut it down, then delete the snapshot.") }
                    return@launch
                }
                delay(2000)
            }
            // Only the deletion itself must finish; leaving the page still ends the wait above.
            withContext(NonCancellable) { v.deleteSnapshot(name, snap) }
            _state.update { it.copy(message = "Snapshot \"$snap\" deleted") }
        } catch (t: Throwable) {
            _state.update { it.copy(error = ConnectionManager.friendly(t)) }
        } finally {
            _state.update { it.copy(busy = false) }
            loadSnapshots()
            poll(withInfo = true)
        }
    }

    /** Starts the VM after customizing, bringing up any inactive virtual networks it uses first. */
    fun beginInstallation(): Job {
        _state.update { it.copy(busy = true, error = null) }
        return viewModelScope.launch { installSteps() }
    }

    private suspend fun installSteps() {
        _state.update { it.copy(busy = true, error = null) }
        try {
            withContext(NonCancellable) { virsh().startWithNetworks(name) }
            _state.update { it.copy(customizing = false, openConsole = true, message = "Installation started") }
            poll(withInfo = true)
            reloadDefinition()
        } catch (t: Throwable) {
            _state.update { it.copy(error = ConnectionManager.friendly(t)) }
            if (QemuAccess.isPermissionError(t.message)) diagnoseAccess(t.message)
        } finally {
            _state.update { it.copy(busy = false) }
        }
    }

    private fun diagnoseAccess(message: String?) = viewModelScope.launch {
        val folders = runSuspendCatching { virsh().qemuAccessProblem(name) }.getOrNull()
        if (folders != null) {
            _state.update { it.copy(accessProblem = folders) }
            return@launch
        }
        // The folders are fine: look at the refused file itself (owner/mode, AppArmor).
        val path = QemuAccess.refusedPath(message) ?: return@launch
        runSuspendCatching { virsh().qemuFileProblem(name, path) }.getOrNull()?.let { p -> _state.update { it.copy(fileProblem = p) } }
    }

    fun dismissFileProblem() = _state.update { it.copy(fileProblem = null) }

    fun dismissAccessProblem() = _state.update { it.copy(accessProblem = null) }

    /** Lets QEMU pass through the folders it was refused, then starts the VM again. */
    fun fixAccessAndStart(): Job? {
        val problem = _state.value.accessProblem ?: return null
        _state.update { it.copy(accessProblem = null, busy = true) }
        return viewModelScope.launch {
            val failed = try {
                withContext(NonCancellable) { virsh().grantQemuSearch(problem) }
            } catch (t: Throwable) {
                _state.update { it.copy(error = ConnectionManager.friendly(t), busy = false) }
                return@launch
            }
            _state.update { it.copy(busy = false) }
            if (failed.isNotEmpty()) {
                val why = failed.joinToString("; ") { (dir, reason) -> "$dir: $reason" }
                _state.update { it.copy(error = "Couldn't change the permissions ($why). Run this on the host: ${problem.command}") }
                return@launch
            }
            _state.update { it.copy(error = null) }
            // Not beginInstallation() or run(): nothing new is launched once the page is left.
            if (_state.value.customizing) installSteps()
            else {
                _state.update { it.copy(busy = true) }
                runSteps("Started", reload = true) { startWithNetworks(name) }
            }
        }
    }

    fun consoleOpened() = _state.update { it.copy(openConsole = false) }

    fun dismissError() = _state.update { it.copy(error = null) }
    fun dismissMessage() = _state.update { it.copy(message = null) }

    override fun onCleared() = stopPolling()
}
