package digital.vmstudio.code.background

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext

/** Starts a watcher without triggering a permission dialog during navigation. */
@Composable
fun rememberAgentRunWatchStarter(): (serverId: String) -> Unit {
    val context = LocalContext.current.applicationContext
    return remember(context) { { serverId: String -> AgentRunService.start(context, serverId) } }
}
