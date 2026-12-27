package digital.vmstudio.code.core.ai.sync

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent

/** Periodic background worker that pulls and backs up account-scoped chat history. */
class ChatHistorySyncWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val entryPoint = EntryPointAccessors.fromApplication(
            applicationContext,
            ChatSyncWorkerEntryPoint::class.java,
        )
        runCatching { entryPoint.chatHistorySyncService().runPeriodicSync() }
        return Result.success()
    }
}

@EntryPoint
@InstallIn(SingletonComponent::class)
interface ChatSyncWorkerEntryPoint {
    fun chatHistorySyncService(): ChatHistorySyncService
}
