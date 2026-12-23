package digital.vmstudio.code.core.common.format

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.util.Locale
import java.util.concurrent.TimeUnit

private const val BYTES_PER_KB = 1024L
private const val BYTES_PER_MB = BYTES_PER_KB * 1024L
private const val BYTES_PER_GB = BYTES_PER_MB * 1024L
private const val MINUTES_PER_HOUR = 60L
private const val HOURS_PER_DAY = 24L
private const val DAYS_PER_WEEK = 7L

/** Single source of truth for on-device Phone VPS (Termux OpenSSH) defaults and detection. */
object PhoneVpsConfig {
    const val DEFAULT_NAME = "Phone VPS (Termux)"
    const val HOST = "127.0.0.1"
    const val PORT = 8022
    const val DEFAULT_SHELL = "/data/data/com.termux/files/usr/bin/bash"
    const val DEFAULT_HOME = "/data/data/com.termux/files/home"
    const val SETUP_COMMAND =
        "pkg update -y && pkg install -y openssh git nodejs python tmux && passwd && sshd && echo \"USER=\\\$(whoami) PORT=8022\""

    fun isPhoneVpsHost(host: String): Boolean {
        val clean = host.trim()
        return clean == HOST || clean.equals("localhost", ignoreCase = true)
    }

    const val TERMUX_PACKAGE = "com.termux"

    fun isTermuxInstalled(context: Context): Boolean =
        runCatching {
            context.packageManager.getPackageInfo(TERMUX_PACKAGE, 0)
            true
        }.getOrDefault(false)

    /** This device's own IPv4 addresses (LAN/Tailscale Wi-Fi), for recognizing itself in scans. */
    fun localIpv4Addresses(context: Context): Set<String> = runCatching {
        java.net.NetworkInterface.getNetworkInterfaces().toList()
            .flatMap { network -> network.inetAddresses.toList() }
            .filterIsInstance<java.net.Inet4Address>()
            .mapNotNull { it.hostAddress }
            .filterNot { it.startsWith("127.") }
            .toSet()
    }.getOrDefault(emptySet())

    /**
     * Termux runs under its own Android appId, and its Unix username is
     * `u<userId>_a<appId-10000>` (e.g. uid 10291 -> u0_a291). That uid is
     * public via ApplicationInfo, so the username can be auto-detected
     * instead of asking the user to run `whoami` and type it.
     */
    fun detectTermuxUsername(context: Context): String? = runCatching {
        val uid = context.packageManager.getApplicationInfo(TERMUX_PACKAGE, 0).uid
        val userId = uid / 100_000
        val suffix = (uid % 100_000) - 10_000
        if (suffix < 0) null else "u${userId}_a$suffix"
    }.getOrNull()
}

/** Single-quotes a value for POSIX shells, escaping embedded single quotes safely. */
fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

/**
 * Safely quotes a path or directory for POSIX shell execution while preserving leading `~`
 * expansion in bash/dash/zsh.
 */
fun shellQuotePath(path: String): String {
    val trimmed = path.trim()
    return when {
        trimmed.startsWith("~/") -> "~/" + shellQuote(trimmed.removePrefix("~/"))
        trimmed == "~" -> "~"
        trimmed.isEmpty() -> "''"
        else -> shellQuote(trimmed)
    }
}

/** Formats a byte count into a human-readable size (`B`, `KB`, `MB`, `GB`). */
fun formatByteSize(
    bytes: Long,
    byteUnit: String = "B",
    negativeLabel: String = "unknown",
): String = when {
    bytes < 0L -> negativeLabel
    bytes >= BYTES_PER_GB -> String.format(Locale.ROOT, "%.1f GB", bytes.toDouble() / BYTES_PER_GB)
    bytes >= BYTES_PER_MB -> String.format(Locale.ROOT, "%.1f MB", bytes.toDouble() / BYTES_PER_MB)
    bytes >= BYTES_PER_KB -> String.format(Locale.ROOT, "%.1f KB", bytes.toDouble() / BYTES_PER_KB)
    else -> "$bytes $byteUnit"
}

/** Formats a millisecond epoch timestamp as compact relative time (`just now`, `5m ago`, `2h ago`, `3d ago`, `1w ago`). */
fun formatRelativeTime(
    millis: Long,
    nowMillis: Long = System.currentTimeMillis(),
): String {
    if (millis <= 0L) return "just now"
    val elapsed = (nowMillis - millis).coerceAtLeast(0L)
    val minutes = TimeUnit.MILLISECONDS.toMinutes(elapsed)
    val hours = TimeUnit.MILLISECONDS.toHours(elapsed)
    val days = TimeUnit.MILLISECONDS.toDays(elapsed)
    return when {
        minutes < 1L -> "just now"
        minutes < MINUTES_PER_HOUR -> "${minutes}m ago"
        hours < HOURS_PER_DAY -> "${hours}h ago"
        days < DAYS_PER_WEEK -> "${days}d ago"
        else -> "${days / DAYS_PER_WEEK}w ago"
    }
}

/** Reads the user-facing display filename for an Android content/file [Uri]. */
fun Uri.resolveDisplayName(context: Context, fallback: String = ""): String =
    runCatching {
        context.contentResolver.query(this, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
    }.getOrNull()
        ?: lastPathSegment.orEmpty().substringAfterLast('/').ifBlank { fallback }
