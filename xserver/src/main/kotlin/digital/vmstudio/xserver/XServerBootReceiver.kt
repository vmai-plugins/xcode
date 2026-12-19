package digital.vmstudio.xserver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class XServerBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return

        val prefs = context.getSharedPreferences(XServerRuntimeService.PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.getBoolean(XServerRuntimeService.KEY_RUNTIME_ENABLED, false)) {
            try {
                XServerRuntimeService.start(context)
            } catch (_: IllegalStateException) {
                prefs.edit().putBoolean(XServerRuntimeService.KEY_LISTENER_ACTIVE, false)
                    .putString(XServerRuntimeService.KEY_LAST_ERROR, "Open X-Server to restart the runtime after boot.")
                    .apply()
            } catch (_: SecurityException) {
                prefs.edit().putBoolean(XServerRuntimeService.KEY_LISTENER_ACTIVE, false)
                    .putString(XServerRuntimeService.KEY_LAST_ERROR, "Open X-Server and check runtime permissions.")
                    .apply()
            }
        }
    }
}
