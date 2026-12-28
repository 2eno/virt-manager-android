package dev.virtmanager.android.ui.connections

import androidx.annotation.StringRes
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.outlined.BrightnessMedium
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.LinkOff
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.virtmanager.android.R
import dev.virtmanager.android.data.ConnectionProfile
import dev.virtmanager.android.data.ConnectionStatus
import dev.virtmanager.android.data.StoredData
import dev.virtmanager.android.data.ThemeMode
import dev.virtmanager.android.ui.app
import dev.virtmanager.android.ui.components.ConfirmDialog
import dev.virtmanager.android.ui.components.EmptyState
import dev.virtmanager.android.ui.components.ErrorBanner
import dev.virtmanager.android.ui.components.ListPadding
import dev.virtmanager.android.ui.components.PasswordDialog
import dev.virtmanager.android.ui.theme.LocalStatusColors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConnectionsScreen(
    onAdd: () -> Unit,
    onEdit: (String) -> Unit,
    onOpen: (String) -> Unit,
) {
    val app = app()
    val vm: ConnectionsViewModel = viewModel { ConnectionsViewModel(app) }
    val profiles by vm.profiles.collectAsState()
    val unreadable by vm.unreadable.collectAsState()
    val status by vm.status.collectAsState()
    val error by vm.error.collectAsState()
    val passwordFor by vm.passwordRequest.collectAsState()
    val theme by vm.themeMode.collectAsState()
    val blockScreenshots by vm.blockScreenshots.collectAsState()
    var deleting by remember { mutableStateOf<ConnectionProfile?>(null) }
    var resetting by remember { mutableStateOf<StoredData?>(null) }
    var themeMenu by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) { vm.opened.collect { onOpen(it) } }
    LaunchedEffect(profiles) { profiles?.let(vm::autoConnect) }

    val scroll = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    Scaffold(
        modifier = Modifier.nestedScroll(scroll.nestedScrollConnection),
        topBar = {
            LargeTopAppBar(
                title = { Text(stringResource(R.string.connections_title)) },
                actions = {
                    Box {
                        IconButton(onClick = { themeMenu = true }) {
                            Icon(Icons.Outlined.BrightnessMedium, stringResource(R.string.connections_theme))
                        }
                        DropdownMenu(expanded = themeMenu, onDismissRequest = { themeMenu = false }) {
                            ThemeMode.entries.forEach { mode ->
                                DropdownMenuItem(
                                    text = { Text(stringResource(themeLabel(mode))) },
                                    leadingIcon = { RadioButton(selected = theme == mode, onClick = null) },
                                    onClick = { vm.setTheme(mode); themeMenu = false },
                                )
                            }
                            HorizontalDivider()
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.connections_block_screenshots)) },
                                leadingIcon = { Checkbox(checked = blockScreenshots, onCheckedChange = null) },
                                onClick = { vm.setBlockScreenshots(!blockScreenshots) },
                            )
                        }
                    }
                },
                scrollBehavior = scroll,
            )
        },
        floatingActionButton = {
            // Nothing can be saved next to connections that can't be read.
            if (StoredData.CONNECTIONS !in unreadable) {
                ExtendedFloatingActionButton(
                    onClick = onAdd,
                    icon = { Icon(Icons.Filled.Add, null) },
                    text = { Text(stringResource(R.string.connections_add)) },
                )
            }
        },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            ErrorBanner(error, onDismiss = { vm.error.value = null })
            unreadable.forEach { data -> UnreadableBanner(data, onReset = { resetting = data }) }
            val list = profiles
            val missingJumpHost = stringResource(R.string.connections_missing_jump_host)
            when {
                list == null -> Unit
                list.isEmpty() -> EmptyState(
                    icon = Icons.Outlined.Dns,
                    title = stringResource(R.string.connections_empty_title),
                    message = stringResource(R.string.connections_empty_message),
                    action = { FilledTonalButton(onClick = onAdd) { Text(stringResource(R.string.connections_empty_action)) } },
                )
                else -> LazyColumn(
                    contentPadding = ListPadding,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    items(list, key = { it.id }) { profile ->
                        ConnectionCard(
                            profile = profile,
                            via = profile.jumpHostId?.let { id -> list.firstOrNull { it.id == id }?.name ?: missingJumpHost },
                            status = status[profile.id] ?: ConnectionStatus.Disconnected,
                            onOpen = { vm.open(profile) },
                            onDisconnect = { vm.disconnect(profile.id) },
                            onEdit = { onEdit(profile.id) },
                            onDelete = { deleting = profile },
                        )
                    }
                }
            }
        }
    }

    passwordFor?.let { req ->
        val hop = req.hop
        val account = "${hop.username}@${hop.host}"
        PasswordDialog(
            title = stringResource(R.string.connections_password_title, req.profile.name),
            message = if (hop.id != req.profile.id) stringResource(R.string.connections_password_jump_host, hop.name, account) else account,
            onConfirm = { vm.passwordEntered(req, it) },
            onDismiss = { vm.passwordRequest.value = null },
        )
    }
    deleting?.let { p ->
        ConfirmDialog(
            title = stringResource(R.string.connections_delete_title),
            message = stringResource(R.string.connections_delete_message, p.name),
            confirmLabel = stringResource(R.string.action_delete),
            destructive = true,
            onConfirm = { vm.delete(p); deleting = null },
            onDismiss = { deleting = null },
        )
    }
    resetting?.let { data ->
        val hosts = data == StoredData.KNOWN_HOSTS
        ConfirmDialog(
            title = stringResource(if (hosts) R.string.unreadable_hosts_reset_title else R.string.unreadable_connections_reset_title),
            message = stringResource(if (hosts) R.string.unreadable_hosts_reset_message else R.string.unreadable_connections_reset_message),
            confirmLabel = stringResource(R.string.unreadable_reset_confirm),
            destructive = true,
            onConfirm = { vm.reset(data); resetting = null },
            onDismiss = { resetting = null },
        )
    }
}

