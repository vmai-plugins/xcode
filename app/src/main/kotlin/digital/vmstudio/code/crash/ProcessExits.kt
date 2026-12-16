package digital.vmstudio.code.crash

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import digital.vmstudio.code.core.common.log.LogCategory
import digital.vmstudio.code.core.common.log.VmLog
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** OS history can include earlier builds. Never collect trace streams or free-form descriptions. */
internal fun recordPreviousExits(context: Context) {
    if (Build.VERSION.SDK_INT < 30) return
    try {
        val manager = context.getSystemService(ActivityManager::class.java) ?: return
        val date = SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US)
        manager.getHistoricalProcessExitReasons(context.packageName, 0, 12)
            .filter { it.processName == context.applicationInfo.processName }
            .take(3)
            .forEach { exit ->
                val reason = when (exit.reason) {
                    ApplicationExitInfo.REASON_CRASH -> "Java/Kotlin crash"
                    ApplicationExitInfo.REASON_CRASH_NATIVE -> "native crash"
                    ApplicationExitInfo.REASON_ANR -> "app unresponsive (ANR)"
                    ApplicationExitInfo.REASON_LOW_MEMORY -> "low memory"
                    ApplicationExitInfo.REASON_USER_REQUESTED -> "user requested"
                    ApplicationExitInfo.REASON_SIGNALED -> "signal"
                    ApplicationExitInfo.REASON_EXIT_SELF -> "self exit"
                    else -> "other"
                }
                VmLog.i(LogCategory.UI, "ProcessHistory",
                    "Previous exit at ${date.format(Date(exit.timestamp))} · $reason " +
                        "(reason=${exit.reason}, status=${exit.status}, last PSS=${exit.pss} KB)")
            }
    } catch (_: RuntimeException) {
        VmLog.i(LogCategory.UI, "ProcessHistory", "Android exit history unavailable")
    }
}
