package dev.virtmanager.android.ui.host

import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.virtmanager.android.ui.components.ConfirmDialog
import dev.virtmanager.android.ui.components.EmptyState
import dev.virtmanager.android.ui.components.InfoRow
import dev.virtmanager.android.ui.components.ListPadding
import dev.virtmanager.android.ui.components.SectionCard
import dev.virtmanager.android.ui.components.StateBadge
import dev.virtmanager.android.libvirt.DomainState
import dev.virtmanager.android.libvirt.NetworkDetails
import dev.virtmanager.android.libvirt.VirshClient
import dev.virtmanager.android.libvirt.VirtualNetwork

/**
 * The host's virtual networks, loaded when the tab is shown. The list itself is
 * [NetworksList], which has no view model so that it can be tested on its own.
 */
@Composable
fun NetworksTab(state: HostUiState, vm: HostViewModel) {
    LaunchedEffect(Unit) { vm.loadNetworks() }
    NetworksList(state.networks, onAction = { name, action -> vm.networkAction(name, action) })
}

/**
 * One card per network of [list], with its autostart switch and a Start or Stop button.
 * Stopping is confirmed first (see [stopNetworkMessage]): `net-destroy` can cut off the running
 * VMs attached to the network, and removes a transient network for good, so a stray tap must not
 * run it. Starting and the autostart switch act at once.
 *
 * @param list the networks with their details (null if they couldn't be read), or null while
 *   loading.
 * @param onAction runs a change, given the network's name and the virsh call to make; the
 *   caller reports errors and reloads the list.
 */
@Composable
internal fun NetworksList(
    list: List<Pair<VirtualNetwork, NetworkDetails?>>?,
    onAction: (name: String, action: suspend VirshClient.() -> Unit) -> Unit,
) {
    // The network whose Stop button was tapped, until the user confirms or cancels.
    var stopping by remember { mutableStateOf<VirtualNetwork?>(null) }
    when {
        list == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        list.isEmpty() -> EmptyState(Icons.Outlined.Hub, "No virtual networks", "This host has no libvirt networks defined.")
        else -> LazyColumn(contentPadding = ListPadding, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            items(list, key = { it.first.name }) { (net, details) ->
                SectionCard(
                    title = net.name,
                    icon = Icons.Outlined.Hub,
                    action = { StateBadge(if (net.active) DomainState.RUNNING else DomainState.SHUTOFF) },
                ) {
                    InfoRow("Mode", details?.forwardMode?.uppercase())
                    InfoRow("Bridge", details?.bridge)
                    InfoRow(
                        "IPv4",
                        details?.ipAddress?.let { ip -> ip + (details.prefix?.let { "/$it" } ?: details.netmask?.let { " / $it" } ?: "") },
                    )
                    if (details?.dhcpStart != null) InfoRow("DHCP", "${details.dhcpStart} – ${details.dhcpEnd}")
                    InfoRow("Persistent", if (net.persistent) "Yes" else "No")
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.toggleable(value = net.autostart, role = Role.Switch) { on ->
                            onAction(net.name) { setNetworkAutostart(net.name, on) }
                        },
                    ) {
                        Text("Autostart", Modifier.weight(1f))
                        Switch(checked = net.autostart, onCheckedChange = null)
                    }
                    Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxSize()) {
                        if (net.active) {
                            OutlinedButton(onClick = { stopping = net }) { Text("Stop") }
                        } else {
                            FilledTonalButton(onClick = { onAction(net.name) { startNetwork(net.name) } }) { Text("Start") }
                        }
                        Spacer(Modifier.width(4.dp))
                    }
                }
            }
        }
    }
    stopping?.let { net ->
        ConfirmDialog(
            title = "Stop network \"${net.name}\"?",
            message = stopNetworkMessage(net),
            confirmLabel = "Stop",
            destructive = true,
            onConfirm = { onAction(net.name) { stopNetwork(net.name) }; stopping = null },
            onDismiss = { stopping = null },
        )
    }
}

/**
 * What stopping [net] does, for its confirmation dialog. Running VMs attached to it may lose
 * their network access: they do when libvirt owns the bridge (e.g. NAT, routed, isolated
 * networks), not when the network only points to a bridge of the host. A transient network (e.g.
 * created with `net-create`, see "Persistent") is removed by `net-destroy` and can't be started
 * again from this app.
 */
internal fun stopNetworkMessage(net: VirtualNetwork): String =
    "Running VMs attached to this network may lose their network access." +
        if (net.persistent) "" else
            " This network is transient: stopping it removes it from libvirt, so it can't be started again from this app."
