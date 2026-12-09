package digital.vmstudio.code.core.voice

import android.content.Context
import android.net.wifi.WifiManager
import android.os.PowerManager
import androidx.core.content.getSystemService
import dagger.hilt.android.qualifiers.ApplicationContext
import digital.vmstudio.code.core.common.log.LogCategory
import digital.vmstudio.code.core.common.log.VmLog
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Keeps the CPU awake and Wi-Fi radio active during active voice listening
 * sessions, preventing Android Doze mode and screen locks from terminating
 * SpeechRecognizer / microphone access when the phone locks.
 */
@Singleton
class VoiceWakeLockManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val keepAlive: dagger.Lazy<VoiceExecutionKeepAlive>,
) {
    private val powerManager = context.getSystemService<PowerManager>()
    private val wifiManager =
        context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager

    private val lock = Any()
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var activeHolders = 0

    fun acquire() {
        synchronized(lock) {
            activeHolders++
            if (activeHolders == 1) {
                runCatching {
                    if (wakeLock == null) {
                        wakeLock = powerManager?.newWakeLock(
                            PowerManager.PARTIAL_WAKE_LOCK,
                            WAKE_LOCK_TAG,
                        )?.apply {
                            setReferenceCounted(false)
                        }
                    }
                    wakeLock?.acquire(MAX_WAKE_LOCK_TIMEOUT_MILLIS)

                    if (wifiLock == null) {
                        @Suppress("DEPRECATION")
                        wifiLock = wifiManager?.createWifiLock(
                            WifiManager.WIFI_MODE_FULL_HIGH_PERF,
                            WIFI_LOCK_TAG,
                        )?.apply {
                            setReferenceCounted(false)
                        }
                    }
                    wifiLock?.acquire()
                    runCatching { keepAlive.get().onListeningStarted() }
                    VmLog.d(LogCategory.VOICE, TAG, "Acquired Voice WakeLock, WifiLock & KeepAlive")
                }.onFailure {
                    VmLog.w(LogCategory.VOICE, TAG, "Failed to acquire voice wake lock: ${it.message}")
                }
            }
        }
    }

    fun release() {
        synchronized(lock) {
            if (activeHolders > 0) {
                activeHolders--
            }
            if (activeHolders == 0) {
                runCatching {
                    if (wakeLock?.isHeld == true) {
                        wakeLock?.release()
                    }
                    if (wifiLock?.isHeld == true) {
                        wifiLock?.release()
                    }
                    runCatching { keepAlive.get().onListeningStopped() }
                    VmLog.d(LogCategory.VOICE, TAG, "Released Voice WakeLock, WifiLock & KeepAlive")
                }.onFailure {
                    VmLog.w(LogCategory.VOICE, TAG, "Failed to release voice wake lock: ${it.message}")
                }
            }
        }
    }

    private companion object {
        const val TAG = "VoiceWakeLockManager"
        const val WAKE_LOCK_TAG = "VMStudioCode:VoiceListening"
        const val WIFI_LOCK_TAG = "VMStudioCode:VoiceWifi"
        const val MAX_WAKE_LOCK_TIMEOUT_MILLIS = 15 * 60 * 1000L
    }
}