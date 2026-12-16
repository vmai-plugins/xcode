package digital.vmstudio.xserver

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.storage.StorageManager
import java.net.Inet4Address
import java.net.NetworkInterface

internal data class XServerHealth(
    val nodeId: String,
    val role: String,
    val deviceName: String,
    val androidVersion: String,
    val apiLevel: Int,
    val uptimeMillis: Long,
    val batteryPercent: Int,
    val batteryCharging: Boolean,
    val batteryTemperatureC: Float,
    val totalStorageBytes: Long,
    val availableStorageBytes: Long,
    val totalMemoryBytes: Long,
    val availableMemoryBytes: Long,
    val lanAddresses: List<String>,
    val capabilities: List<String>,
)

internal object XServerHealthReader {
    private var startedAtMillis = System.currentTimeMillis()

    fun read(context: Context): XServerHealth {
        val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val batteryPercent = battery?.let {
            val level = it.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = it.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            if (level >= 0 && scale > 0) (level * 100 / scale) else -1
        } ?: -1
        val batteryStatus = battery?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val batteryCharging = batteryStatus == BatteryManager.BATTERY_STATUS_CHARGING ||
            batteryStatus == BatteryManager.BATTERY_STATUS_FULL
        val batteryTemperatureC = battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -100)?.div(10f) ?: -1f

        val fs = StatFs(Environment.getDataDirectory().absolutePath)
        val totalStorage = fs.blockCountLong * fs.blockSizeLong
        val availableStorage = fs.availableBlocksLong * fs.blockSizeLong

        val memory = ActivityManager.MemoryInfo()
        (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(memory)

        val capabilities = buildList {
            add("android:${Build.SUPPORTED_ABIS.firstOrNull().orEmpty()}")
            add("ssh")
            add("sftp")
            add("git")
            add("process-manager")
        }

        return XServerHealth(
            nodeId = XServerIdentity.nodeId(context),
            role = XServerIdentity.role(context),
            deviceName = XServerIdentity.deviceName(),
            androidVersion = Build.VERSION.RELEASE,
            apiLevel = Build.VERSION.SDK_INT,
            uptimeMillis = System.currentTimeMillis() - startedAtMillis,
            batteryPercent = batteryPercent,
            batteryCharging = batteryCharging,
            batteryTemperatureC = batteryTemperatureC,
            totalStorageBytes = totalStorage,
            availableStorageBytes = availableStorage,
            totalMemoryBytes = memory.totalMem,
            availableMemoryBytes = memory.availMem,
            lanAddresses = lanAddresses(),
            capabilities = capabilities,
        )
    }

    private fun lanAddresses(): List<String> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList().flatMap { network ->
            network.inetAddresses.toList()
                .filterIsInstance<Inet4Address>()
                .mapNotNull { it.hostAddress }
                .filterNot { it.startsWith("127.") }
        }.distinct()
    }.getOrDefault(emptyList())
}
