package digital.vmstudio.code

import android.app.Application
import dagger.hilt.android.HiltAndroidApp
import digital.vmstudio.code.core.common.dispatcher.ApplicationScope
import digital.vmstudio.code.core.common.net.NetworkMonitor
import digital.vmstudio.code.core.common.log.DiagnosticsLogSink
import digital.vmstudio.code.core.common.log.LogCategory
import digital.vmstudio.code.core.common.log.LogLevel
import digital.vmstudio.code.core.common.log.LogcatSink
import digital.vmstudio.code.core.common.log.VmLog
import digital.vmstudio.code.core.common.preferences.UserPreferencesRepository
import digital.vmstudio.code.core.common.result.onFailure
import digital.vmstudio.code.core.database.StartupReconciler
import digital.vmstudio.code.core.ai.omniroute.OmniRouteModelCatalog
import digital.vmstudio.code.core.update.UpdateManager
import digital.vmstudio.code.crash.CrashReporter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltAndroidApp
class VmApplication : Application() {

    @Inject lateinit var diagnosticsLogSink: DiagnosticsLogSink

    // Lazy: building them pulled Room, OkHttp and TLS setup onto the main thread
    // before the first frame.
    @Inject lateinit var startupReconciler: dagger.Lazy<StartupReconciler>

    @Inject lateinit var updateManager: dagger.Lazy<UpdateManager>

    @Inject lateinit var conversations: dagger.Lazy<digital.vmstudio.code.core.ai.repository.AgentConversationRepository>

    @Inject lateinit var modelCatalog: dagger.Lazy<OmniRouteModelCatalog>

    @Inject lateinit var preferencesRepository: dagger.Lazy<UserPreferencesRepository>

    @Inject lateinit var chatHistorySyncService: dagger.Lazy<digital.vmstudio.code.core.ai.sync.ChatHistorySyncService>

    @Inject lateinit var networkMonitor: dagger.Lazy<NetworkMonitor>

    @Inject @ApplicationScope lateinit var applicationScope: CoroutineScope

    override fun onCreate() {
        super.onCreate()
        installLogging()
        CrashReporter.install(this, BuildConfig.VERSION_NAME) { diagnosticsLogSink.exportAsText() }
        applicationScope.launch { preferencesRepository.get().migrateLegacyAiDefaults() }
        reconcileInterruptedWork()
        wireCloudChatSync()
        checkForUpdateLater()
        startBackgroundModelSync()
    }

    /** Wires automatic two-way cloud chat synchronization (X-Brain + Google Drive) off the main startup path. */
    private fun wireCloudChatSync() {
        applicationScope.launch {
            try {
                val cloudSync = chatHistorySyncService.get()
                cloudSync.startAutoSyncObserver()
                (conversations.get() as? digital.vmstudio.code.core.ai.repository.DefaultAgentConversationRepository)?.cloudSyncHook = { id, change ->
                    if (change == digital.vmstudio.code.core.ai.repository.ChatChange.DELETE) {
                        cloudSync.recordTombstone(id)
                    }
                    cloudSync.scheduleAutoBackup()
                }
                // Flush a pending debounced backup the moment the app backgrounds,
                // so closing the app right after a reply never loses the backup.
                // LifecycleRegistry.addObserver must be called on the main thread;
                // applicationScope runs on Dispatchers.Default, so hop explicitly.
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main.immediate) {
                    androidx.lifecycle.ProcessLifecycleOwner.get().lifecycle.addObserver(
                        object : androidx.lifecycle.DefaultLifecycleObserver {
                            override fun onStart(owner: androidx.lifecycle.LifecycleOwner) {
                                cloudSync.onAppForeground()
                            }

                            override fun onStop(owner: androidx.lifecycle.LifecycleOwner) {
                                cloudSync.flushPendingBackup()
                            }
                        },
                    )
                }
            } catch (c: kotlinx.coroutines.CancellationException) {
                throw c
            } catch (t: Throwable) {
                // Chat sync must never take the app down at startup.
                VmLog.w(LogCategory.AI, "VmApplication", "Cloud chat sync wiring failed: ${t.message}")
            }
        }
    }

    /** Off the startup path, and at most once a day rather than on every launch. */
    private fun checkForUpdateLater() {
        applicationScope.launch {
            val prefs = getSharedPreferences(UPDATE_PREFS, MODE_PRIVATE)
            val now = System.currentTimeMillis()
            if (now - prefs.getLong(KEY_LAST_UPDATE_CHECK, 0L) < UPDATE_CHECK_INTERVAL_MILLIS) return@launch
            prefs.edit().putLong(KEY_LAST_UPDATE_CHECK, now).apply()
            updateManager.get().checkForUpdate()
        }
    }

    /**
     * Proactively refreshes the LLM model catalog in the background.
     * 
     * Instead of requiring explicit user action or waiting until the chat screen 
     * opens, this coroutine periodically syncs the model list so the gateway 
     * always has the freshest available models for auto-detection and routing.
     */
    private fun startBackgroundModelSync() {
        applicationScope.launch {
            // Wait a bit after app startup to avoid competing with initial loads
            delay(30_000)
            while (isActive) {
                if (networkMonitor.get().isOnlineNow() != false) {
                    modelCatalog.get().syncIfStale()
                }
                // Check again every 15 minutes
                delay(15 * 60 * 1000)
            }
        }
    }

    private fun installLogging() {
        VmLog.configure(if (BuildConfig.DEBUG) LogLevel.DEBUG else LogLevel.INFO)
        // The in-memory diagnostics buffer is always installed so a user can export
        // a report from a release build; logcat output is debug-only.
        VmLog.addSink(diagnosticsLogSink)
        if (BuildConfig.DEBUG) VmLog.addSink(LogcatSink())
        VmLog.i(LogCategory.UI, TAG, "X-codes ${BuildConfig.VERSION_NAME} starting")
    }

    /**
     * Nothing in-flight survives process death, so rows left in a running state are
     * reconciled at startup and the UI never shows work that cannot still be
     * happening. Runs off the main thread; launch is not awaited because nothing on
     * the first frame depends on it.
     */
    private fun reconcileInterruptedWork() {
        applicationScope.launch {
            startupReconciler.get().reconcile().onFailure { error ->
                VmLog.e(LogCategory.DATABASE, TAG, "Startup reconciliation failed: ${error.summary}")
            }
        }
    }

    private companion object {
        const val TAG = "VmApplication"
        const val UPDATE_PREFS = "update_check"
        const val KEY_LAST_UPDATE_CHECK = "last_check_at"
        const val UPDATE_CHECK_INTERVAL_MILLIS = 24L * 60 * 60 * 1000
    }
}

