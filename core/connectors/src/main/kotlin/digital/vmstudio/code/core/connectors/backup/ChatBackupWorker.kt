package digital.vmstudio.code.core.connectors.backup

import android.content.Context
import androidx.work.*
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException

@EntryPoint
@InstallIn(SingletonComponent::class)
interface ChatBackupEntryPoint {
    fun chatBackup(): ChatBackupService
}

/** Uses WorkManager's default factory and the application Hilt entry point. */
class ChatBackupWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        return try {
            val service = EntryPointAccessors.fromApplication(applicationContext, ChatBackupEntryPoint::class.java).chatBackup()
            val response = service.backup()
            if (response is digital.vmstudio.code.core.common.result.VmResult.Success) Result.success()
            else if (runAttemptCount < 5) Result.retry() else Result.failure()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            if (runAttemptCount < 5) Result.retry() else Result.failure()
        }
    }

    companion object {
        private val constraints get() = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

        fun enqueue(context: Context, immediately: Boolean = false) {
            val request = OneTimeWorkRequestBuilder<ChatBackupWorker>()
                .setConstraints(constraints)
                .setInitialDelay(if (immediately) 0 else 15, TimeUnit.SECONDS)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                "chat-drive-backup", ExistingWorkPolicy.APPEND_OR_REPLACE, request,
            )
        }

        fun periodic(context: Context) {
            val request = PeriodicWorkRequestBuilder<ChatBackupWorker>(30, TimeUnit.MINUTES)
                .setConstraints(constraints).build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                "chat-drive-backup-periodic", ExistingPeriodicWorkPolicy.KEEP, request,
            )
        }
    }
}
