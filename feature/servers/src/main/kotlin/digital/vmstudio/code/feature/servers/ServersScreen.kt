package digital.vmstudio.code.feature.servers

import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Laptop
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.Radar
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import digital.vmstudio.code.core.network.radar.DiscoveredHost
import digital.vmstudio.code.core.network.radar.DiscoveredPort
import digital.vmstudio.code.core.network.radar.ServiceCategory
import digital.vmstudio.code.core.ssh.model.Server
import digital.vmstudio.code.core.ui.component.VmCard
import digital.vmstudio.code.core.ui.component.VmDialog
import digital.vmstudio.code.core.ui.component.VmEmptyState
import digital.vmstudio.code.core.ui.component.VmErrorPanel
import digital.vmstudio.code.core.ui.component.VmSectionHeader
import digital.vmstudio.code.core.ui.theme.VmTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.Socket

@Composable
fun ServersScreen(
    onAddServer: () -> Unit,
    onOpenServer: (String) -> Unit,
    onEditServer: (String) -> Unit,
    modifier: Modifier = Modifier,
    viewModel: ServersViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()

    ServersContent(
        state = state,
        onAddServer = onAddServer,
        onOpenServer = onOpenServer,
        onEditServer = onEditServer,
        onDeleteServer = viewModel::deleteServer,
        onDismissError = viewModel::dismissError,
        onStartRadarScan = viewModel::startRadarScan,
        onStopRadarScan = viewModel::stopRadarScan,
        onQuickAddServer = viewModel::quickAddServer,
        onGetConnectCode = viewModel::getConnectCode,
        onRefreshPhoneVpsStatus = viewModel::refreshPhoneVpsStatus,
        modifier = modifier,
    )
}

internal data class QuickConnectTarget(
    val name: String,
    val host: String,
    val port: Int,
    val username: String,
    val preferredShell: String = "",
    val defaultDirectory: String = "",
)

