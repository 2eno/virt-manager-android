package dev.virtmanager.android.ui.host

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.virtmanager.android.R
import dev.virtmanager.android.ui.components.Format
import dev.virtmanager.android.ui.components.InfoRow
import dev.virtmanager.android.ui.components.MetricTile
import dev.virtmanager.android.ui.components.SectionCard
import dev.virtmanager.android.ui.components.UsageBar
import dev.virtmanager.android.ui.theme.LocalStatusColors

@Composable
fun OverviewTab(state: HostUiState) {
    val colors = LocalStatusColors.current
    val d = state.details
    val node = d?.node
    val mem = state.hostMem
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            MetricTile(
                label = stringResource(R.string.overview_host_cpu),
                value = Format.percent(state.hostCpuPercent),
                subtitle = node?.cpus?.let { pluralStringResource(R.plurals.overview_logical_cpus, it, it) },
                color = colors.cpu,
                history = state.hostCpuHistory,
                modifier = Modifier.weight(1f),
            )
            MetricTile(
                label = stringResource(R.string.overview_host_memory),
                value = mem?.let { Format.kib(it.usedKiB) } ?: "—",
                subtitle = mem?.let { stringResource(R.string.overview_memory_total, Format.kib(it.totalKiB)) },
                color = colors.memory,
                history = state.hostMemHistory,
                modifier = Modifier.weight(1f),
            )
        }

        val running = state.domains.count { it.state.isActive }
        SectionCard(stringResource(R.string.overview_guests), icon = Icons.Outlined.Memory) {
            InfoRow(stringResource(R.string.overview_running), stringResource(R.string.overview_running_count, running, state.domains.size))
            val allocated = state.domains.filter { it.state.isActive }.sumOf { it.memoryKiB ?: 0 }
            InfoRow(stringResource(R.string.overview_memory_allocated), Format.kib(allocated))
            val vcpus = state.domains.filter { it.state.isActive }.sumOf { it.vcpus ?: 0 }
            InfoRow(stringResource(R.string.overview_vcpus_in_use), node?.cpus?.let { "$vcpus / $it" } ?: vcpus.toString())
            if (mem != null && mem.totalKiB > 0) {
                Spacer(Modifier.height(8.dp))
                Text(stringResource(R.string.overview_memory_committed), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(4.dp))
                UsageBar(allocated.toFloat() / mem.totalKiB, colors.memory)
            }
        }

        SectionCard(stringResource(R.string.overview_host), icon = Icons.Outlined.Dns) {
            InfoRow(stringResource(R.string.overview_hostname), d?.hostname)
            InfoRow(stringResource(R.string.overview_hypervisor), d?.version?.hypervisor)
            InfoRow("libvirt", d?.version?.library)
            InfoRow(stringResource(R.string.overview_connection), d?.uri)
            InfoRow(stringResource(R.string.overview_architecture), node?.cpuModel)
            InfoRow(stringResource(R.string.overview_cpus), node?.cpus?.toString())
            InfoRow(
                stringResource(R.string.overview_topology),
                listOfNotNull(
                    node?.sockets?.let { pluralStringResource(R.plurals.overview_sockets, it, it) },
                    node?.coresPerSocket?.let { pluralStringResource(R.plurals.overview_cores, it, it) },
                    node?.threadsPerCore?.let { pluralStringResource(R.plurals.overview_threads, it, it) },
                ).joinToString(" · ").ifEmpty { null },
            )
            InfoRow(stringResource(R.string.overview_frequency), node?.cpuFrequencyMHz?.let { "$it MHz" })
            InfoRow(stringResource(R.string.overview_numa_cells), node?.numaCells?.toString())
            InfoRow(stringResource(R.string.overview_memory), Format.kib(node?.memoryKiB))
        }
    }
}
