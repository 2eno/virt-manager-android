package dev.virtmanager.android.libvirt

import dev.virtmanager.android.libvirt.config.DomainCapabilities
import dev.virtmanager.android.libvirt.config.DomainConfig
import dev.virtmanager.android.libvirt.config.HostDevice
import dev.virtmanager.android.libvirt.config.HostInventory
import dev.virtmanager.android.libvirt.config.OsVariant
import dev.virtmanager.android.libvirt.config.SnapshotRepair
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * A thin, typed wrapper around the `virsh` CLI executed on the remote host. This is the Android
 * equivalent of virt-manager's libvirt bindings: rather than shipping libvirt for Android, all
 * management is done through the host's own virsh over an SSH connection.
 */
class VirshClient(
    private val runner: CommandRunner,
    private val uri: String,
    private val useSudo: Boolean = false,
) {
    /** @param quiet passes `-q`, which also drops table headers; table parsing needs them. */
    private fun virshCommand(args: List<String>, quiet: Boolean = true): String {
        val base = mutableListOf<String>()
        if (useSudo) base += listOf("sudo", "-n")
        base += "virsh"
        if (quiet) base += "-q"
        base += listOf("-c", uri)
        // Force the C locale so the output we parse is never translated.
        return "LC_ALL=C " + Shell.join(base + args)
    }

    suspend fun virsh(vararg args: String, stdin: String? = null): String {
        val r = runner.run(virshCommand(args.toList()), stdin)
        if (!r.ok) throw VirshException(cleanError(r.stderr.ifBlank { r.stdout }))
        return r.stdout
    }

    /** Variant that keeps table headers (needed by the table parser). */
    private suspend fun virshTable(vararg args: String): String {
        val r = runner.run(virshCommand(args.toList(), quiet = false), null)
        if (!r.ok) throw VirshException(cleanError(r.stderr.ifBlank { r.stdout }))
        return r.stdout
    }

    /**
     * Runs several virsh invocations in a single SSH round trip. Each result is either the
     * command's stdout or null if it failed.
     */
    suspend fun batch(vararg commands: List<String>): List<String?> {
        val marker = "__VMA_SECTION__"
        val script = commands.joinToString("\n") { args ->
            "${virshCommand(args, quiet = false)} 2>/dev/null; echo \"$marker \$?\""
        }
        val r = runner.run(script, null)
        val results = mutableListOf<String?>()
        val current = StringBuilder()
        for (line in r.stdout.lines()) {
            if (line.startsWith(marker)) {
                val code = line.removePrefix(marker).trim().toIntOrNull() ?: 1
                results += if (code == 0) current.toString() else null
                current.clear()
            } else {
                current.append(line).append('\n')
            }
        }
        while (results.size < commands.size) results += null
        return results
    }

    /**
     * Runs many virsh commands in one virsh process (one libvirt connection), which is much
     * faster than one process per command on hosts with many devices or VMs. Each result is the
     * command's output, or null if it failed or printed nothing.
     */
    suspend fun script(commands: List<List<String>>): List<String?> {
        val marker = "__VMA_SEP__"
        val results = mutableListOf<String?>()
        // Keep each virsh argument well below the kernel's 128 KiB limit for one argument.
        for (chunk in commands.chunked(150)) {
            val text = chunk.joinToString(" ; ") { cmd -> cmd.joinToString(" ") { virshQuote(it) } + " ; echo $marker" }
            val r = runner.run(virshCommand(listOf(text)), null)
            // virsh's echo doesn't end the line, so split on the marker rather than by line.
            val parts = r.stdout.split(marker)
            // More markers than commands means an output held the marker itself (a VM's
            // description, a file name): no output can then be told apart from the next.
            val aligned = parts.size <= chunk.size + 1
            for (i in chunk.indices) results += parts.getOrNull(i)?.takeIf { aligned }?.trim()?.takeIf { it.isNotEmpty() }
        }
        return results
    }

    /**
     * Quoting for virsh's own command parser. Only for [script], whose whole text then goes
     * through [virshCommand] and is shell-quoted as one argument by [Shell.join].
     */
    private fun virshQuote(arg: String): String =
        if (arg.isNotEmpty() && arg.all { it.isLetterOrDigit() || it in "_-.:/@+=,%" }) arg
        else "\"" + arg.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    private fun cleanError(text: String): String =
        text.lines().map { it.removePrefix("error: ").trim() }.filter { it.isNotEmpty() }
            .joinToString("\n").ifBlank { "virsh failed" }

    // --- Host ------------------------------------------------------------------------------

    data class HostSnapshot(
        val domains: List<DomainStats>,
        val cpu: NodeCpuStats?,
        val mem: NodeMemStats?,
    )

    suspend fun pollHost(): HostSnapshot {
        val (stats, cpu, mem) = batch(
            listOf("domstats", "--raw", "--state", "--cpu-total", "--balloon", "--vcpu", "--interface", "--block"),
            listOf("nodecpustats"),
            listOf("nodememstats"),
        )
        if (stats == null) {
            // Surface the real error (permissions, bad URI, libvirtd down ...).
            virsh("domstats", "--raw", "--state")
        }
        return HostSnapshot(
            domains = Parsers.parseDomStats(stats.orEmpty()).sortedBy { it.name.lowercase() },
            cpu = cpu?.let(Parsers::parseNodeCpuStats),
            mem = mem?.let(Parsers::parseNodeMemStats),
        )
    }

    /** Whether libvirt can run KVM guests on this host (else only TCG emulation). */
    suspend fun supportsKvm(): Boolean =
        runSuspendCatching { virsh("capabilities").contains("<domain type='kvm'") }.getOrDefault(true)

    data class HostDetails(
        val hostname: String?,
        val node: NodeInfo?,
        val version: HypervisorVersion?,
        val uri: String?,
    )

    suspend fun hostDetails(): HostDetails {
        val (hostname, node, version, uri) = batch(
            listOf("hostname"), listOf("nodeinfo"), listOf("version"), listOf("uri"),
        )
        return HostDetails(
            hostname = hostname?.trim(),
            node = node?.let(Parsers::parseNodeInfo),
            version = version?.let(Parsers::parseVersion),
            uri = uri?.trim(),
        )
    }

    // --- Domains ---------------------------------------------------------------------------

    /**
     * The argument that makes virsh act on the domain named [name]. virsh reads a domain argument
     * as an ID first, then as a UUID, and only then as a name (virshLookupDomainInternal in
     * libvirt's tools/virsh-util.c): given "2", it acts on the running domain whose ID is 2,
     * whatever that domain is called. A name virsh could read as an ID or a UUID (see
     * [isReadableAsIdOrUuid]) is therefore replaced by the domain's own UUID; any other name is
     * returned as it is, without asking the host.
     *
     * @throws VirshException if no domain is named [name], or the domains can't be listed.
     */
    internal suspend fun domainArg(name: String): String =
        domainArgs(listOf(name)).single() ?: throw VirshException("failed to get domain '$name'")

    /**
     * [domainArg] for several names, with one host call at most. An entry is null when no domain
     * is named so.
     *
     * @throws VirshException if the domains can't be listed.
     */
    private suspend fun domainArgs(names: List<String>): List<String?> {
        if (names.none(::isReadableAsIdOrUuid)) return names
        val domains = domainList()
        return names.map { name -> if (isReadableAsIdOrUuid(name)) domains.named(name)?.uuid else name }
    }

    /** A domain as `virsh list --uuid --name` shows it. */
    private data class ListedDomain(val uuid: String, val name: String)

    /**
     * The domain named [name]. If none matches exactly, the padding of libvirt before 7.0 is
     * ignored, but only when that leaves a single candidate: "2" and "2 " would both match.
     */
    private fun List<ListedDomain>.named(name: String): ListedDomain? =
        firstOrNull { it.name == name } ?: filter { it.name.trimEnd() == name }.singleOrNull()

    /**
     * Every domain, running or not, with its UUID. virsh prints "<uuid> <name>" for each one;
     * before libvirt 7.0 it pads the name with spaces to 30 characters, which is kept here.
     *
     * @throws VirshException if virsh fails or prints a line of another form: a domain missing
     *   from the list could make a shared disk look unused (see [diskUsers]).
     */
    private suspend fun domainList(): List<ListedDomain> =
        virsh("list", "--all", "--uuid", "--name").lines().filter { it.isNotBlank() }.map { line ->
            if (line.length <= UUID_LENGTH + 1 || line[UUID_LENGTH] != ' ') {
                throw VirshException("Unexpected line from virsh list --uuid --name: $line")
            }
            ListedDomain(line.substring(0, UUID_LENGTH), line.substring(UUID_LENGTH + 1))
        }

    suspend fun domInfo(name: String) = Parsers.parseDomInfo(virsh("dominfo", domainArg(name)))
    /**
     * The domain XML. The persistent ([inactive]) form is what edits are based on, so it includes
     * secrets such as VNC/SPICE passwords: without `--security-info` they would be silently lost
     * when the edited XML is defined again.
     */
    suspend fun dumpXml(name: String, inactive: Boolean = false): String {
        val dom = domainArg(name)
        return if (inactive) virsh("dumpxml", "--inactive", "--security-info", dom) else virsh("dumpxml", dom)
    }

    suspend fun definition(name: String) = Parsers.parseDomainXml(dumpXml(name))

    suspend fun domStats(name: String): DomainStats? =
        Parsers.parseDomStats(
            virsh("domstats", "--raw", "--state", "--cpu-total", "--balloon", "--vcpu", "--interface", "--block", domainArg(name)),
        ).firstOrNull()

    suspend fun start(name: String) = virsh("start", domainArg(name))

    /**
     * Starts a VM like virt-manager does: any inactive libvirt network it is attached to is
     * started first, since `virsh start` would otherwise fail with "network is not active".
     * Returns the networks that had to be started.
     */
    suspend fun startWithNetworks(name: String): List<String> {
        val def = Parsers.parseDomainXml(dumpXml(name, inactive = true))
        val wanted = def.interfaces.filter { it.type == "network" }.mapNotNull { it.source }.toSet()
        val started = if (wanted.isEmpty()) emptyList() else networks().filter { it.name in wanted && !it.active }.map { it.name }
        started.forEach { startNetwork(it) }
        start(name)
        // The first start is the installation beginning: the VM is no longer "being set up".
        if (def.setupPending) runSuspendCatching { clearSetupMarker(name) }
        return started
    }

    /**
     * Folders above the VM's image files that QEMU's user can't pass through, which makes the
     * start fail with "Permission denied"; null if there are none or it can't be told.
     */
    suspend fun qemuAccessProblem(name: String): QemuAccess.Problem? {
        val def = Parsers.parseDomainXml(dumpXml(name, inactive = true))
        val paths = def.disks.filter { it.type == "file" }.mapNotNull { it.source }.filter { it.startsWith("/") }.distinct()
        if (paths.isEmpty()) return null
        val (uid, gid) = runSuspendCatching { QemuAccess.qemuIdentity(virsh("capabilities"), def.domainType) }.getOrNull() ?: return null
        val r = runner.run(QemuAccess.script(uid, paths), null)
        return if (r.ok) QemuAccess.parse(r.stdout, uid, gid) else null
    }

    /**
     * Why QEMU was refused [path] when its folders are fine: the file's own permissions, or
     * AppArmor. Null if QEMU's user can't be told.
     */
    suspend fun qemuFileProblem(name: String, path: String): QemuAccess.FileProblem? {
        val def = Parsers.parseDomainXml(dumpXml(name, inactive = true))
        val (uid, gid) = runSuspendCatching { QemuAccess.qemuIdentity(virsh("capabilities"), def.domainType) }.getOrNull() ?: return null
        val ids = runner.run("u=\$(getent passwd $uid | cut -d: -f1); echo \"\$u\"; [ -n \"\$u\" ] && id -G \"\$u\"", null).stdout.lines()
        val user = ids.getOrNull(0)?.trim()?.ifEmpty { null } ?: uid.toString()
        val gids = ids.getOrNull(1).orEmpty().split(' ').mapNotNull { it.trim().toIntOrNull() }.toSet() + gid
        val r = runner.run(QemuAccess.fileCheckScript(path), null)
        return QemuAccess.parseFileCheck(r.stdout, path, user, uid, gids)
    }

    /**
     * Lets QEMU's user pass through the folders of [problem] (search permission only, as
     * virt-manager does). Returns the folders that couldn't be changed, with the reason.
     */
    suspend fun grantQemuSearch(problem: QemuAccess.Problem): List<Pair<String, String>> = problem.dirs.mapNotNull { dir ->
        val cmd = "setfacl -m u:${problem.uid}:x -- ${Shell.quote(dir)}"
        var r = runner.run(cmd, null)
        // Folders the SSH user doesn't own need root.
        if (!r.ok && useSudo) r = runner.run("sudo -n $cmd", null)
        if (r.ok) null else dir to cleanError(r.stderr.ifBlank { r.stdout }).let {
            if (it.contains("not found", true)) "setfacl isn't installed on the host (package \"acl\")" else it
        }
    }

    suspend fun clearSetupMarker(name: String) = virsh("metadata", domainArg(name), SetupMarker.NS, "--config", "--remove")

    /**
     * Which of the (shut off) VMs [names] still have their setup pending; one virsh call, and one
     * more when a name has to be looked up (see [domainArg]).
     */
    suspend fun pendingSetups(names: List<String>): Set<String> {
        if (names.isEmpty()) return emptySet()
        val known = names.zip(domainArgs(names)).mapNotNull { (name, dom) -> dom?.let { name to it } }
        val out = script(known.map { (_, dom) -> listOf("metadata", dom, SetupMarker.NS, "--config") })
        return known.zip(out).filter { it.second != null }.map { it.first.first }.toSet()
    }
    suspend fun shutdown(name: String) = virsh("shutdown", domainArg(name))
    suspend fun reboot(name: String) = virsh("reboot", domainArg(name))
    suspend fun reset(name: String) = virsh("reset", domainArg(name))
    suspend fun destroy(name: String) = virsh("destroy", domainArg(name))
    suspend fun suspend(name: String) = virsh("suspend", domainArg(name))
    suspend fun resume(name: String) = virsh("resume", domainArg(name))
    suspend fun managedSave(name: String) = virsh("managedsave", domainArg(name))
    suspend fun setAutostart(name: String, enabled: Boolean) =
        if (enabled) virsh("autostart", domainArg(name)) else virsh("autostart", "--disable", domainArg(name))

    /** What [deleteDomain] did; [notDeleted] lists files that are still on the host and why. */
    data class DeleteReport(val deleted: List<String>, val notDeleted: List<Pair<String, String>>)

    /**
     * Deletes a VM like virt-manager does, step by step so a failure part-way is reported
     * accurately: force it off, remove the definition (with managed save, snapshot/checkpoint
     * metadata, NVRAM and TPM state), then delete each file in [deletePaths] through libvirt.
     * Files that libvirt doesn't manage, or that are in a stopped pool, are reported rather than
     * silently left behind.
     *
     * @throws VirshException if the VM can't be confirmed as off or gone; nothing is removed then.
     */
    suspend fun deleteDomain(name: String, deletePaths: List<String> = emptyList()): DeleteReport {
        // undefine succeeds on a running VM too, and vol-delete would then remove disks in use.
        if (!isOffOrGone(name)) {
            try {
                destroy(name)
            } catch (e: VirshException) {
                // It may have stopped by itself in the meantime.
                if (!isOffOrGone(name)) throw e
            }
        }
        undefine(name)
        val deleted = mutableListOf<String>()
        val failed = mutableListOf<Pair<String, String>>()
        var refreshed = false
        for (path in deletePaths.distinct()) {
            var r = runner.run(virshCommand(listOf("vol-delete", path)), null)
            // Snapshot overlays and memory files aren't pool volumes until the pool is refreshed.
            if (!r.ok && !refreshed && fileState(path) != FileState.Missing) {
                refreshed = true
                refreshActivePools()
                r = runner.run(virshCommand(listOf("vol-delete", path)), null)
            }
            if (r.ok) {
                deleted += path
                continue
            }
            val state = fileState(path)
            if (state == FileState.Missing) continue // already gone
            val reason = cleanError(r.stderr).let { err ->
                if (err.contains("no storage vol", true) || err.contains("not found", true)) "not in an active storage pool" else err
            }
            failed += path to if (state is FileState.Unknown) {
                "$reason\nCouldn't check whether the file still exists: ${state.reason}"
            } else {
                reason
            }
        }
        return DeleteReport(deleted, failed)
    }

    /**
     * Whether the host says that the VM [name] is shut off, or no longer lists it.
     *
     * @throws VirshException if neither can be told.
     */
    private suspend fun isOffOrGone(name: String): Boolean =
        try {
            domInfo(name).state == DomainState.SHUTOFF
        } catch (e: VirshException) {
            val gone = runSuspendCatching { domainList().named(name) == null }.getOrDefault(false)
            if (!gone) throw e
            true
        }

    /** Whether a file is on the host, as far as the SSH user can tell. */
    private sealed interface FileState {
        data object Exists : FileState
        data object Missing : FileState
        data class Unknown(val reason: String) : FileState
    }

    /**
     * Only "No such file or directory" means missing: the check also fails when the SSH user may
     * not enter a parent folder, while libvirt and QEMU can still use the file.
     */
    private suspend fun fileState(path: String): FileState {
        val r = runner.run("LC_ALL=C stat -L -- ${Shell.quote(path)}", null)
        if (r.ok) return FileState.Exists
        val error = r.stderr.trim()
        return if (error.endsWith("No such file or directory")) FileState.Missing
        else FileState.Unknown(error.ifEmpty { "stat failed with exit code ${r.exitCode}" })
    }

    /**
     * Rescans the running storage pools, so that files made outside libvirt become volumes.
     * libvirt stops a pool whose rescan fails; the other pools are rescanned all the same.
     */
    private suspend fun refreshActivePools() {
        val active = runSuspendCatching { pools().filter { it.active } }.getOrDefault(emptyList())
        for (pool in active) runSuspendCatching { refreshPool(pool.name) }
    }

    /**
     * Removes the definition. Newer flags are dropped one step at a time for older libvirt, and
     * after any other failure we check whether the VM is actually gone (a later step can fail
     * after the definition was removed).
     *
     * @throws VirshException with the error of `undefine` if it failed and the VM list doesn't
     *   confirm that the VM is gone.
     */
    suspend fun undefine(name: String) {
        val flagSets = listOf(
            listOf("--managed-save", "--snapshots-metadata", "--checkpoints-metadata", "--nvram", "--tpm"),
            listOf("--managed-save", "--snapshots-metadata", "--nvram"),
            listOf("--nvram"),
            emptyList(),
        )
        // A VM that is already gone (a transient one stops existing when forced off) has nothing
        // left to remove, as when the undefine below fails because it is gone.
        val dom = domainArgs(listOf(name)).single() ?: return
        var lastError = "undefine failed"
        for (flags in flagSets) {
            val r = runner.run(virshCommand(listOf("undefine", dom) + flags), null)
            if (r.ok) return
            lastError = cleanError(r.stderr.ifBlank { r.stdout })
            val unsupported = lastError.contains("doesn't support option", true) || lastError.contains("unsupported flags", true) ||
                lastError.contains("unknown option", true)
            if (!unsupported) {
                if (isConfirmedGone(dom)) return
                throw VirshException(lastError)
            }
        }
        throw VirshException(lastError)
    }

    /**
     * Whether the VM list can be read and has no VM that [dom], an argument from [domainArg],
     * could mean.
     */
    private suspend fun isConfirmedGone(dom: String): Boolean {
        val domains = try {
            domainList()
        } catch (e: VirshException) {
            return false
        }
        // libvirt before 7.0 pads the names in the list (see domainList).
        return domains.none { it.uuid.equals(dom, ignoreCase = true) || it.name == dom || it.name.trimEnd() == dom }
    }

    suspend fun exists(name: String): Boolean {
        val dom = runSuspendCatching { domainArgs(listOf(name)).single() }.getOrNull() ?: return false
        return isDefined(dom)
    }

    /** Whether a domain answers to [dom], an argument from [domainArg]. */
    private suspend fun isDefined(dom: String): Boolean = runner.run(virshCommand(listOf("domuuid", dom)), null).ok

    /**
     * A disk image that deleting the VM can remove. [sharedWith] lists other VMs that use it;
     * [maybeSharedWith] other VMs whose files couldn't all be checked, so they may use it too.
     */
    data class DiskCandidate(
        val target: String,
        val path: String,
        val sharedWith: List<String>,
        val maybeSharedWith: List<String> = emptyList(),
    ) {
        /** Whether the image is kept unless the user picks it: another VM uses it, or may use it. */
        val keptByDefault: Boolean get() = sharedWith.isNotEmpty() || maybeSharedWith.isNotEmpty()
    }

    /**
     * Files of the VM whose paths couldn't be found: [name] is the disk's target and volume, or the
     * snapshot they belong to, and [reason] says why, if known.
     */
    data class UnresolvedFiles(val name: String, val reason: String?)

    /** What [deletionCandidates] found, and what it knows of but couldn't find. */
    data class DeletionCandidates(
        val disks: List<DiskCandidate> = emptyList(),
        val unresolved: List<UnresolvedFiles> = emptyList(),
    )

    /**
     * The VM's own disk images (never CD-ROM or floppy media such as install ISOs), read from the
     * saved configuration at the moment of asking, with the other VMs that use each one. Disks and
     * snapshots whose files can't be found are listed as unresolved.
     */
    suspend fun deletionCandidates(name: String): DeletionCandidates {
        val disks = Parsers.parseDomainXml(dumpXml(name, inactive = true)).disks
            .filter { it.device == "disk" && it.target != null && it.source != null && it.type in setOf("file", "block", "volume") }
        // A <source pool= volume=> disk is offered by its path, which is what vol-delete takes;
        // other VMs may refer to it either way.
        val unresolved = mutableListOf<UnresolvedFiles>()
        val resolved = disks.mapNotNull { d ->
            try {
                val path = if (d.type == "volume") volumePath(d.source!!) else d.source!!
                Triple(d.target!!, path, setOf(path, d.source))
            } catch (e: VirshException) {
                unresolved += UnresolvedFiles("${d.target}: ${d.source}", e.message)
                null
            }
        }
        // External snapshots leave the older images and memory files behind the current disk, also
        // when that disk's own path is unknown.
        val diskTargets = disks.map { it.target!! }.toSet()
        val dom = domainArg(name)
        // A failed listing must reach the caller, or those files would be left behind unmentioned.
        // Only a hypervisor driver without snapshot support means there are none.
        val snapshotNames = try {
            virsh("snapshot-list", "--name", dom).lines().map { it.trim() }.filter { it.isNotEmpty() }
        } catch (e: VirshException) {
            if (e.message?.contains("not supported by the connection driver", true) != true) throw e
            emptyList()
        }
        val snapshots = snapshotFiles(dom, snapshotNames).toMutableMap()
        // Reading them together doesn't tell why one failed, so ask for that one again.
        for (snap in snapshotNames.filter { it !in snapshots }) {
            try {
                val xml = virsh("snapshot-dumpxml", dom, snap)
                val files = runCatching { Parsers.parseSnapshotXml(xml) }.getOrNull()
                if (files != null) snapshots[snap] = files else unresolved += UnresolvedFiles("snapshot $snap", "its XML couldn't be read")
            } catch (e: VirshException) {
                unresolved += UnresolvedFiles("snapshot $snap", e.message)
            }
        }
        val extra = snapshots.flatMap { (snap, f) ->
            (f.overlays.toList() + f.base.toList()).filter { it.first in diskTargets }.map { (t, p) -> Triple(t, p, setOf(p)) } +
                listOfNotNull(f.memory?.let { Triple("memory of $snap", it, setOf(it)) })
        }
        val all = (resolved + extra).distinctBy { it.second }
        val users = diskUsers(name, all.flatMap { it.third })
        val candidates = all.map { (target, path, names) ->
            val shared = names.flatMap { users.users[it].orEmpty() }.distinct()
            DiskCandidate(target, path, shared, users.unchecked - shared.toSet())
        }
        return DeletionCandidates(candidates, unresolved)
    }

    /**
     * The file path of a volume given as "pool/volume".
     *
     * @throws VirshException if it can't be found.
     */
    private suspend fun volumePath(poolAndVolume: String): String {
        val pool = poolAndVolume.substringBefore('/')
        val vol = poolAndVolume.substringAfter('/')
        return virsh("vol-path", "--pool", pool, vol).trim().ifEmpty { throw VirshException("the host gave no path for it") }
    }

    /** The other VMs that use some of the paths given to [diskUsers]. */
    data class DiskUsers(
        /** For each path, the other VMs with a disk that is that file or has it in its backing chain. */
        val users: Map<String, List<String>>,
        /**
         * Other VMs whose files couldn't all be found (configuration unreadable, a backing chain
         * that leaves the active storage pools, or an image libvirt doesn't read as the VM
         * does): any of the paths may be one of them.
         */
        val unchecked: List<String>,
    )

    /**
     * Finds the other VMs that use each of [paths], so shared images aren't deleted along with
     * one VM. A VM uses a file when one of its disks is that file or has it in its backing
     * chain, like the base image of a linked clone or the older images of external snapshots,
     * or is an LVM snapshot of it.
     * Chains are read from a running VM's live XML, else followed through the storage pools.
     * Paths are compared as given, cleaned up ([normalizePath]) and as the host resolves them.
     *
     * @throws VirshException if the list of VMs can't be read.
     */
    suspend fun diskUsers(except: String, paths: List<String>): DiskUsers {
        if (paths.isEmpty()) return DiskUsers(emptyMap(), emptyList())
        // Read by UUID, as a VM named "2" would be read as the one whose ID is 2 (see domainArg).
        val domains = domainList()
        val self = domains.named(except)
        val others = domains.filter { it != self }
        // The saved configuration has the disks a VM starts with; a running VM's live XML adds
        // the disks plugged in since, and lists the backing chain of each disk.
        val xmls = script(others.flatMap { listOf(listOf("dumpxml", "--inactive", it.uuid), listOf("dumpxml", it.uuid)) })
        val unchecked = mutableSetOf<String>()
        // Each VM's name, the files its XML gives, and where to look for what it leaves out.
        val vms = others.mapIndexed { i, vm ->
            val name = vm.name.trimEnd()
            val parsed = xmls.subList(2 * i, 2 * i + 2).map { xml -> xml?.let { runCatching { Parsers.parseDiskFiles(it) }.getOrNull() } }
            if (null in parsed) unchecked += name
            val disks = parsed.filterNotNull().flatten()
            // What lies below a file is known when one XML lists its chain to the end (a running
            // VM's live XML), though the saved configuration leaves it open. Only a file read
            // as a format with backing files counts: one read as raw has nothing below it.
            val listed = disks.filter { it.ended }
                .flatMap { d -> d.files.filterIndexed { k, _ -> d.formats[k] in BACKED_FORMATS } }.toSet()
            Triple(name, disks.flatMap { it.files }, disks.flatMap { chainStarts(it, listed) })
        }
        val chains = backingChains(vms.flatMap { it.third }.toSet())
        val files = vms.map { (name, own, starts) ->
            name to own + starts.flatMap { start ->
                val chain = chains.getValue(start)
                if (!chain.complete) unchecked += name
                chain.files
            }
        }
        val keys = sameFileKeys(paths + files.flatMap { it.second })
        val users = paths.associateWith { path ->
            val names = keys.getValue(path)
            files.filter { (_, f) -> f.any { file -> keys.getValue(file).any { it in names } } }.map { it.first }.distinct()
        }.filterValues { it.isNotEmpty() }
        return DiskUsers(users, unchecked.toList())
    }

    /**
     * A storage volume to look up with vol-dumpxml ([lookup] is its arguments), read by the VM
     * as [format] (null when its XML doesn't say). [follow]: whether the files below it are
     * needed too, or only its path. [required]: whether the VM can't be checked without it.
     */
    private data class ChainStart(val lookup: List<String>, val format: String?, val follow: Boolean, val required: Boolean = true)

    /** The files found from a [ChainStart]; not [complete] when part of them couldn't be found. */
    private data class Chain(val files: List<String>, val complete: Boolean)

    /**
     * Where to look up what [disk]'s XML leaves out: a volume, whose path the XML doesn't give,
     * and the last file the XML lists, when what lies below it is unknown ([listed] are the
     * files whose chain another XML of the VM lists to the end).
     */
    private fun chainStarts(disk: DiskFiles, listed: Set<String>): List<ChainStart> {
        val last = disk.files.lastIndex
        val file = disk.files[last]
        val format = disk.formats[last]
        val backed = format == null || format in BACKED_FORMATS
        val open = !disk.ended && file !in listed && backed
        val end = ChainStart(listOf(file), format, follow = true)
        val (pool, volume) = disk.volume ?: return when {
            open -> listOf(end)
            // A raw image may be a logical volume made as an LVM snapshot, which goes when its
            // origin is removed; a raw image found nowhere is no LVM snapshot.
            !backed && file.startsWith("/") -> listOf(ChainStart(listOf(file), format, follow = false, required = false))
            else -> emptyList()
        }
        val start = ChainStart(listOf("--pool", pool, volume), disk.formats[0], follow = open && last == 0)
        return if (open && last > 0) listOf(start, end) else listOf(start)
    }

    /**
     * Follows backing chains through the storage pools, one level per virsh run. For each
     * start, the files it is made of: its path, the LVM origin of a logical volume, and every
     * file below it when it is followed. A chain is not complete when part of it can't be found
     * (as for files outside the active storage pools) or trusted (a file libvirt didn't read as
     * the VM does); the files found up to there are kept.
     */
    private suspend fun backingChains(starts: Set<ChainStart>): Map<ChainStart, Chain> {
        val found = mutableMapOf<List<String>, VolumeBacking?>()
        // The lookups whose backing file is needed, and those a VM can't be checked without.
        val followed = starts.filter { it.follow }.map { it.lookup }.toMutableSet()
        val required = starts.filter { it.required }.map { it.lookup }.toMutableSet()
        var pending = starts.map { it.lookup }.distinct()
        var refreshed = false
        var depth = 0
        while (pending.isNotEmpty() && depth++ < MAX_BACKING_DEPTH) {
            val level = lookUpVolumes(pending).toMutableList()
            // A refresh may help a path or a volume, not a network image's name.
            val missing = level.indices.filter { i ->
                level[i] == null && pending[i] in required && (pending[i].size > 1 || pending[i][0].startsWith("/"))
            }
            if (!refreshed && missing.isNotEmpty()) {
                // Overlays made since a pool was last scanned (external snapshots, clones made
                // outside libvirt) only become volumes once it is refreshed.
                refreshed = true
                refreshActivePools()
                lookUpVolumes(missing.map { pending[it] }).forEachIndexed { k, v -> level[missing[k]] = v }
            }
            pending.zip(level).forEach { (lookup, v) -> found[lookup] = v }
            pending = pending.zip(level).mapNotNull { (lookup, v) ->
                v?.backing?.takeIf { lookup in followed && v.format in BACKED_FORMATS && v.backingFormat.mayHaveBacking() }
            }.map { listOf(it) }.distinct().filter { it !in found }
            followed += pending
            required += pending
        }
        return starts.associateWith { start ->
            // Missing when not found, or when the chain is longer than MAX_BACKING_DEPTH.
            val top = found[start.lookup] ?: return@associateWith Chain(emptyList(), complete = !start.required)
            val files = filesOf(top).toMutableList()
            if (!start.follow) return@associateWith Chain(files, complete = true)
            val seen = mutableSetOf<List<String>>()
            var lookup = start.lookup
            var v: VolumeBacking = top
            var format = start.format
            while (seen.add(lookup)) {
                when {
                    v.format in BACKED_FORMATS -> Unit
                    // libvirt found no backing file format in it, and the VM doesn't say otherwise.
                    v.format != null && format == null -> break
                    // libvirt didn't read the file as the VM does (it doesn't read a logical
                    // volume's content): what lies below it is unknown.
                    else -> return@associateWith Chain(files, complete = false)
                }
                val backing = v.backing ?: break
                files += backing
                format = v.backingFormat
                if (!format.mayHaveBacking()) break
                lookup = listOf(backing)
                v = found[lookup] ?: return@associateWith Chain(files, complete = false)
                files += filesOf(v)
            }
            Chain(files, complete = true)
        }
    }

    /**
     * A volume's path, and the volume it is an LVM snapshot of: libvirt gives the origin of a
     * logical volume (which has no format) as its backing store, and `lvremove -f`, which
     * vol-delete runs, removes an origin's snapshots with it.
     */
    private fun filesOf(v: VolumeBacking) = listOfNotNull(v.path, v.backing?.takeIf { v.format == null })

    /** Whether a file read as this format (null: not said) may have a backing file. */
    private fun String?.mayHaveBacking() = this == null || this in BACKED_FORMATS

    /**
     * vol-dumpxml for each lookup, parsed; null where no volume is found. libvirt finds a
     * volume by path only in the form its pool lists it, and writes a relative backing file as
     * "<overlay's directory>/<relative path>" (".../sub/../base.qcow2"), so a path that isn't
     * found is tried again in its directory as the host resolves it. Only the directory: QEMU
     * looks for a relative backing file next to the overlay as it opened it, so a file that is
     * itself a link isn't looked up as its target, whose backing file may be another one.
     */
    private suspend fun lookUpVolumes(lookups: List<List<String>>): List<VolumeBacking?> {
        val out = volumeXmls(lookups).toMutableList()
        fun dirOf(path: String) = path.substringBeforeLast('/').ifEmpty { "/" }
        val retry = lookups.indices.filter { out[it] == null && lookups[it].size == 1 }
        val dirs = resolvePaths(retry.map { dirOf(lookups[it][0]) })
        val again = retry.mapNotNull { i ->
            val path = lookups[i][0]
            val name = path.substringAfterLast('/')
            val dir = dirs[dirOf(path)] ?: return@mapNotNull null
            "${dir.trimEnd('/')}/$name".takeIf { name !in setOf("", ".", "..") && it != path }?.let { i to it }
        }
        volumeXmls(again.map { listOf(it.second) }).forEachIndexed { k, v -> out[again[k].first] = v }
        return out
    }

    private suspend fun volumeXmls(lookups: List<List<String>>): List<VolumeBacking?> =
        script(lookups.map { listOf("vol-dumpxml") + it }).map { xml -> xml?.let { runCatching { Parsers.parseVolumeBacking(it) }.getOrNull() } }

    /**
     * For each path, the names under which it may be the same file as another path: as given,
     * cleaned up ([normalizePath]) and as the host resolves it. More names can only make more
     * images look shared, never fewer.
     */
    private suspend fun sameFileKeys(paths: Collection<String>): Map<String, Set<String>> {
        val resolved = resolvePaths(paths)
        return paths.distinct().associateWith { setOfNotNull(it, normalizePath(it), resolved[it]) }
    }

    /**
     * [paths] with symbolic links, "." and ".." resolved by the host (`readlink -f`). Paths it
     * can't resolve (a missing directory, no permission, no readlink) are left out.
     */
    private suspend fun resolvePaths(paths: Collection<String>): Map<String, String> {
        val asked = paths.filter { it.startsWith("/") && '\n' !in it }.distinct()
        if (asked.isEmpty()) return emptyMap()
        // The paths go through stdin, one per line, so none is part of the command. Each answer
        // ends with a NUL, which no path holds (a link's target may hold a line break), and is
        // empty when readlink fails.
        val r = runner.run(
            "while IFS= read -r p; do r=\$(readlink -f -- \"\$p\" 2>/dev/null) || r=; printf '%s\\0' \"\$r\"; done",
            asked.joinToString("") { "$it\n" },
        )
        val answers = r.stdout.split('\u0000')
        // One answer per path, and nothing after the last one.
        if (answers.size != asked.size + 1 || answers.last().isNotEmpty()) return emptyMap()
        return asked.zip(answers).filter { (_, answer) -> answer.startsWith("/") }.toMap()
    }

    suspend fun rename(name: String, newName: String) = virsh("domrename", domainArg(name), newName)

    suspend fun defineXml(xml: String) = virsh("define", "/dev/stdin", stdin = xml)

    /** Shell command that attaches to the guest's serial console; run it in a PTY. */
    suspend fun consoleCommand(name: String): String = virshCommand(listOf("console", "--force", domainArg(name)))

    suspend fun vncDisplay(name: String): String? =
        runSuspendCatching { virsh("vncdisplay", domainArg(name)).trim() }.getOrNull()?.takeIf { it.isNotEmpty() }

    suspend fun changeMedia(name: String, target: String, isoPath: String?) {
        val dom = domainArg(name)
        if (isoPath.isNullOrBlank()) virsh("change-media", dom, target, "--eject", "--force")
        else virsh("change-media", dom, target, isoPath, "--insert", "--force")
    }

    // --- Snapshots -------------------------------------------------------------------------

    suspend fun snapshots(name: String): List<Snapshot> {
        val dom = domainArg(name)
        val current = runSuspendCatching { virsh("snapshot-current", "--name", dom).trim() }.getOrNull()
        val list = Parsers.parseSnapshotList(virshTable("snapshot-list", dom), current)
        val files = snapshotFiles(dom, list.map { it.name })
        return list.map { s -> s.copy(external = files[s.name]?.external == true) }
    }

    /** @param dom the domain as [domainArg] gives it. */
    private suspend fun snapshotFiles(dom: String, snapshots: List<String>): Map<String, SnapshotFiles> {
        if (snapshots.isEmpty()) return emptyMap()
        val xmls = script(snapshots.map { listOf("snapshot-dumpxml", dom, it) })
        return snapshots.zip(xmls).mapNotNull { (s, xml) -> xml?.let { runCatching { s to Parsers.parseSnapshotXml(it) }.getOrNull() } }.toMap()
    }

    /** How [createSnapshot] stored a snapshot. */
    enum class SnapshotKind { INTERNAL, EXTERNAL, DISKS_ONLY }

    /**
     * Thrown by [createSnapshot] instead of taking an external snapshot that could not be
     * reverted safely. Nothing has been created on the host when it is thrown.
     *
     * @property disks targets of the writable disks the snapshot would have left out (vdb,
     *   sdc...); empty when the refusal is due to the host's libvirt (too old, or not checkable).
     */
    class SnapshotRefusedException(message: String, val disks: List<String> = emptyList()) : Exception(message)

    /**
     * Takes a snapshot like virt-manager: internal (inside the qcow2 images) where libvirt
     * allows it, else external. Internal ones are impossible for running UEFI VMs whose NVRAM
     * isn't qcow2, which is libvirt's default; then the disks get overlay files and the memory
     * goes to a file next to the first disk. A VM with passed-through PCI devices (VFIO) can't
     * have its memory saved at all, so it gets the disks only, as after a power cut.
     * An external snapshot is only taken if the host's libvirt can revert it (9.9.0 or later)
     * and every writable disk can be part of it (see [externalSnapshotArgs]).
     *
     * @throws SnapshotRefusedException when an external snapshot is needed but couldn't be
     *   reverted safely; nothing is created.
     * @throws VirshException when virsh fails.
     */
    suspend fun createSnapshot(name: String, snapshot: String, description: String?): SnapshotKind {
        val base = mutableListOf("snapshot-create-as", domainArg(name), snapshot)
        if (!description.isNullOrBlank()) base += listOf("--description", description)
        try {
            virsh(*base.toTypedArray())
            return SnapshotKind.INTERNAL
        } catch (e: VirshException) {
            if (!isInternalSnapshotUnsupported(e.message)) throw e
        }
        val def = Parsers.parseDomainXml(dumpXml(name))
        // libvirt creates external snapshots that it can only revert since 9.9.0, so check
        // before creating anything.
        if (!Parsers.supportsExternalSnapshots(virsh("capabilities"), def.arch)) {
            throw SnapshotRefusedException(
                "Snapshot not created: libvirt can't take an internal snapshot of this VM, and the host " +
                    "doesn't report that it can revert external snapshots (<externalSnapshot/> in virsh capabilities). " +
                    "Reverting them needs libvirt 9.9.0 or later.",
            )
        }
        val running = runSuspendCatching { domInfo(name).state.isActive }.getOrDefault(false)
        if (running) {
            try {
                virsh(*externalSnapshotArgs(base, def, name, snapshot, withMemory = true).toTypedArray())
                return SnapshotKind.EXTERNAL
            } catch (e: VirshException) {
                if (!isMemoryUnsaveable(e.message)) throw e
            }
        }
        virsh(*externalSnapshotArgs(base, def, name, snapshot, withMemory = false).toTypedArray())
        return if (running) SnapshotKind.DISKS_ONLY else SnapshotKind.EXTERNAL
    }

    // --- Snapshots helpers ---------------------------------------------------------------

    /**
     * Arguments for an external snapshot. Hard disks given by a file path get overlay files.
     * CD-ROMs, read-only disks and empty floppy drives are left out: the guest can't change them.
     * Any other writable disk (LVM or ZFS block device, pool volume, network disk, LUN, floppy
     * image) can't get an overlay here, and leaving it out would make reverting unsafe: the
     * saved memory and the other disks would be paired with that disk's newer contents. Such a
     * VM is refused instead.
     *
     * @throws SnapshotRefusedException if writable disks would be left out; it lists their
     *   targets.
     */
    internal fun externalSnapshotArgs(base: List<String>, def: DomainDefinition, name: String, snapshot: String, withMemory: Boolean): List<String> {
        val args = base.toMutableList()
        val disks = def.disks.filter { it.target != null }
        val withOverlay = disks.filter { it.device == "disk" && !it.readOnly && it.type == "file" && it.source != null }
        val unchangeable = disks.filter { it.device == "cdrom" || it.readOnly || (it.device == "floppy" && it.source == null) }
        val leftOut = disks.filter { it !in withOverlay && it !in unchangeable }
        if (leftOut.isNotEmpty()) {
            val which = (if (leftOut.size == 1) "disk " else "disks ") +
                leftOut.joinToString(", ") { d -> d.target + (d.source?.let { " ($it)" } ?: "") }
            throw SnapshotRefusedException(
                "Snapshot not created: libvirt can't take an internal snapshot of this VM, and an external one would " +
                    "leave out the writable $which. Only hard disks given by a file path can be part of it, not block " +
                    "devices (LVM, ZFS), pool volumes, network disks or floppy images. Reverting to it would mix older " +
                    "and newer disk contents.",
                leftOut.map { it.target!! },
            )
        }
        if (withMemory) {
            val dir = withOverlay.firstOrNull()?.source?.substringBeforeLast('/') ?: "/var/lib/libvirt/qemu/snapshot"
            args += listOf("--memspec", "file=$dir/$name-$snapshot.mem,snapshot=external")
        } else {
            args += "--disk-only"
        }
        disks.forEach { d -> args += listOf("--diskspec", "${d.target},snapshot=" + if (d in withOverlay) "external" else "no") }
        return args
    }

    /** Saving memory works like a migration, which passed-through devices (VFIO) don't support. */
    private fun isMemoryUnsaveable(message: String?): Boolean {
        val m = message ?: return false
        return m.contains("cannot migrate", true) || m.contains("migration is not supported", true) ||
            (m.contains("VFIO", true) && m.contains("migrat", true))
    }

    private fun isInternalSnapshotUnsupported(message: String?): Boolean {
        val m = message ?: return false
        return m.contains("internal snapshot", true) && (m.contains("not supported", true) || m.contains("require", true))
    }

    /** Returns why the CD-ROM repair after the revert failed, or null if it didn't. */
    suspend fun revertSnapshot(name: String, snapshot: String): String? {
        virsh("snapshot-revert", domainArg(name), snapshot)
        // Best effort: a failed repair must not make the revert look failed.
        return try {
            val dom = domainArg(name)
            repairSnapshotMedia(name, dom, snapshotXml(dom, snapshot))
            null
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            e.message ?: e.javaClass.simpleName
        }
    }

    suspend fun deleteSnapshot(name: String, snapshot: String) {
        restoreSnapshotMedia(name, snapshot)
        virsh("snapshot-delete", domainArg(name), snapshot)
    }

    /**
     * Repairs what reverting to an external snapshot does to CD-ROMs (see [SnapshotRepair]):
     * the snapshot's metadata gets its media disks back to "not snapshotted", and the saved
     * configuration its ISO with the right format. The running VM keeps its CD-ROM until it
     * is shut down. Returns whether anything was repaired.
     */
    suspend fun restoreSnapshotMedia(name: String, snapshot: String): Boolean {
        val dom = domainArg(name)
        val snapXml = runSuspendCatching { snapshotXml(dom, snapshot) }.getOrNull() ?: return false
        return repairSnapshotMedia(name, dom, snapXml)
    }

    private suspend fun snapshotXml(dom: String, snapshot: String) = virsh("snapshot-dumpxml", "--security-info", dom, snapshot)

    private suspend fun repairSnapshotMedia(name: String, dom: String, snapXml: String): Boolean {
        var repaired = false
        SnapshotRepair.fixSnapshot(snapXml)?.let { fixed ->
            virsh("snapshot-create", dom, "/dev/stdin", "--redefine", stdin = fixed)
            repaired = true
        }
        SnapshotRepair.fixDomain(dumpXml(name, inactive = true), snapXml)?.let { fixed ->
            defineXml(fixed)
            repaired = true
        }
        return repaired
    }

    // --- Networks --------------------------------------------------------------------------

    suspend fun networks(): List<VirtualNetwork> = Parsers.parseNetList(virshTable("net-list", "--all"))
    suspend fun networkDetails(name: String) = Parsers.parseNetworkXml(virsh("net-dumpxml", name))
    suspend fun startNetwork(name: String) = virsh("net-start", name)
    suspend fun stopNetwork(name: String) = virsh("net-destroy", name)
    suspend fun setNetworkAutostart(name: String, enabled: Boolean) =
        if (enabled) virsh("net-autostart", name) else virsh("net-autostart", "--disable", name)

    // --- Storage ---------------------------------------------------------------------------

    suspend fun pools(): List<StoragePool> = Parsers.parsePoolList(virshTable("pool-list", "--all", "--details"))
    suspend fun volumes(pool: String): List<StorageVolume> = Parsers.parseVolList(virshTable("vol-list", pool, "--details"))
    suspend fun startPool(name: String) = virsh("pool-start", name)
    suspend fun stopPool(name: String) = virsh("pool-destroy", name)
    suspend fun refreshPool(name: String) = virsh("pool-refresh", name)
    suspend fun deleteVolume(pool: String, volume: String) = virsh("vol-delete", "--pool", pool, volume)

    /**
     * Creates a volume and returns its path. If the path can't be read, the new volume is deleted
     * again (best effort): the caller would not learn of it and so could not remove it.
     */
    suspend fun createVolume(pool: String, name: String, sizeGiB: Int, format: String = "qcow2"): String {
        // Outside the try: if this fails, the name may belong to a volume that was already there.
        virsh("vol-create-as", pool, name, "${sizeGiB}G", "--format", format)
        return try {
            virsh("vol-path", "--pool", pool, name).trim()
        } catch (e: Throwable) {
            withContext(NonCancellable) { runCatching { deleteVolume(pool, name) } }
            throw e
        }
    }

    /** A volume name based on [base] (e.g. "vm.qcow2") that doesn't exist in [pool] yet: vm.qcow2, vm-1.qcow2, ... */
    suspend fun uniqueVolumeName(pool: String, base: String): String {
        val taken = runSuspendCatching { volumes(pool).map { it.name }.toSet() }.getOrDefault(emptySet())
        if (base !in taken) return base
        val stem = base.substringBeforeLast('.')
        val ext = base.substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" }
        return generateSequence(1) { it + 1 }.map { "$stem-$it$ext" }.first { it !in taken }
    }

    // --- Host interfaces -------------------------------------------------------------------

    /**
     * Linux bridges on the host (from sysfs, so no netcf/root needed), excluding the ones libvirt
     * creates for its own virtual networks. Null if the host couldn't be queried.
     */
    suspend fun hostBridges(libvirtBridges: Set<String> = emptySet()): List<String>? {
        val r = runner.run("for d in /sys/class/net/*/bridge; do [ -d \"\$d\" ] && basename \"\$(dirname \"\$d\")\"; done; true", null)
        if (!r.ok) return null
        return r.stdout.lines().map { it.trim() }.filter { it.isNotEmpty() && it !in libvirtBridges }.sorted()
    }

    // --- Editing definitions ---------------------------------------------------------------

    /** Saves user-edited XML for [name]; refuses edits that would create or rename a VM instead. */
    suspend fun redefine(name: String, uuid: String?, xml: String) {
        val (newName, newUuid) = DomainXmlEditor.identity(xml)
        if (newName != name) throw VirshException("Changing <name> here would create a new VM. Use Rename instead.")
        if (uuid != null && newUuid != null && !newUuid.equals(uuid, ignoreCase = true)) {
            throw VirshException("The <uuid> must not change.")
        }
        defineXml(xml)
    }

    // --- Full configuration editing (virt-manager's details window) ------------------------

    suspend fun inactiveConfig(name: String) = DomainConfig.parse(dumpXml(name, inactive = true))

    /** Saves an edited configuration of [name]; the identity checks of [redefine] apply. */
    suspend fun saveConfig(name: String, config: DomainConfig) = redefine(name, config.uuid, config.toXml())

    /**
     * Host USB or PCI devices that can be passed through, in address order. Every device libvirt
     * reports is returned (virt-manager shows them all too); [HostDevice.isBridge] marks the ones
     * that make no sense to assign.
     *
     * PCI devices are also read from sysfs: libvirt silently leaves out any PCI device whose
     * config space it fails to read (typically a GPU that stopped answering after a failed reset),
     * and such devices are exactly the ones people look for. They come with
     * [HostDevice.inLibvirt] false.
     */
    suspend fun hostDevices(type: String): List<HostDevice> {
        val cap = if (type == "usb") "usb_device" else "pci"
        val listed = runSuspendCatching { virsh("nodedev-list", "--cap", cap).lines().map { it.trim() }.filter { it.isNotEmpty() } }
        val names = listed.getOrDefault(emptyList())
        val xmls = if (names.isEmpty()) emptyList() else script(names.map { listOf("nodedev-dumpxml", it) })
        val fromLibvirt = names.zip(xmls).map { (name, xml) ->
            // Never drop a device just because its details couldn't be read.
            xml?.let(HostInventory::parseNodedev) ?: HostInventory.placeholder(type, name)
        }
        val merged = if (type == "pci") HostInventory.mergePci(fromLibvirt, sysfsPciDevices()) else fromLibvirt
        // Nothing from either source: report why libvirt couldn't list devices.
        if (merged.isEmpty()) listed.getOrThrow()
        val devices = merged.filterNot { it.type == "usb" && it.vendorId == "0x1d6b" } // root hubs can't be passed through
        // Identical USB devices can only be told apart by bus/device address.
        val dupes = devices.filter { it.type == "usb" }.groupBy { "${it.vendorId}:${it.productId}" }.filter { it.value.size > 1 }.keys
        return devices.map { d ->
            if (d.type == "usb" && "${d.vendorId}:${d.productId}" in dupes) d.copy(settings = d.settings.copy(pinUsbAddress = true)) else d
        }.sortedBy { it.address }
    }

    private suspend fun sysfsPciDevices(): List<HostDevice> {
        val r = runner.run(HostInventory.SYSFS_PCI_SCRIPT, null)
        return if (r.ok) HostInventory.parseSysfsPci(r.stdout) else emptyList()
    }

    /** OS variants from the host's libosinfo, or a built-in list if it isn't installed. */
    suspend fun osVariants(): List<OsVariant> {
        val r = runner.run("osinfo-query os -f short-id,name,id 2>/dev/null", null)
        val parsed = if (r.ok) HostInventory.parseOsinfoQuery(r.stdout) else emptyList()
        return parsed.ifEmpty { HostInventory.fallbackOs }.sortedBy { it.name.lowercase() }
    }

    /** Hypervisor capabilities for a VM like [config] (virt type, arch and machine). */
    suspend fun domainCapabilities(config: DomainConfig): DomainCapabilities = runSuspendCatching {
        val args = mutableListOf("domcapabilities")
        config.domainType?.let { args += listOf("--virttype", it) }
        config.arch?.let { args += listOf("--arch", it) }
        config.machine?.let { args += listOf("--machine", it) }
        DomainCapabilities.parse(virsh(*args.toTypedArray()))
    }.getOrDefault(DomainCapabilities.UNKNOWN)

    suspend fun cpuModels(arch: String): List<String> =
        runSuspendCatching { virsh("cpu-models", arch).lines().map { it.trim() }.filter { it.isNotEmpty() } }.getOrDefault(emptyList())

    /** All ISO images in active pools, used by the New VM wizard. */
    suspend fun isoImages(onPoolError: (Throwable) -> Unit = {}): List<StorageVolume> =
        pools().filter { it.active }.flatMap { pool ->
            try {
                volumes(pool.name)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                onPoolError(e) // the other pools are still searched
                emptyList()
            }
        }.filter { it.name.endsWith(".iso", ignoreCase = true) || it.path.endsWith(".iso", ignoreCase = true) }
}

