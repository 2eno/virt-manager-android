package dev.virtmanager.android.ui.host

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Album
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.InsertDriveFile
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.virtmanager.android.libvirt.DomainState
import dev.virtmanager.android.libvirt.StoragePool
import dev.virtmanager.android.libvirt.StorageVolume
import dev.virtmanager.android.libvirt.VirshClient
import dev.virtmanager.android.ui.components.ConfirmDialog
import dev.virtmanager.android.ui.components.EmptyState
import dev.virtmanager.android.ui.components.InfoRow
import dev.virtmanager.android.ui.components.ListPadding
import dev.virtmanager.android.ui.components.SectionCard
import dev.virtmanager.android.ui.components.StateBadge
import dev.virtmanager.android.ui.components.UsageBar
import dev.virtmanager.android.ui.theme.LocalStatusColors

/** "100.00 GiB" → bytes, for the usage bar. */
private fun parseSize(s: String?): Double? {
    if (s == null) return null
    val parts = s.trim().split(" ")
    val v = parts.getOrNull(0)?.toDoubleOrNull() ?: return null
    val mult = when (parts.getOrNull(1)?.lowercase()) {
        "kib" -> 1024.0
        "mib" -> 1024.0 * 1024
        "gib" -> 1024.0 * 1024 * 1024
        "tib" -> 1024.0 * 1024 * 1024 * 1024
        "pib" -> 1024.0 * 1024 * 1024 * 1024 * 1024
        else -> 1.0
    }
    return v * mult
}

/**
 * EN: The host's storage pools, loaded when the tab is shown. The list itself is [PoolsList],
 * which has no view model so that it can be tested on its own.
 *
 * FR : Les pools de stockage de l'hôte, chargés à l'affichage de l'onglet. La liste elle-même
 * est [PoolsList], sans view model pour pouvoir être testée seule.
 */
@Composable
fun StorageTab(state: HostUiState, vm: HostViewModel) {
    LaunchedEffect(Unit) { vm.loadPools() }
    PoolsList(
        pools = state.pools,
        volumes = state.volumes,
        onLoadVolumes = { pool -> vm.loadVolumes(pool) },
        onAction = { pool, action -> vm.poolAction(pool, action) },
    )
}

/**
 * EN: One card per pool of [pools], with its usage, its buttons and, once listed, its volumes.
 * Stopping a pool and deleting a volume are confirmed first (see [stopPoolMessage]):
 * `pool-destroy` can unmount, deactivate or disconnect the storage under the running VMs that
 * use it, and removes a transient pool for good; `vol-delete` can't be undone. Starting and
 * refreshing act at once.
 *
 * FR : Une carte par pool de [pools], avec son occupation, ses boutons et, une fois listés, ses
 * volumes. L'arrêt d'un pool et la suppression d'un volume sont confirmés d'abord (voir
 * [stopPoolMessage]) : `pool-destroy` peut démonter, désactiver ou déconnecter le stockage sous
 * les VM en marche qui l'utilisent, et supprime définitivement un pool transitoire ; `vol-delete`
 * est irréversible. Le démarrage et le rafraîchissement agissent tout de suite.
 *
 * @param pools EN: the pools, or null while loading. FR : les pools, ou null pendant le
 *   chargement.
 * @param volumes EN: the volumes listed so far, by pool name. FR : les volumes déjà listés, par
 *   nom de pool.
 * @param onLoadVolumes EN: lists a pool's volumes into [volumes] when its card is expanded.
 *   FR : liste les volumes d'un pool dans [volumes] quand sa carte est dépliée.
 * @param onAction EN: runs a change, given the pool's name and the virsh call to make; the
 *   caller reports errors and reloads the pools. FR : exécute une modification, à partir du nom
 *   du pool et de l'appel virsh à faire ; l'appelant affiche les erreurs et recharge les pools.
 */
