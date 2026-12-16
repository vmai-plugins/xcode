package digital.vmstudio.xserver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class XServerBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED && intent?.action != Intent.ACTION_LOCKED_BOOT_COMPLETED) return

        val prefs = context.getSharedPreferences(XServerRuntimeService.PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.getBoolean(XServerRuntimeService.KEY_RUNTIME_ENABLED, false)) {
            XServerRuntimeService.start(context)
        }
    }
}
