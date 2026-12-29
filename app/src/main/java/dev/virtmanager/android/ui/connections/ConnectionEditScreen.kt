package dev.virtmanager.android.ui.connections

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.FileOpen
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Password
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenu
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import dev.virtmanager.android.data.AuthMethod
import dev.virtmanager.android.data.ConnectionProfile
import dev.virtmanager.android.data.JumpChain
import dev.virtmanager.android.data.SecretCipher
import dev.virtmanager.android.data.UnreadableDataException
import dev.virtmanager.android.data.isUnreadable
import dev.virtmanager.android.ssh.SshCrypto
import dev.virtmanager.android.ui.app
import dev.virtmanager.android.ui.components.ErrorBanner
import dev.virtmanager.android.ui.components.SecureWindow
import dev.virtmanager.android.ui.theme.MonoStyle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val uriPresets = listOf(
    "qemu:///system" to "QEMU/KVM (system)",
    "qemu:///session" to "QEMU/KVM user session",
    "lxc:///system" to "LXC containers",
    "xen:///system" to "Xen",
    "ch:///system" to "Cloud Hypervisor",
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConnectionEditScreen(connectionId: String?, onDone: () -> Unit) {
    val app = app()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    SecureWindow()

    var loaded by remember { mutableStateOf(connectionId == null) }
    var original by remember { mutableStateOf<ConnectionProfile?>(null) }
    var name by remember { mutableStateOf("") }
    var host by remember { mutableStateOf("") }
    var port by remember { mutableStateOf("22") }
    var username by remember { mutableStateOf("") }
    var uri by remember { mutableStateOf("qemu:///system") }
    var auth by remember { mutableStateOf(AuthMethod.PASSWORD) }
    var password by remember { mutableStateOf("") }
    var savePassword by remember { mutableStateOf(true) }
    var privateKey by remember { mutableStateOf("") }
    var passphrase by remember { mutableStateOf("") }
    // Saved credentials that can't be decrypted any more: their fields start empty.
    var passwordUnreadable by remember { mutableStateOf(false) }
    var keyUnreadable by remember { mutableStateOf(false) }
    var passphraseUnreadable by remember { mutableStateOf(false) }
    var loadedKey by remember { mutableStateOf("") }
    var sudo by remember { mutableStateOf(false) }
    var compression by remember { mutableStateOf(true) }
    var autoConnect by remember { mutableStateOf(false) }
    var showSecret by remember { mutableStateOf(false) }
    var publicKey by remember { mutableStateOf<String?>(null) }
    var uriMenu by remember { mutableStateOf(false) }
    var sshOnly by remember { mutableStateOf(false) }
    var jumpHostId by remember { mutableStateOf<String?>(null) }
    var advanced by remember { mutableStateOf(false) }
    var jumpMenu by remember { mutableStateOf(false) }
    val savedProfiles by app.repository.connections.collectAsState(initial = null)
    val profiles = savedProfiles.orEmpty()
    var error by remember { mutableStateOf<String?>(null) }
    var keyImportError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(connectionId) {
        if (connectionId == null) return@LaunchedEffect
        val p = try {
            app.repository.get(connectionId)
        } catch (e: UnreadableDataException) {
            error = e.message
            null
        } ?: return@LaunchedEffect
        original = p
        name = p.name; host = p.host; port = p.port.toString(); username = p.username
        uri = p.libvirtUri; auth = p.authMethod; sudo = p.useSudo; compression = p.compression
        autoConnect = p.autoConnect
        sshOnly = p.sshOnly; jumpHostId = p.jumpHostId
        // Open the advanced settings when one of them is in use, so nothing set stays hidden.
        advanced = p.sshOnly || p.jumpHostId != null || p.useSudo
        withContext(Dispatchers.Default) {
            password = SecretCipher.decrypt(p.encryptedPassword).orEmpty()
            privateKey = SecretCipher.decrypt(p.encryptedPrivateKey).orEmpty()
            passphrase = SecretCipher.decrypt(p.encryptedKeyPassphrase).orEmpty()
            loadedKey = privateKey
            passwordUnreadable = isUnreadable(p.encryptedPassword)
            keyUnreadable = isUnreadable(p.encryptedPrivateKey)
            passphraseUnreadable = isUnreadable(p.encryptedKeyPassphrase)
        }
        savePassword = p.encryptedPassword != null || p.authMethod == AuthMethod.KEY
        loaded = true
    }

    val importKey = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                when (val result = readPrivateKeyFile(stream)) {
                    is KeyImportResult.Success -> {
                        keyImportError = null
                        privateKey = result.text + "\n"
                    }
                    is KeyImportResult.FileTooLarge -> {
                        keyImportError = "File is too large for a private key (max ${result.maxSize / 1024} KiB)"
                    }
                    is KeyImportResult.NotUtf8 -> {
                        keyImportError = "The file does not contain valid UTF-8 text"
                    }
                    is KeyImportResult.MissingPrivateKeyMarker -> {
                        keyImportError = "The file is not a private key (no \"-----BEGIN\" marker)"
                    }
                }
            }
        }
    }

    val portValue = port.toIntOrNull()
    val valid = host.isNotBlank() && username.isNotBlank() && portValue != null && portValue in 1..65535 &&
        (sshOnly || uri.contains(":/")) && (auth == AuthMethod.PASSWORD || privateKey.contains("PRIVATE KEY"))

    fun save() {
        scope.launch {
            // An unreadable credential the user didn't replace stays stored as it is. A passphrase
            // belongs to its key: with another key, an empty field means that there is none.
            val keepPassword = passwordUnreadable && password.isEmpty()
            val keepPassphrase = passphraseUnreadable && passphrase.isEmpty() && privateKey == loadedKey
            val profile = withContext(Dispatchers.Default) {
                (original ?: ConnectionProfile(name = "", host = "")).copy(
                    name = name.ifBlank { host.trim() },
                    host = host.trim(),
                    port = portValue ?: 22,
                    username = username.trim(),
                    libvirtUri = uri.trim(),
                    authMethod = auth,
                    useSudo = sudo,
                    compression = compression,
                    autoConnect = autoConnect,
                    sshOnly = sshOnly,
                    jumpHostId = jumpHostId,
                    encryptedPassword = when {
                        auth != AuthMethod.PASSWORD || !savePassword -> null
                        keepPassword -> original?.encryptedPassword
                        else -> SecretCipher.encrypt(password)
                    },
                    encryptedPrivateKey = if (auth == AuthMethod.KEY) SecretCipher.encrypt(privateKey.trim() + "\n") else null,
                    encryptedKeyPassphrase = when {
                        auth != AuthMethod.KEY -> null
                        keepPassphrase -> original?.encryptedKeyPassphrase
                        else -> SecretCipher.encrypt(passphrase)
                    },
                )
            }
            original?.let { app.connections.disconnect(it.id) }
            try {
                app.repository.upsert(profile)
            } catch (e: UnreadableDataException) {
                error = e.message
                return@launch
            }
            onDone()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(if (connectionId == null) "Add connection" else "Edit connection") },
                navigationIcon = { IconButton(onClick = onDone) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
                actions = { TextButton(onClick = ::save, enabled = valid && loaded) { Text("Save") } },
            )
        },
    ) { padding ->
        Column(
            Modifier
                .padding(padding)
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            ErrorBanner(error, onDismiss = { error = null })
            if (!sshOnly) Text("Hypervisor", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
            if (!sshOnly) ExposedDropdownMenuBox(expanded = uriMenu, onExpandedChange = { uriMenu = it }) {
                OutlinedTextField(
                    value = uri,
                    onValueChange = { uri = it },
                    label = { Text("libvirt URI on the host") },
                    supportingText = { Text(uriPresets.firstOrNull { it.first == uri }?.second ?: "Custom URI") },
                    trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(uriMenu) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().menuAnchor(ExposedDropdownMenuAnchorType.PrimaryEditable),
                )
                ExposedDropdownMenu(expanded = uriMenu, onDismissRequest = { uriMenu = false }) {
                    uriPresets.forEach { (value, label) ->
                        DropdownMenuItem(
                            text = { Column { Text(label); Text(value, style = MaterialTheme.typography.bodySmall) } },
                            onClick = { uri = value; uriMenu = false },
                        )
                    }
                }
            }

            Text("SSH", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
            OutlinedTextField(name, { name = it }, label = { Text("Display name (optional)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            Row {
                OutlinedTextField(
                    host, { host = it }, label = { Text("Host") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(12.dp))
                OutlinedTextField(
                    port, { port = it.filter(Char::isDigit).take(5) }, label = { Text("Port") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.width(96.dp),
                )
            }
            OutlinedTextField(username, { username = it }, label = { Text("Username") }, singleLine = true, modifier = Modifier.fillMaxWidth())

            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                SegmentedButton(
                    selected = auth == AuthMethod.PASSWORD,
                    onClick = { auth = AuthMethod.PASSWORD },
                    shape = SegmentedButtonDefaults.itemShape(0, 2),
                    icon = { Icon(Icons.Outlined.Password, null) },
                ) { Text("Password") }
                SegmentedButton(
                    selected = auth == AuthMethod.KEY,
                    onClick = { auth = AuthMethod.KEY },
                    shape = SegmentedButtonDefaults.itemShape(1, 2),
                    icon = { Icon(Icons.Outlined.Key, null) },
                ) { Text("SSH key") }
            }

            val visual = if (showSecret) VisualTransformation.None else PasswordVisualTransformation()
            val eye: @Composable () -> Unit = {
                IconButton(onClick = { showSecret = !showSecret }) {
                    Icon(if (showSecret) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility, "Show")
                }
            }
            if (auth == AuthMethod.PASSWORD) {
                OutlinedTextField(
                    password, { password = it }, label = { Text("Password") }, singleLine = true,
                    supportingText = unreadableHint("password", passwordUnreadable && password.isEmpty()),
                    visualTransformation = visual, trailingIcon = eye,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth(),
                )
                SwitchRow("Remember password", "Encrypted with a hardware-backed key on this device", savePassword) { savePassword = it }
            } else {
                OutlinedTextField(
                    privateKey, { privateKey = it },
                    label = { Text("Private key (OpenSSH / PEM)") },
                    supportingText = unreadableHint("private key", keyUnreadable && privateKey.isEmpty()),
                    // Keep keyboards from learning or syncing the key.
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                    textStyle = MonoStyle,
                    minLines = 4, maxLines = 8,
                    visualTransformation = if (showSecret || privateKey.isEmpty()) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = eye,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { importKey.launch(arrayOf("*/*")) }) {
                        Icon(Icons.Outlined.FileOpen, null); Spacer(Modifier.width(8.dp)); Text("Import")
                    }
                    OutlinedButton(onClick = {
                        scope.launch {
                            val key = withContext(Dispatchers.Default) { SshCrypto.generateEd25519("virt-manager-android") }
                            privateKey = key.privateKeyPem
                            keyImportError = null
                            passphrase = ""
                            passphraseUnreadable = false
                            publicKey = key.publicKeyLine
                        }
                    }) {
                        Icon(Icons.Outlined.AutoAwesome, null); Spacer(Modifier.width(8.dp)); Text("Generate")
                    }
                    if (privateKey.contains("PRIVATE KEY")) {
                        TextButton(onClick = {
                            scope.launch {
                                publicKey = withContext(Dispatchers.Default) {
                                    SshCrypto.publicKeyFor(privateKey, passphrase, "virt-manager-android")
                                } ?: "Could not read the key (wrong passphrase?)"
                            }
                        }) { Text("Public key") }
                    }
                }
                if (keyImportError != null) {
                    Text(keyImportError!!, color = MaterialTheme.colorScheme.error)
                }
                OutlinedTextField(
                    passphrase, { passphrase = it }, label = { Text("Key passphrase (if any)") }, singleLine = true,
                    supportingText = unreadableHint("key passphrase", passphraseUnreadable && passphrase.isEmpty()),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    visualTransformation = visual,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            Text("Options", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
            SwitchRow("Connect automatically", "Open this connection when the app starts", autoConnect) { autoConnect = it }

            // Settings few connections need, folded away to keep the form short.
            val selfId = original?.id.orEmpty()
            val lookup = { id: String -> profiles.firstOrNull { it.id == id } }
            val jump = jumpHostId?.let(lookup)
            val inUse = listOfNotNull(
                jumpHostId?.let { "via " + (jump?.name ?: "a missing jump host") },
                "SSH only".takeIf { sshOnly },
                "sudo".takeIf { sudo && !sshOnly },
                "compression".takeIf { compression },
            )
            ListItem(
                headlineContent = { Text("Advanced") },
                supportingContent = { Text(if (inUse.isEmpty()) "Jump host, SSH only, sudo, compression" else inUse.joinToString(" · ").replaceFirstChar(Char::uppercase)) },
                trailingContent = { Icon(if (advanced) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, null) },
                colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surface),
                modifier = Modifier.fillMaxWidth().clickable { advanced = !advanced },
            )
            androidx.compose.animation.AnimatedVisibility(advanced) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    // Like ProxyJump: reach this host through another saved host.
                    val candidates = profiles.filter { JumpChain.canJumpVia(selfId, it, lookup) }
                    ExposedDropdownMenuBox(expanded = jumpMenu, onExpandedChange = { jumpMenu = it }) {
                        OutlinedTextField(
                            value = jump?.name ?: if (jumpHostId == null) "None (direct connection)" else "Missing",
                            onValueChange = {},
                            readOnly = true,
                            label = { Text("Jump host") },
                            supportingText = { Text("Its own login and host key are used for the first hop; it needs AllowTcpForwarding") },
                            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(jumpMenu) },
                            modifier = Modifier.fillMaxWidth().menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable),
                        )
                        ExposedDropdownMenu(expanded = jumpMenu, onDismissRequest = { jumpMenu = false }) {
                            DropdownMenuItem(text = { Text("None (direct connection)") }, onClick = { jumpHostId = null; jumpMenu = false })
                            candidates.forEach { p ->
                                DropdownMenuItem(
                                    text = { Column { Text(p.name); Text(p.displayUri, style = MaterialTheme.typography.bodySmall) } },
                                    onClick = { jumpHostId = p.id; jumpMenu = false },
                                )
                            }
                        }
                    }
                    SwitchRow("SSH only", "No libvirt on this host, e.g. a jump host for other connections", sshOnly) { sshOnly = it }
                    if (!sshOnly) SwitchRow("Use sudo", "Run virsh through \"sudo -n\" (needs passwordless sudo)", sudo) { sudo = it }
                    SwitchRow("SSH compression", "Faster consoles on slow links, slightly more CPU", compression) { compression = it }
                }
            }
            Spacer(Modifier.height(24.dp))
            Button(onClick = ::save, enabled = valid && loaded, modifier = Modifier.fillMaxWidth()) { Text("Save connection") }
            Spacer(Modifier.height(24.dp))
        }
    }

    publicKey?.let { pub ->
        AlertDialog(
            onDismissRequest = { publicKey = null },
            icon = { Icon(Icons.Outlined.Key, null) },
            title = { Text("Public key") },
            text = {
                Column {
                    // The key may be generated before a user name is typed.
                    val user = if (username.isBlank()) "" else " of $username"
                    Text("Append this line to ~/.ssh/authorized_keys$user on the host:")
                    Spacer(Modifier.height(12.dp))
                    SelectionContainer { Text(pub, style = MonoStyle) }
                }
            },
            confirmButton = {
                Button(onClick = {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("ssh public key", pub))
                    publicKey = null
                }) {
                    Icon(Icons.Outlined.ContentCopy, null); Spacer(Modifier.width(8.dp)); Text("Copy")
                }
            },
            dismissButton = { TextButton(onClick = { publicKey = null }) { Text("Close") } },
        )
    }
}

/** The text below the empty field of a saved credential that can't be decrypted any more, if [shown]. */
private fun unreadableHint(what: String, shown: Boolean): (@Composable () -> Unit)? =
    if (!shown) null else {
        { Text("The saved $what can't be read any more. Enter it again.", color = MaterialTheme.colorScheme.error) }
    }

@Composable
fun SwitchRow(title: String, subtitle: String?, checked: Boolean, onChange: (Boolean) -> Unit) {
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = subtitle?.let { { Text(it) } },
        trailingContent = { Switch(checked = checked, onCheckedChange = null) },
        colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surface),
        // The whole row toggles, not just the switch.
        modifier = Modifier.fillMaxWidth().toggleable(value = checked, role = Role.Switch, onValueChange = onChange),
    )
}
