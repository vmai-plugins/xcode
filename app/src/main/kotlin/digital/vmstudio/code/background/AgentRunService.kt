package digital.vmstudio.code.background

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.ServiceCompat
import dagger.hilt.android.AndroidEntryPoint
import digital.vmstudio.code.core.ai.background.AgentRunWatcher
import digital.vmstudio.code.core.ai.background.BackgroundRun
import digital.vmstudio.code.core.common.log.LogCategory
import digital.vmstudio.code.core.common.log.VmLog
import digital.vmstudio.code.core.connectors.whatsapp.WhatsAppNotifier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Watches detached agent runs while any are in flight, and notifies when they end.
 *
 * A foreground service rather than `WorkManager`: periodic work is floored at fifteen
 * minutes, and an agent task that finishes in three would be announced twelve minutes
 * late — late enough that the notification stops being the reason to use the feature.
 * The trade is that Android requires a visible ongoing notice, which is honest anyway,
 * since something really is running on the user's behalf.
 *
 * It stops itself as soon as nothing is running, so it never outlives the work.
 */
@AndroidEntryPoint
class AgentRunService : Service() {

    @Inject lateinit var watcher: AgentRunWatcher

    @Inject lateinit var notifications: AgentRunNotifications

    /**
     * Mirrors the local notification onto WhatsApp when the user enabled it.
     *
     * Injected lazily by being resolved on first use rather than in `onCreate`:
     * building the WhatsApp notifier pulls the preference store, the credential
     * store and the HTTP client into the service's construction, and a user who
     * never configured WhatsApp should not pay for any of it. It is only touched
     * after [pollLoop] actually finds a transition worth announcing.
     */
    @Inject lateinit var whatsAppNotifier: dagger.Lazy<WhatsAppNotifier>

    private val scope = CoroutineScope(SupervisorJob())
    private var pollJob: Job? = null

    /**
     * Servers with runs worth watching; a run can be started on more than one.
     *
     * Mutated from two different threads with no coordination otherwise:
     * [onStartCommand] runs on the main thread, while [pollLoop] runs on this
     * service's own [scope] (a bare [SupervisorJob] with no dispatcher, so its
     * children default to [kotlinx.coroutines.Dispatchers.Default]'s thread pool).
     * A plain [LinkedHashSet] is not thread-safe, so every access - not just the
     * mutations - is guarded by [watchedServersLock].
     */
    private val watchedServersLock = Any()
    private val watchedServers = linkedSetOf<String>()
    private var activeChatExecutions = 0

    private val prefs by lazy { getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        // START_STICKY redelivers with a null intent after a system-initiated kill,
        // so the server id from the original start would otherwise be lost with the
        // killed instance - pollLoop would then find watchedServers empty on its very
        // first iteration and stop itself immediately, never re-reading live state as
        // intended. Restoring the last-known set here is what makes restart actually
        // resume watching rather than silently give up.
        synchronized(watchedServersLock) {
            watchedServers += prefs.getStringSet(KEY_WATCHED_SERVERS, emptySet()).orEmpty()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == ACTION_START_EXECUTION) {
            val watchedCount = synchronized(watchedServersLock) {
                activeChatExecutions = 1
                watchedServers.size
            }
            notifications.ensureChannels()
            startForegroundSafely(runningCount = watchedCount)
            return START_STICKY
        } else if (action == ACTION_STOP_EXECUTION) {
            handleStopExecution()
            return START_NOT_STICKY
        }

        val serverId = intent?.getStringExtra(EXTRA_SERVER_ID)
        val watchedCount = synchronized(watchedServersLock) {
            if (serverId != null) watchedServers += serverId
            watchedServers.size
        }
        persistWatchedServers()

        notifications.ensureChannels()
        startForegroundSafely(runningCount = watchedCount)

        if (pollJob == null) pollJob = scope.launch { pollLoop() }

        return START_STICKY
    }

    private fun persistWatchedServers() {
        val snapshot = synchronized(watchedServersLock) { watchedServers.toSet() }
        prefs.edit().putStringSet(KEY_WATCHED_SERVERS, snapshot).apply()
    }

