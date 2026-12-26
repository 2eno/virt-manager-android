package dev.virtmanager.android.ui.host

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.Insights
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.outlined.Computer
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.Insights
import androidx.compose.material.icons.outlined.LinkOff
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.virtmanager.android.R
import dev.virtmanager.android.ui.app
import dev.virtmanager.android.ui.components.ErrorBanner

private enum class HostTab(@param:StringRes val label: Int, val icon: ImageVector, val selectedIcon: ImageVector) {
    MACHINES(R.string.host_tab_machines, Icons.Outlined.Computer, Icons.Filled.Computer),
    OVERVIEW(R.string.host_tab_overview, Icons.Outlined.Insights, Icons.Filled.Insights),
    NETWORKS(R.string.host_tab_networks, Icons.Outlined.Hub, Icons.Filled.Hub),
    STORAGE(R.string.host_tab_storage, Icons.Outlined.Storage, Icons.Filled.Storage),
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HostScreen(
    connectionId: String,
    onBack: () -> Unit,
    onOpenVm: (String) -> Unit,
    onNewVm: () -> Unit,
    onConsole: (String) -> Unit,
) {
    val app = app()
    val vm: HostViewModel = viewModel(key = "host-$connectionId") { HostViewModel(app, connectionId) }
    val state by vm.state.collectAsState()
    var tab by rememberSaveable { mutableStateOfTab() }
    val snackbar = remember { SnackbarHostState() }

    LifecycleResumeEffect(vm) {
        vm.startPolling()
        onPauseOrDispose { vm.stopPolling() }
    }
    LaunchedEffect(state.message) {
        state.message?.let { snackbar.showSnackbar(it); vm.dismissMessage() }
    }

    // Loads wait for the refresh, so that they don't run into the failure it is about to clear.
    val refresh: () -> Unit = {
        vm.refresh {
            when (HostTab.entries[tab]) {
                HostTab.NETWORKS -> vm.loadNetworks()
                HostTab.STORAGE -> vm.loadPools()
                else -> Unit
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(state.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            state.uri,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.action_back)) } },
                actions = {
                    IconButton(onClick = refresh) { Icon(Icons.Outlined.Refresh, stringResource(R.string.action_refresh)) }
                    IconButton(onClick = { vm.disconnect(); onBack() }) { Icon(Icons.Outlined.LinkOff, stringResource(R.string.action_disconnect)) }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface),
            )
        },
        bottomBar = {
            NavigationBar {
                HostTab.entries.forEachIndexed { i, t ->
                    NavigationBarItem(
                        selected = tab == i,
                        onClick = { tab = i },
                        icon = { Icon(if (tab == i) t.selectedIcon else t.icon, null) },
                        label = { Text(stringResource(t.label)) },
                    )
                }
            }
        },
        floatingActionButton = {
            if (HostTab.entries[tab] == HostTab.MACHINES) {
                ExtendedFloatingActionButton(
                    onClick = onNewVm,
                    icon = { Icon(Icons.Filled.Add, null) },
                    text = { Text(stringResource(R.string.host_new_vm)) },
                )
            }
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            ErrorBanner(state.error, onDismiss = vm::dismissError, onRetry = refresh.takeIf { state.canRetry })
            when (HostTab.entries[tab]) {
                HostTab.MACHINES -> MachinesTab(state, vm, onOpenVm, onConsole)
                HostTab.OVERVIEW -> OverviewTab(state)
                HostTab.NETWORKS -> NetworksTab(state, vm)
                HostTab.STORAGE -> StorageTab(state, vm)
            }
        }
    }
}

private fun mutableStateOfTab() = androidx.compose.runtime.mutableIntStateOf(0)