@Composable
internal fun ServersContent(
    state: ServersUiState,
    onAddServer: () -> Unit,
    onOpenServer: (String) -> Unit,
    onEditServer: (String) -> Unit,
    onDeleteServer: (String) -> Unit,
    onDismissError: () -> Unit,
    onStartRadarScan: () -> Unit,
    onStopRadarScan: () -> Unit,
    onQuickAddServer: (String, String, Int, String, String, String, String, (String) -> Unit) -> Unit,
    onGetConnectCode: (DiscoveredHost, DiscoveredPort) -> String,
    onRefreshPhoneVpsStatus: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val spacing = VmTheme.spacing
    var pendingDeletion by remember { mutableStateOf<Server?>(null) }
    var showRadarDialog by remember { mutableStateOf(false) }
    var quickConnectTarget by remember { mutableStateOf<QuickConnectTarget?>(null) }
    val context = LocalContext.current
    val termuxInstalled = remember { digital.vmstudio.code.core.common.format.PhoneVpsConfig.isTermuxInstalled(context) }
    val detectedTermuxUsername = remember { digital.vmstudio.code.core.common.format.PhoneVpsConfig.detectTermuxUsername(context) }
    val localIpv4Addresses = remember { digital.vmstudio.code.core.common.format.PhoneVpsConfig.localIpv4Addresses(context) }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        floatingActionButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ExtendedFloatingActionButton(
                    onClick = {
                        showRadarDialog = true
                        onStartRadarScan()
                    },
                    icon = { Icon(Icons.Default.Radar, contentDescription = null, tint = Color(0xFF38BDF8)) },
                    text = { Text("Dev Radar") },
                    containerColor = MaterialTheme.colorScheme.surfaceVariant,
                )
                ExtendedFloatingActionButton(
                    onClick = onAddServer,
                    icon = { Icon(Icons.Default.Add, contentDescription = null) },
                    text = { Text("Add") },
                )
            }
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(
                start = spacing.screenHorizontal,
                end = spacing.screenHorizontal,
                top = spacing.sm,
                bottom = spacing.xxxl + spacing.xl,
            ),
            verticalArrangement = Arrangement.spacedBy(spacing.sm),
        ) {
            // Phone VPS (Termux OpenSSH :8022) Quick Setup & Live Status Card
            item(key = "phone_vps_banner") {
                PhoneVpsBanner(
                    isListening = state.isPhoneVpsListening,
                    termuxInstalled = termuxInstalled,
                    detectedUsername = detectedTermuxUsername,
                    onOpenTermux = {
                        val launch = context.packageManager.getLaunchIntentForPackage(
                            digital.vmstudio.code.core.common.format.PhoneVpsConfig.TERMUX_PACKAGE,
                        )
                        if (launch != null) {
                            context.startActivity(launch)
                        } else {
                            context.startActivity(
                                Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://f-droid.org/packages/com.termux/")),
                            )
                        }
                    },
                    onRefreshStatus = onRefreshPhoneVpsStatus,
                    onConnectPhoneVps = {
                        val existing = state.servers.firstOrNull {
                            digital.vmstudio.code.core.common.format.PhoneVpsConfig.isPhoneVpsHost(it.host) &&
                                it.port == digital.vmstudio.code.core.common.format.PhoneVpsConfig.PORT
                        }
                        if (existing != null) {
                            onOpenServer(existing.id)
                        } else {
                            val cfg = digital.vmstudio.code.core.common.format.PhoneVpsConfig
                            quickConnectTarget = QuickConnectTarget(
                                name = cfg.DEFAULT_NAME,
                                host = cfg.HOST,
                                port = cfg.PORT,
                                username = detectedTermuxUsername ?: "",
                                preferredShell = cfg.DEFAULT_SHELL,
                                defaultDirectory = cfg.DEFAULT_HOME,
                            )
                        }
                    },
                    onOpenRadar = {
                        showRadarDialog = true
                        onStartRadarScan()
                    },
                )
            }

            state.error?.let { error ->
                item(key = "error") {
                    VmErrorPanel(
                        error = error,
                        actions = listOf(
                            digital.vmstudio.code.core.ui.component.VmErrorAction(
                                label = "Dismiss",
                                onClick = onDismissError,
                            ),
                        ),
                    )
                }
            }

            if (state.isEmpty) {
                item(key = "empty") {
                    VmEmptyState(
                        icon = Icons.Default.Dns,
                        title = "No servers configured yet",
                        description = "Connect your Phone VPS (Termux :8022) above, scan your network with Dev Radar, or add a remote Linux/Windows server.",
                        actionLabel = "Add server",
                        onAction = onAddServer,
                    )
                }
            } else {
                state.grouped.forEach { (group, servers) ->
                    if (state.groups.isNotEmpty()) {
                        item(key = "group-${group?.id ?: "ungrouped"}") {
                            VmSectionHeader(title = group?.name ?: "Ungrouped")
                        }
                    }
                    items(servers, key = { it.id }) { server ->
                        ServerCard(
                            server = server,
                            onClick = { onOpenServer(server.id) },
                            onEdit = { onEditServer(server.id) },
                            onDelete = { pendingDeletion = server },
                        )
                    }
                }
            }
        }
    }

    if (showRadarDialog) {
        RadarScanDialog(
            isScanning = state.isScanningRadar,
            discoveredHosts = state.discoveredHosts,
            onDismiss = {
                showRadarDialog = false
                onStopRadarScan()
            },
            onRescan = onStartRadarScan,
            onQuickAdd = { host, port ->
                val existing = state.servers.firstOrNull { it.host == host.ip }
                if (existing != null) {
                    showRadarDialog = false
                    onOpenServer(existing.id)
                } else {
                    showRadarDialog = false
                    quickConnectTarget = QuickConnectTarget(
                        name = host.hostname ?: "Node ${host.ip}",
                        host = host.ip,
                        port = port.port,
                        username = if (host.ip in localIpv4Addresses) detectedTermuxUsername ?: "" else "tripc",
                    )
                }
            },
            onGetConnectCode = onGetConnectCode
        )
    }

    quickConnectTarget?.let { target ->
        QuickConnectPasswordDialog(
            target = target,
            detectedUsername = detectedTermuxUsername,
            onDismiss = { quickConnectTarget = null },
            onConnect = { username, password ->
                onQuickAddServer(
                    target.name,
                    target.host,
                    target.port,
                    username,
                    password,
                    target.preferredShell,
                    target.defaultDirectory,
                ) { serverId ->
                    quickConnectTarget = null
                    onOpenServer(serverId)
                }
            },
            onOpenManual = {
                quickConnectTarget = null
                onAddServer()
            },
        )
    }

    pendingDeletion?.let { server ->
        VmDialog(
            title = "Delete ${server.name}?",
            onDismiss = { pendingDeletion = null },
            confirmLabel = "Delete",
            onConfirm = {
                onDeleteServer(server.id)
                pendingDeletion = null
            },
            destructive = true,
        ) {
            Text(
                text = "This removes the server and its stored credentials from this device. " +
                    "Nothing on the server itself is changed.",
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

@Composable
private fun PhoneVpsBanner(
    isListening: Boolean,
    termuxInstalled: Boolean = true,
    detectedUsername: String? = null,
    onOpenTermux: () -> Unit = {},
    onRefreshStatus: () -> Unit,
    onConnectPhoneVps: () -> Unit,
    onOpenRadar: () -> Unit,
) {
    val context = LocalContext.current
    @Suppress("DEPRECATION")
    val clipboard = LocalClipboardManager.current
    val setupCommand = digital.vmstudio.code.core.common.format.PhoneVpsConfig.SETUP_COMMAND

    VmCard {
        Column(
            modifier = Modifier.fillMaxWidth().padding(4.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .clip(CircleShape)
                            .background(if (isListening) Color(0xFF22C55E) else Color(0xFFF59E0B)),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "Phone VPS (Termux :8022)",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = when {
                            isListening -> "Listening"
                            !termuxInstalled -> "Termux not found"
                            else -> "sshd not running"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = if (isListening) Color(0xFF22C55E) else Color(0xFFF59E0B),
                        fontWeight = FontWeight.SemiBold,
                    )
                    IconButton(onClick = onRefreshStatus, modifier = Modifier.size(28.dp)) {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = "Refresh Phone VPS status",
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }

            Text(
                text = "Run Linux, Node.js, Python, Git & AI bash commands right on this Android phone via Termux OpenSSH (127.0.0.1:8022).",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (detectedUsername != null) {
                Text(
                    text = "Detected Termux user: $detectedUsername ✓",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.SemiBold,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilledTonalButton(
                    onClick = {
                        clipboard.setText(AnnotatedString(setupCommand))
                        Toast.makeText(context, "Termux setup command copied — paste in Termux", Toast.LENGTH_LONG).show()
                    },
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(8.dp),
                ) {
                    Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Copy Setup", fontSize = 12.sp, maxLines = 1)
                }

                Button(
                    onClick = if (isListening) onConnectPhoneVps else onOpenTermux,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(8.dp),
                ) {
                    Icon(Icons.Default.PhoneAndroid, contentDescription = null, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = when {
                            !termuxInstalled -> "Get Termux"
                            isListening -> "Connect Phone"
                            else -> "Open Termux"
                        },
                        fontSize = 12.sp,
                        maxLines = 1,
                    )
                }
            }

            TextButton(
                onClick = onOpenRadar,
                modifier = Modifier.align(Alignment.End),
            ) {
                Icon(Icons.Default.Radar, contentDescription = null, modifier = Modifier.size(15.dp))
                Spacer(Modifier.width(4.dp))
                Text("Scan LAN / Tailscale (Dev Radar)", fontSize = 12.sp)
            }
        }
    }
}

@Composable
private fun RadarScanDialog(
    isScanning: Boolean,
    discoveredHosts: List<DiscoveredHost>,
    onDismiss: () -> Unit,
    onRescan: () -> Unit,
    onQuickAdd: (DiscoveredHost, DiscoveredPort) -> Unit,
    onGetConnectCode: (DiscoveredHost, DiscoveredPort) -> String
) {
    @Suppress("DEPRECATION")
    val clipboardManager = LocalClipboardManager.current
    val context = LocalContext.current

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp)
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Default.Radar,
                            contentDescription = null,
                            tint = Color(0xFF38BDF8),
                            modifier = Modifier.size(24.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = "Dev Radar Scanner",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                    }

                    if (isScanning) {
                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                    } else {
                        IconButton(onClick = onRescan) {
                            Icon(Icons.Default.Refresh, contentDescription = "Rescan")
                        }
                    }
                }

                Text(
                    text = if (isScanning) "Scanning local Wi-Fi & Tailscale for SSH, Ollama, ADB, and dev servers..."
                           else "Scan complete. Found ${discoveredHosts.size} active devices on your network:",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                if (discoveredHosts.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(140.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = if (isScanning) "Probing ports..." else "No active services found on subnet.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(280.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(discoveredHosts, key = { it.ip }) { host ->
                            DiscoveredHostCard(
                                host = host,
                                onQuickAdd = onQuickAdd,
                                onCopyCode = { port ->
                                    val code = onGetConnectCode(host, port)
                                    clipboardManager.setText(AnnotatedString(code))
                                    Toast.makeText(context, "Copied connection code for ${host.ip}:${port.port}", Toast.LENGTH_SHORT).show()
                                }
                            )
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    OutlinedButton(onClick = onDismiss) {
                        Text("Close")
                    }
                }
            }
        }
    }
}

@Composable
private fun DiscoveredHostCard(
    host: DiscoveredHost,
    onQuickAdd: (DiscoveredHost, DiscoveredPort) -> Unit,
    onCopyCode: (DiscoveredPort) -> Unit
) {
    VmCard {
        Column(
            modifier = Modifier.fillMaxWidth().padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = host.hostname ?: "Host ${host.ip}",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = host.ip,
                    style = VmTheme.code.mono,
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.primary
                )
            }

            host.openPorts.forEach { port ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(Color(0xFF22C55E))
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = "${port.port} • ${port.serviceName}",
                            style = MaterialTheme.typography.bodySmall,
                            fontSize = 12.sp
                        )
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = "Code",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier
                                .clickable { onCopyCode(port) }
                                .padding(4.dp)
                        )

                        if (port.category == ServiceCategory.SSH) {
                            Text(
                                text = "Pair",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = Color(0xFF22C55E),
                                modifier = Modifier
                                    .clickable { onQuickAdd(host, port) }
                                    .padding(4.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ServerCard(
    server: Server,
    onClick: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    val spacing = VmTheme.spacing
    var menuExpanded by remember { mutableStateOf(false) }

    VmCard(onClick = onClick) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(spacing.xs),
            ) {
                Text(
                    text = server.name,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = if (server.isProduction) {
                        "${server.displayTarget} • Production"
                    } else {
                        server.displayTarget
                    },
                    style = VmTheme.code.mono,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Column(horizontalAlignment = Alignment.End) {
                IconButton(onClick = { menuExpanded = true }) {
                    Icon(
                        imageVector = Icons.Default.MoreVert,
                        contentDescription = "Actions for ${server.name}",
                    )
                }
                DropdownMenu(
                    expanded = menuExpanded,
                    onDismissRequest = { menuExpanded = false },
                ) {
                    DropdownMenuItem(
                        text = { Text("Edit") },
                        onClick = {
                            menuExpanded = false
                            onEdit()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("Delete") },
                        onClick = {
                            menuExpanded = false
                            onDelete()
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun QuickConnectPasswordDialog(
    target: QuickConnectTarget,
    detectedUsername: String? = null,
    onDismiss: () -> Unit,
    onConnect: (username: String, password: String) -> Unit,
    onOpenManual: () -> Unit,
) {
    var username by remember(target) { mutableStateOf(target.username) }
    var password by remember { mutableStateOf("") }
    val isLocalTermux = digital.vmstudio.code.core.common.format.PhoneVpsConfig.isPhoneVpsHost(target.host)
    var sshdRunning by remember(target) { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(target) {
        if (isLocalTermux) {
            sshdRunning = withContext(Dispatchers.IO) {
                runCatching {
                    Socket().use { socket ->
                        socket.connect(InetSocketAddress(target.host, target.port), 600)
                    }
                    true
                }.getOrDefault(false)
            }
        }
    }

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp),
        ) {
            Column(
                modifier = Modifier.padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(36.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.primaryContainer),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Default.Security,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = target.name,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = "${username.ifBlank { "user" }}@${target.host}:${target.port}",
                            style = VmTheme.code.mono,
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }

                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                ) {
                    Text(
                        text = when {
                            isLocalTermux && detectedUsername != null ->
                                "Username auto-detected from Termux: $detectedUsername ✓ — just enter the password and tap Connect."
                            target.host == "127.0.0.1" ->
                                "Enter the Termux username printed by `whoami` (e.g. u0_a291) and the password you set with `passwd`."
                            else -> "Enter SSH credentials to connect securely."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(10.dp),
                    )
                }

                if (isLocalTermux) {
                    Text(
                        text = when (sshdRunning) {
                            true -> "● sshd is running (8022 listening)"
                            false -> "● sshd is not running — open Termux, run `sshd`, then connect"
                            null -> "● Checking sshd…"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = if (sshdRunning == true) Color(0xFF22C55E) else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                OutlinedTextField(
                    value = username,
                    onValueChange = { username = it.trim() },
                    label = { Text("SSH Username") },
                    placeholder = { Text(if (target.host == "127.0.0.1") "e.g. u0_a291 (from whoami)" else "e.g. root") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                    modifier = Modifier.fillMaxWidth(),
                )

                digital.vmstudio.code.core.ui.component.VmSecretField(
                    value = password,
                    onValueChange = { password = it },
                    label = "Password",
                    placeholder = "SSH / Termux password",
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Password,
                        imeAction = ImeAction.Done,
                    ),
                )

                Button(
                    onClick = { onConnect(username, password) },
                    enabled = username.isNotBlank() && password.isNotBlank(),
                    modifier = Modifier.fillMaxWidth().height(52.dp),
                ) {
                    Text("Connect", fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onClick = onOpenManual) {
                        Text("Manual Setup", fontSize = 12.sp)
                    }
                    TextButton(onClick = onDismiss) {
                        Text("Cancel")
                    }
                }
            }
        }
    }
}