@Composable
internal fun PoolsList(
    pools: List<StoragePool>?,
    volumes: Map<String, List<StorageVolume>>,
    onLoadVolumes: (pool: String) -> Unit,
    onAction: (pool: String, action: suspend VirshClient.() -> Unit) -> Unit,
) {
    var expanded by rememberSaveable { mutableStateOf(setOf<String>()) }
    var deleting by remember { mutableStateOf<Pair<String, StorageVolume>?>(null) }
    // EN: The pool whose Stop button was tapped, until the user confirms or cancels.
    // FR : Le pool dont le bouton Stop a été touché, jusqu'à confirmation ou annulation.
    var stopping by remember { mutableStateOf<StoragePool?>(null) }
    val colors = LocalStatusColors.current
    when {
        pools == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        pools.isEmpty() -> EmptyState(Icons.Outlined.Storage, "No storage pools", "This host has no libvirt storage pools defined.")
        else -> LazyColumn(contentPadding = ListPadding, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            items(pools, key = { it.name }) { pool ->
                val open = pool.name in expanded
                SectionCard(
                    title = pool.name,
                    icon = Icons.Outlined.Storage,
                    action = { StateBadge(if (pool.active) DomainState.RUNNING else DomainState.SHUTOFF) },
                ) {
                    val cap = parseSize(pool.capacity)
                    val alloc = parseSize(pool.allocation)
                    if (cap != null && alloc != null && cap > 0) {
                        UsageBar((alloc / cap).toFloat(), colors.disk)
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "${pool.allocation} used of ${pool.capacity} · ${pool.available} free",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(4.dp))
                    }
                    InfoRow("Autostart", if (pool.autostart) "Yes" else "No")
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                        if (pool.active) {
                            TextButton(onClick = {
                                expanded = if (open) expanded - pool.name else expanded + pool.name
                                if (!open) onLoadVolumes(pool.name)
                            }) {
                                Icon(if (open) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, null)
                                Spacer(Modifier.width(4.dp))
                                Text("Volumes")
                            }
                            OutlinedButton(onClick = { onAction(pool.name) { refreshPool(pool.name) } }) { Text("Refresh") }
                            OutlinedButton(onClick = { stopping = pool }) { Text("Stop") }
                        } else {
                            FilledTonalButton(onClick = { onAction(pool.name) { startPool(pool.name) } }) { Text("Start") }
                        }
                    }
                    AnimatedVisibility(open) {
                        Column {
                            val vols = volumes[pool.name]
                            when {
                                vols == null -> CircularProgressIndicator(Modifier.padding(8.dp))
                                vols.isEmpty() -> Text("No volumes", style = MaterialTheme.typography.bodySmall)
                                else -> vols.forEach { v ->
                                    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                                        Icon(
                                            if (v.name.endsWith(".iso", true)) Icons.Outlined.Album else Icons.Outlined.InsertDriveFile,
                                            null,
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                        Spacer(Modifier.width(12.dp))
                                        Column(Modifier.weight(1f)) {
                                            Text(v.name, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            Text(
                                                listOfNotNull(v.capacity, v.allocation?.let { "$it allocated" }).joinToString(" · "),
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                        IconButton(onClick = { deleting = pool.name to v }) { Icon(Icons.Outlined.Delete, "Delete volume") }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    deleting?.let { (pool, vol) ->
        ConfirmDialog(
            title = "Delete volume?",
            message = "${vol.path} will be permanently deleted from the host.",
            confirmLabel = "Delete",
            destructive = true,
            onConfirm = { onAction(pool) { deleteVolume(pool, vol.name) }; deleting = null },
            onDismiss = { deleting = null },
        )
    }
    stopping?.let { pool ->
        ConfirmDialog(
            title = "Stop pool \"${pool.name}\"?",
            message = stopPoolMessage(pool),
            confirmLabel = "Stop",
            destructive = true,
            onConfirm = { onAction(pool.name) { stopPool(pool.name) }; stopping = null },
            onDismiss = { stopping = null },
        )
    }
}

/**
 * EN: What stopping [pool] does, for its confirmation dialog. libvirt stops managing its volumes
 * and tries to unmount, deactivate or disconnect the storage behind it (NFS, iSCSI, LVM…), which
 * can break the running VMs that use it; libvirt doesn't delete or change the data on it. A
 * transient pool (e.g. created with `pool-create`) is removed by `pool-destroy` and can't be
 * started again from this app.
 *
 * FR : Ce que fait l'arrêt de [pool], pour son dialogue de confirmation. libvirt cesse de gérer
 * ses volumes et tente de démonter, de désactiver ou de déconnecter le stockage sous-jacent (NFS,
 * iSCSI, LVM…), ce qui peut casser les VM en marche qui l'utilisent ; libvirt ne supprime ni ne
 * modifie les données. Un pool transitoire (par exemple créé par `pool-create`) est supprimé par
 * `pool-destroy` et ne peut plus être redémarré depuis cette app.
 */
internal fun stopPoolMessage(pool: StoragePool): String =
    "libvirt stops managing this pool's volumes and tries to unmount, deactivate or disconnect its storage " +
        "(NFS, iSCSI, LVM…), which can break running VMs that use it. libvirt doesn't delete or change the data on it." +
        if (pool.persistent) "" else
            " This pool is transient: stopping it removes it from libvirt, so it can't be started again from this app."