    /**
     * Tells the user a run changed state, locally and over WhatsApp.
     *
     * The local notification is synchronous and cheap. The WhatsApp send goes through
     * the notifier, which resolves the configuration and returns false immediately
     * when WhatsApp is unconfigured or disabled — never a network call in that case.
     * A WhatsApp failure is logged and dropped: the Android notification already
     * told the user, and a run that finished must not be reported as failed because
     * the side channel was down.
     *
     * Launched into [scope] rather than called inline: a WhatsApp send is an HTTP
     * round-trip, and [pollLoop] must not be held for its duration. Polls are 20
     * seconds apart precisely so a slow server does not pile them up, and an
     * inline send would make that interval hostage to `wa.vmstudio.digital`'s
     * response time — a hung Evolution API would stall run detection entirely.
     */
    private fun announce(finished: List<BackgroundRun>, blocked: List<BackgroundRun>) {
        finished.forEach { run ->
            notifications.notifyFinished(run)
            announceOnWhatsApp(run = run, outcome = "Finished", detail = run.status)
        }
        blocked.forEach { run ->
            notifications.notifyBlocked(run)
            announceOnWhatsApp(run = run, outcome = "Blocked", detail = run.state)
        }
    }

    /**
     * Fire-and-forget WhatsApp send on the service's own scope.
     *
     * The scope outlives [pollLoop]'s current iteration but is cancelled in
     * [onDestroy], so a send in flight when the service stops is abandoned rather
     * than leaked — the Android notification has already delivered the message,
     * and a partially completed Evolution API request is worth less than a clean
     * shutdown.
     */
    private fun announceOnWhatsApp(run: BackgroundRun, outcome: String, detail: String?) {
        val label = run.name?.takeIf { it.isNotBlank() } ?: run.cwd?.substringAfterLast('/') ?: "agent run"
        scope.launch {
            runCatching {
                whatsAppNotifier.get().notifyAgentRun(
                    projectName = label,
                    outcome = outcome,
                    detail = detail?.takeIf { it.isNotBlank() },
                )
            }.onFailure { error ->
                VmLog.w(LogCategory.AI, TAG, "WhatsApp announcement failed: ${error.message}")
            }
        }
    }

    private suspend fun pollLoop() {
        var idleRounds = 0
        // A lost signal is not "nothing running": keep asking for a while.
        val failedPolls = mutableMapOf<String, Int>()
        val serverIdlePolls = mutableMapOf<String, Int>()

        while (true) {
            var running = 0
            var unreachable = 0

            val snapshot = synchronized(watchedServersLock) { watchedServers.toList() }
            snapshot.forEach { serverId ->
                val result = watcher.poll(serverId)
                if (result.unreachable) {
                    val failures = (failedPolls[serverId] ?: 0) + 1
                    failedPolls[serverId] = failures
                    if (failures >= MAX_FAILED_POLLS) {
                        synchronized(watchedServersLock) { watchedServers -= serverId }
                    } else {
                        unreachable++
                    }
                    return@forEach
                }
                failedPolls -= serverId

                announce(result.newlyFinished, result.newlyBlocked)

                watcher.markAnnounced(
                    finishedIds = result.newlyFinished.mapNotNull { it.id },
                    blockedIds = result.newlyBlocked.mapNotNull { it.id },
                )

                running += result.stillRunning.size
                // A newly started background run takes a moment to write its status file;
                // wait MAX_IDLE_ROUNDS before dropping the server from watchedServers.
                if (!result.hasWork && !result.hasAnnouncements) {
                    val emptyCount = (serverIdlePolls[serverId] ?: 0) + 1
                    serverIdlePolls[serverId] = emptyCount
                    if (emptyCount >= MAX_IDLE_ROUNDS) {
                        synchronized(watchedServersLock) { watchedServers -= serverId }
                        serverIdlePolls -= serverId
                    }
                } else {
                    serverIdlePolls -= serverId
                }
            }
            persistWatchedServers()

            if (running > 0) {
                idleRounds = 0
                startForegroundSafely(running)
            } else if (unreachable == 0) {
                idleRounds++
            }

            // A couple of empty rounds before quitting, so a run that is briefly
            // between states does not cause the service to stop and immediately
            // need restarting.
            val (stillWatching, activeChat) = synchronized(watchedServersLock) {
                watchedServers.isNotEmpty() to (activeChatExecutions > 0)
            }
            if ((!stillWatching && !activeChat) || (idleRounds >= MAX_IDLE_ROUNDS && !activeChat)) {
                if (synchronized(watchedServersLock) { watchedServers.isEmpty() && activeChatExecutions == 0 }) {
                    VmLog.i(LogCategory.AI, TAG, "No agent runs or chat executions left; stopping")
                    stopForegroundSafely()
                    stopSelf()
                    return
                }
            }

            delay(POLL_INTERVAL_MILLIS)
        }
    }