/** Says that [data] can't be read. It can't be dismissed: only a reset gets the app working again. */
@Composable
private fun UnreadableBanner(data: StoredData, onReset: () -> Unit) {
    val message = when (data) {
        StoredData.CONNECTIONS -> R.string.unreadable_connections
        StoredData.KNOWN_HOSTS -> R.string.unreadable_hosts
    }
    Surface(
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Row(Modifier.padding(start = 16.dp, end = 4.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(message), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            TextButton(onClick = onReset) { Text(stringResource(R.string.unreadable_reset)) }
        }
    }
}

@Composable
private fun ConnectionCard(
    profile: ConnectionProfile,
    via: String?,
    status: ConnectionStatus,
    onOpen: () -> Unit,
    onDisconnect: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    val colors = LocalStatusColors.current
    ElevatedCard(onClick = onOpen, modifier = Modifier.fillMaxWidth().animateContentSize()) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.primaryContainer,
                modifier = Modifier.size(48.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(Icons.Outlined.Storage, null, tint = MaterialTheme.colorScheme.onPrimaryContainer)
                }
            }
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text(profile.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    if (via == null) profile.displayUri else stringResource(R.string.connections_address_via, profile.displayUri, via),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val (label, color) = when (status) {
                    ConnectionStatus.Connected -> stringResource(R.string.connections_status_connected) to colors.running
                    ConnectionStatus.Connecting -> stringResource(R.string.connections_status_connecting) to colors.paused
                    is ConnectionStatus.Failed -> status.message to colors.crashed
                    ConnectionStatus.Disconnected -> stringResource(R.string.connections_status_not_connected) to colors.stopped
                }
                Text(label, style = MaterialTheme.typography.labelMedium, color = color, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            if (status == ConnectionStatus.Connecting) {
                CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.5.dp)
            }
            Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Outlined.MoreVert, stringResource(R.string.action_more)) }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    if (status == ConnectionStatus.Connected) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.connections_disconnect)) },
                            leadingIcon = { Icon(Icons.Outlined.LinkOff, null) },
                            onClick = { menu = false; onDisconnect() },
                        )
                    }
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.action_edit)) },
                        leadingIcon = { Icon(Icons.Outlined.Edit, null) },
                        onClick = { menu = false; onEdit() },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.action_delete)) },
                        leadingIcon = { Icon(Icons.Outlined.Delete, null) },
                        onClick = { menu = false; onDelete() },
                    )
                }
            }
        }
    }
}

/** The label of [mode] in the theme menu. */
@StringRes
private fun themeLabel(mode: ThemeMode): Int = when (mode) {
    ThemeMode.SYSTEM -> R.string.theme_system
    ThemeMode.LIGHT -> R.string.theme_light
    ThemeMode.DARK -> R.string.theme_dark
}
