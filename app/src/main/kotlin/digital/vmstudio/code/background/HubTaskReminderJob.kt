package digital.vmstudio.code.background

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import dagger.hilt.android.AndroidEntryPoint
import digital.vmstudio.code.MainActivity
import digital.vmstudio.code.R
import digital.vmstudio.code.core.common.preferences.UserPreferencesRepository
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.project.VmProjectHubClient
import java.time.LocalDate
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

@AndroidEntryPoint
class HubTaskReminderJob : JobService() {
    @Inject lateinit var hub: VmProjectHubClient
    @Inject lateinit var preferences: UserPreferencesRepository
    private var running: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        running = CoroutineScope(Dispatchers.Main).launch {
            try {
                if (notifications?.areNotificationsEnabled() != true) return@launch
                val credential = preferences.preferences.first().hubUserTokenCredentialId
                if (credential == null) {
                    notifications?.cancel(JOB_ID)
                    return@launch
                }
                val result = hub.fetchTasks(cachedProjects = emptyList())
                ensureActive()
                if (result is VmResult.Success && preferences.preferences.first().hubUserTokenCredentialId == credential) {
                    val today = LocalDate.now()
                    val dueCount = result.value.count { it.isDue(today) }
                    if (dueCount == 0) notifications?.cancel(JOB_ID) else notifyDueTasks(dueCount)
                }
            } finally {
                if (isActive) jobFinished(params, false)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        running?.cancel()
        return true
    }

    override fun onDestroy() {
        running?.cancel()
        super.onDestroy()
    }

    private val notifications get() = getSystemService(NotificationManager::class.java)

    private fun notifyDueTasks(count: Int) {
        val notifications = notifications ?: return
        if (!notifications.areNotificationsEnabled()) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        notifications.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Project Hub reminders", NotificationManager.IMPORTANCE_DEFAULT),
        )
        val openApp = PendingIntent.getActivity(
            this, JOB_ID, Intent(this, MainActivity::class.java).putExtra(OPEN_HUB_TASKS, true),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        notifications.notify(JOB_ID, NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_agent)
            .setContentTitle(if (count == 1) "1 Project Hub task is due" else "$count Project Hub tasks are due")
            .setContentText("Review due tasks in Project Hub.")
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setContentIntent(openApp)
            .setOnlyAlertOnce(true)
            .setAutoCancel(true)
            .build())
    }

    companion object {
        internal const val OPEN_HUB_TASKS = "digital.vmstudio.code.extra.OPEN_HUB_TASKS"
        private const val JOB_ID = 8204
        private const val CHANNEL_ID = "hub_task_reminders"

        fun isScheduled(context: Context): Boolean =
            context.getSystemService(JobScheduler::class.java)?.getPendingJob(JOB_ID) != null

        fun setScheduled(context: Context, enabled: Boolean): Boolean {
            val scheduler = context.getSystemService(JobScheduler::class.java) ?: return false
            if (!enabled) {
                scheduler.cancel(JOB_ID)
                context.getSystemService(NotificationManager::class.java)?.cancel(JOB_ID)
                return true
            }
            val job = JobInfo.Builder(JOB_ID, ComponentName(context, HubTaskReminderJob::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPeriodic(TimeUnit.DAYS.toMillis(1))
                .setPersisted(true)
                .build()
            return scheduler.schedule(job) == JobScheduler.RESULT_SUCCESS
        }
    }
}
