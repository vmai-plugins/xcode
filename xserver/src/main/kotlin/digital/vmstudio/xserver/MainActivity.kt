package digital.vmstudio.xserver

import android.os.Bundle
import android.os.PowerManager
import android.os.Build
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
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
import kotlinx.coroutines.delay

class MainActivity : ComponentActivity() {
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private fun openSettings(intent: Intent) {
        runCatching { startActivity(intent) }
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                XServerScreen()
            }
        }
    }

    @Composable
    private fun XServerScreen() {
        var health by remember { mutableStateOf(XServerHealthReader.read(this)) }
        var role by remember { mutableStateOf(XServerIdentity.role(this)) }
        var pairingToken by remember { mutableStateOf(XServerIdentity.pairingToken(this)) }
        var showPairingToken by remember { mutableStateOf(false) }
        var listenerActive by remember { mutableStateOf(false) }
        var listenerError by remember { mutableStateOf<String?>(null) }
        var tlsFingerprint by remember { mutableStateOf<String?>(null) }
        var notificationsEnabled by remember { mutableStateOf(false) }
        var batteryUnrestricted by remember { mutableStateOf(false) }
        val runtimePrefs = remember { getSharedPreferences(XServerRuntimeService.PREFS_NAME, MODE_PRIVATE) }

        LaunchedEffect(Unit) {
            while (true) {
                health = XServerHealthReader.read(this@MainActivity)
                listenerActive = runtimePrefs.getBoolean(XServerRuntimeService.KEY_LISTENER_ACTIVE, false)
                listenerError = runtimePrefs.getString(XServerRuntimeService.KEY_LAST_ERROR, null)
                tlsFingerprint = runtimePrefs.getString(XServerRuntimeService.KEY_TLS_FINGERPRINT, null)
                notificationsEnabled = NotificationManagerCompat.from(this@MainActivity).areNotificationsEnabled()
                batteryUnrestricted = getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
                delay(5_000)
            }
        }

        Surface(modifier = Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("X-Server", style = MaterialTheme.typography.headlineMedium)
                Text("Device companion", style = MaterialTheme.typography.titleMedium)
                Text(
                    text = if (listenerActive) "Secure listener active" else "Listener stopped",
                    style = MaterialTheme.typography.titleSmall,
                    color = if (listenerActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                )
                listenerError?.let { Text(it, style = MaterialTheme.typography.bodySmall) }

                Text("Node: ${health.nodeId}", style = MaterialTheme.typography.bodySmall)
                Text("Device: ${health.deviceName}", style = MaterialTheme.typography.bodyMedium)
                Text("Control port: ${XServerControlServer.PORT}", style = MaterialTheme.typography.bodyMedium)
                Text("Battery: ${health.batteryPercent}%${if (health.batteryCharging) " · charging" else ""}", style = MaterialTheme.typography.bodyMedium)
                Text("Memory free: ${health.availableMemoryBytes / 1024 / 1024} MB", style = MaterialTheme.typography.bodyMedium)
                Text("Storage free: ${health.availableStorageBytes / 1024 / 1024 / 1024} GB", style = MaterialTheme.typography.bodyMedium)
                Text("LAN: ${health.lanAddresses.joinToString().ifBlank { "none" }}", style = MaterialTheme.typography.bodySmall)
                tlsFingerprint?.let {
                    Text("TLS certificate pin: $it", style = MaterialTheme.typography.labelSmall)
                }

                OutlinedTextField(
                    value = if (showPairingToken) pairingToken else "••••••••••••••••",
                    onValueChange = {},
                    readOnly = true,
                    label = { Text("Pairing token") },
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Reveal token")
                    Switch(checked = showPairingToken, onCheckedChange = { showPairingToken = it })
                    Button(onClick = {
                        pairingToken = XServerIdentity.rotatePairingToken(this@MainActivity)
                        showPairingToken = true
                    }) {
                        Text("Rotate")
                    }
                }

                Text("Role", style = MaterialTheme.typography.labelLarge)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("HOST", "WORKER", "REPLICA", "EDGE").forEach { option ->
                        FilterChip(
                            selected = role == option,
                            onClick = {
                                role = option
                                XServerIdentity.setRole(this@MainActivity, option)
                            },
                            label = { Text(option) },
                        )
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = {
                        if (Build.VERSION.SDK_INT >= 33 && !notificationsEnabled) {
                            notificationPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                        }
                        try {
                            XServerRuntimeService.start(this@MainActivity)
                        } catch (_: RuntimeException) {
                            runtimePrefs.edit().putString(
                                XServerRuntimeService.KEY_LAST_ERROR,
                                "Could not start runtime. Check app permissions and try again.",
                            ).apply()
                        }
                    }) {
                        Text("Start runtime")
                    }
                    Button(onClick = { XServerRuntimeService.stop(this@MainActivity) }) {
                        Text("Stop runtime")
                    }
                }

                Text("Background access", style = MaterialTheme.typography.titleMedium)
                Text(if (notificationsEnabled) "Runtime notifications enabled" else "Runtime notifications disabled")
                if (!notificationsEnabled) Button(onClick = {
                    openSettings(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
                }) { Text("Enable notifications") }
                Text(if (batteryUnrestricted) "Battery optimization exemption enabled" else "Battery optimization enabled")
                Button(onClick = {
                    openSettings(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                }) { Text("App battery and background settings") }
                Text("On Realme, allow background activity and auto-launch in App battery management. Keep Tailscale connected for access from MSI.",
                    style = MaterialTheme.typography.bodySmall)
                Text("Pairing token is revoked when rotated. Share it only with a trusted X-Codes device.", style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}
