package digital.vmstudio.xserver

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat

class XServerRuntimeService : Service() {

    @Volatile
    private var inForeground = false

    private var wakeLock: PowerManager.WakeLock? = null

    private val runtimePrefs by lazy { getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }
    private val controlServer by lazy {
        XServerControlServer(this) { listening, error, fingerprint ->
            runtimePrefs.edit()
                .putBoolean(KEY_LISTENER_ACTIVE, listening)
                .putString(KEY_LAST_ERROR, error)
                .putString(KEY_TLS_FINGERPRINT, fingerprint)
                .apply()
            if (inForeground) {
                runCatching {
                    NotificationManagerCompat.from(this).notify(NOTIFICATION_ID, notification())
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopRuntime()
            return START_NOT_STICKY
        }

        ensureChannel()
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            notification(),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0,
        )
        inForeground = true
        runtimePrefs.edit().putBoolean(KEY_RUNTIME_ENABLED, true).apply()
        acquireWakeLock()
        controlServer.start()
        return START_STICKY
    }

    override fun onDestroy() {
        inForeground = false
        controlServer.stop()
        runtimePrefs.edit().putBoolean(KEY_LISTENER_ACTIVE, false).apply()
        releaseWakeLock()
        super.onDestroy()
    }

    private fun stopRuntime() {
        controlServer.stop()
        runtimePrefs.edit()
            .putBoolean(KEY_RUNTIME_ENABLED, false)
            .putBoolean(KEY_LISTENER_ACTIVE, false)
            .apply()
        releaseWakeLock()
        stopForeground(STOP_FOREGROUND_REMOVE)
        inForeground = false
        stopSelf()
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val powerManager = getSystemService(PowerManager::class.java)
        wakeLock = powerManager?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "X-Server:Runtime")
            ?.also { it.acquire() }
    }

    private fun releaseWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        wakeLock = null
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "X-Server Runtime",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "X-Server stays active as a cluster worker"
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }
    }

    private fun notification(): Notification {
        val openPending = PendingIntent.getActivity(
            this, 1, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = Intent(this, XServerRuntimeService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this,
            0,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0,
        )

        val health = XServerHealthReader.read(this)
        val listening = runtimePrefs.getBoolean(KEY_LISTENER_ACTIVE, false)
        val lastError = runtimePrefs.getString(KEY_LAST_ERROR, null)
        val detail = when {
            listening -> "TLS listener active · port ${XServerControlServer.PORT}"
            !lastError.isNullOrBlank() -> "Listener retrying: ${lastError.take(96)}"
            else -> "Starting TLS listener…"
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("X-Server runtime active")
            .setContentText("${health.role} · $detail")
            .setOngoing(true)
            .setContentIntent(openPending)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(android.R.drawable.ic_delete, "Stop", stopPending)
            .build()
    }

    companion object {
        const val CHANNEL_ID = "xserver_runtime"
        const val NOTIFICATION_ID = 9201
        const val ACTION_STOP = "digital.vmstudio.xserver.action.STOP"
        const val PREFS_NAME = "xserver_runtime"
        const val KEY_RUNTIME_ENABLED = "runtime_enabled"
        const val KEY_LISTENER_ACTIVE = "listener_active"
        const val KEY_LAST_ERROR = "last_listener_error"
        const val KEY_TLS_FINGERPRINT = "tls_fingerprint"

        fun start(context: Context) {
            val intent = Intent(context, XServerRuntimeService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun lastTlsFingerprint(context: Context): String =
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_TLS_FINGERPRINT, null)
                .orEmpty()

        fun stop(context: Context) {
            context.startService(Intent(context, XServerRuntimeService::class.java).apply {
                action = ACTION_STOP
            })
        }
    }
}
