package digital.vmstudio.code.background

import android.Manifest
import android.app.NotificationManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import digital.vmstudio.code.ui.VmAppViewModel

@Composable
internal fun HubTaskReminderControl(viewModel: VmAppViewModel = hiltViewModel()) {
    val context = LocalContext.current
    val preferences by viewModel.preferences.collectAsStateWithLifecycle()
    val signedIn = preferences.hubUserTokenCredentialId != null
    var scheduled by remember { mutableStateOf(HubTaskReminderJob.isScheduled(context)) }
    var error by remember { mutableStateOf<String?>(null) }
    val schedule = {
        scheduled = HubTaskReminderJob.setScheduled(context, true)
        error = if (scheduled) null else "Android couldn't schedule the reminder. Try again."
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted && signedIn) schedule()
        else if (!granted) error = "Allow X-Codes notifications in Android settings to receive reminders."
    }
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text("Daily due-task reminders", style = MaterialTheme.typography.titleSmall)
            Text(
                error ?: if (signedIn) "Check Project Hub daily and alert me when tasks are due."
                else "Sign in to Project Hub to enable reminders.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(
            checked = scheduled,
            enabled = signedIn || scheduled,
            modifier = Modifier.semantics { contentDescription = "Daily due-task reminders" },
            onCheckedChange = { enabled ->
                error = null
                val notificationsEnabled = context.getSystemService(NotificationManager::class.java)?.areNotificationsEnabled() == true
                when {
                    !enabled -> {
                        HubTaskReminderJob.setScheduled(context, false)
                        scheduled = false
                    }
                    notificationsEnabled -> schedule()
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                    else -> error = "Allow X-Codes notifications in Android settings to receive reminders."
                }
            },
        )
    }
}