/** Length of a UUID in its usual text form, which virsh tries as a UUID before a name. */
private const val UUID_LENGTH = 36

/** Backing chains longer than this count as unchecked by [VirshClient.diskUsers]. */
private const val MAX_BACKING_DEPTH = 64

/** The image formats libvirt reads a backing file from (as of libvirt 8.0.0). */
private val BACKED_FORMATS = setOf("cow", "qcow", "qcow2", "qed", "vmdk")

/**
 * [path] cleaned up without asking the host: no repeated "/", no "." parts, and each "dir/.."
 * removed. Paths that aren't absolute are returned as they are. A symbolic link before a ".."
 * can make this name another file; [VirshClient.diskUsers] only uses it to find more matches.
 */
internal fun normalizePath(path: String): String {
    if (!path.startsWith("/")) return path
    val parts = ArrayDeque<String>()
    for (part in path.split('/')) {
        when (part) {
            "", "." -> Unit
            ".." -> parts.removeLastOrNull()
            else -> parts.addLast(part)
        }
    }
    return parts.joinToString("/", prefix = "/")
}

/**
 * Whether virsh could read the domain argument [name] as something other than a name. virsh
 * tries it as an ID if strtol reads all of it as a decimal integer (leading blanks, a sign and
 * leading zeros allowed, so "2", "02" and "+2"), and as a UUID if it is 36 characters long.
 * Some names that fit are not actually read as one (an integer too large for an ID, 36
 * characters that aren't a UUID); treating them the same costs only a lookup.
 */
internal fun isReadableAsIdOrUuid(name: String): Boolean =
    name.length == UUID_LENGTH || Regex("""\s*[+-]?[0-9]+""").matches(name)