    /**
     * Promotes to the foreground, tolerating the platform refusing.
     *
     * Android 12+ rejects a foreground start from the background, and 13+ lets the
     * user deny notifications outright. Neither should crash the app: the runs are on
     * the server and continue regardless, so the failure costs the notification only.
     */
    private var inForeground = false

    private fun startForegroundSafely(runningCount: Int) {
        val isChatOnly = synchronized(watchedServersLock) { activeChatExecutions > 0 && watchedServers.isEmpty() }
        val notification = if (isChatOnly) {
            notifications.executionNotification()
        } else {
            notifications.progressNotification(runningCount.coerceAtLeast(1))
        }
        runCatching {
            ServiceCompat.startForeground(
                this,
                AgentRunNotifications.FOREGROUND_NOTIFICATION_ID,
                notification,
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                } else {
                    0
                },
            )
        }.onSuccess {
            inForeground = true
        }.onFailure {
            VmLog.w(LogCategory.AI, TAG, "Could not run in the foreground: ${it.message}")
            // Started with startForegroundService(), a service that never reaches the
            // foreground is killed with the app a few seconds later. Refused (e.g. the
            // daily data-sync limit is used up), stop instead; the user can still
            // check runs in the chat.
            if (!inForeground) stopSelf()
        }
    }

    private fun stopForegroundSafely() {
        runCatching {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            inForeground = false
        }
    }

    /**
     * Android 15 caps data-sync foreground services at six hours a day and calls
     * this when the cap is hit; a service that keeps running crashes the app.
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        VmLog.i(LogCategory.AI, TAG, "Foreground time limit reached; stopping")
        stopSelf()
    }

    internal fun handleStopExecution() {
        val shouldStop = synchronized(watchedServersLock) {
            activeChatExecutions = 0
            activeChatExecutions == 0 && watchedServers.isEmpty()
        }
        if (shouldStop) {
            stopForegroundSafely()
            stopSelf()
        }
    }

    override fun onDestroy() {
        if (activeInstance === this) activeInstance = null
        pollJob?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "AgentRunService"
        private const val EXTRA_SERVER_ID = "serverId"
        private const val PREFS_NAME = "agent_run_service"
        private const val KEY_WATCHED_SERVERS = "watched_servers"

        const val ACTION_START_EXECUTION = "digital.vmstudio.code.action.START_EXECUTION"
        const val ACTION_STOP_EXECUTION = "digital.vmstudio.code.action.STOP_EXECUTION"

        @Volatile
        private var activeInstance: AgentRunService? = null

        private const val POLL_INTERVAL_MILLIS = 20_000L
        private const val MAX_IDLE_ROUNDS = 2
        private const val MAX_FAILED_POLLS = 30

        /** Starts watching [serverId]; safe to call for a server already watched. */
        fun start(context: Context, serverId: String) {
            if (serverId.isBlank() || serverId == "local" || serverId == "device" || serverId == "github" || serverId == "vmhub") {
                return
            }
            val intent = Intent(context, AgentRunService::class.java)
                .putExtra(EXTRA_SERVER_ID, serverId)
            runCatching { context.startForegroundService(intent) }
        }

        fun startExecution(context: Context) {
            val intent = Intent(context, AgentRunService::class.java).apply {
                action = ACTION_START_EXECUTION
            }
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }
        }

        fun stopExecution(context: Context) {
            val instance = activeInstance
            if (instance != null) {
                instance.handleStopExecution()
                return
            }
            val intent = Intent(context, AgentRunService::class.java).apply {
                action = ACTION_STOP_EXECUTION
            }
            runCatching { context.startService(intent) }
        }
    }
}
