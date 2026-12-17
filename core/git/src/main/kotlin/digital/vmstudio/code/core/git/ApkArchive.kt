package digital.vmstudio.code.core.git

import java.io.File
import java.util.zip.ZipFile

const val APK_ARCHIVE_LIMIT = 300L * 1024 * 1024

fun safeApkDisplayName(name: String): String {
    if (!name.lowercase().endsWith(".apk") || name.contains('/') || name.contains('\\') || name.contains("..")) {
        throw IllegalArgumentException("Invalid APK filename: $name")
    }
    return name
}

/** Ignore all path components supplied by the archive and bound the expanded output. */
fun extractApks(zip: File, cache: File, accepts: (File) -> Boolean): List<Pair<String, File>> {
    val result = mutableListOf<Pair<String, File>>()
    var remaining = APK_ARCHIVE_LIMIT
    try {
        ZipFile(zip).use { input ->
            require(input.size() <= 5000) { "Too many files in build archive" }
            for (entry in input.entries().asSequence()) {
                if (entry.isDirectory || !entry.name.endsWith(".apk", true)) continue
                val name = safeApkDisplayName(entry.name.substringAfterLast('/'))
                require(entry.size in 1..remaining && result.size < 12) { "APK archive exceeds phone limits" }
                val target = File.createTempFile("build-", ".apk", cache)
                var keep = false
                try {
                    input.getInputStream(entry).use { stream ->
                        target.outputStream().buffered().use { out ->
                            val buffer = ByteArray(32768)
                            while (true) {
                                val count = stream.read(buffer)
                                if (count < 0) break
                                remaining -= count
                                require(remaining >= 0) { "APK archive exceeds phone limits" }
                                out.write(buffer, 0, count)
                            }
                        }
                    }
                    if (target.length() == entry.size && accepts(target)) {
                        result.add(name to target)
                        keep = true
                    }
                } finally {
                    if (!keep) target.delete()
                }
            }
        }
        return result
    } catch (error: Exception) {
        result.forEach { it.second.delete() }
        throw error
    }
}
