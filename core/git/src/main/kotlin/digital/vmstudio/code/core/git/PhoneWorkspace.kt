package digital.vmstudio.code.core.git

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.zip.ZipInputStream
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

private const val INDEX = ".github_index.json"
internal const val WORKSPACE_MARKER = ".github_workspace.json"
private val excludedDirectories = setOf(".git", ".xcodes", ".gradle", ".idea", "build", "node_modules")
private val excludedNames = setOf(INDEX, WORKSPACE_MARKER, "local.properties", ".env")

internal fun includeInPhoneSync(path: String): Boolean {
    val parts = path.split('/')
    return parts.none { it in excludedDirectories || it.isEmpty() || it == "." || it == ".." } &&
        parts.last() !in excludedNames && !parts.last().startsWith(".github_index.tmp") &&
        !parts.last().startsWith(".github_workspace.tmp")
}

// Git blob IDs let us compare a local snapshot with the remote tree without relying on timestamps.
internal fun blobId(file: File): String {
    val digest = MessageDigest.getInstance("SHA-1")
    digest.update("blob ${file.length()}\u0000".toByteArray())
    file.inputStream().buffered().use { stream ->
        val buffer = ByteArray(32 * 1024)
        while (true) {
            val count = stream.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
    }
    return digest.digest().joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
}

internal fun savePhoneIndex(root: File, entries: Map<String, String>) {
    val index = buildJsonObject {
        entries.forEach { (path, value) -> put(path, value) }
    }
    saveMetadata(root, INDEX, index.toString())
}

internal fun savePhoneMarker(root: File, content: String) = saveMetadata(root, WORKSPACE_MARKER, content)

private fun saveMetadata(root: File, name: String, content: String) {
    val temp = File.createTempFile(name.removeSuffix(".json") + ".tmp", ".json", root)
    try {
        temp.writeText(content)
        Files.move(temp.toPath(), File(root, name).toPath(), StandardCopyOption.ATOMIC_MOVE)
    } finally {
        temp.delete()
    }
}

internal data class PhoneSnapshot(
    val baseline: Map<String, String>,
    val current: Map<String, String>,
    val changes: List<LocalFileChange>,
)

internal fun scanPhoneSnapshot(root: File): PhoneSnapshot {
    val index = Json.parseToJsonElement(File(root, INDEX).readText()).jsonObject
    val baseline = index.filterKeys(::includeInPhoneSync).mapValues { it.value.jsonPrimitive.content }
    val current = mutableMapOf<String, String>()
    val changes = mutableListOf<LocalFileChange>()
    val files = root.walkTopDown()
        .onEnter { it == root || (it.name !in excludedDirectories && !Files.isSymbolicLink(it.toPath())) }
        .onFail { _, error -> throw error }
    for (file in files) {
        if (!file.isFile || Files.isSymbolicLink(file.toPath())) continue
        val path = file.relativeTo(root).invariantSeparatorsPath
        if (!includeInPhoneSync(path)) continue
        val id = blobId(file)
        current[path] = id
        val original = baseline[path]
        // Older releases recorded milliseconds instead of hashes.
        if (original == id || original?.toLongOrNull() == file.lastModified()) continue
        val type = if (original == null) LocalFileChange.ChangeType.ADDED else LocalFileChange.ChangeType.MODIFIED
        changes.add(LocalFileChange(path, type, file, id, original))
    }
    for (path in baseline.keys - current.keys) {
        val missing = File(root, path)
        check(!missing.exists() && !Files.isSymbolicLink(missing.toPath())) { "Cannot confirm deletion of $path" }
        changes.add(LocalFileChange(path, LocalFileChange.ChangeType.DELETED, null, originalId = baseline[path]))
    }
    return PhoneSnapshot(baseline, current, changes)
}

internal fun importPhoneArchive(zip: File, destination: File, repo: String, branch: String): Int {
    val parent = requireNotNull(destination.parentFile)
    val stage = Files.createTempDirectory(parent.toPath(), ".stage_").toFile()
    try {
        val index = mutableMapOf<String, String>()
        var bytes = 0L
        var entries = 0
        var files = 0
        ZipInputStream(zip.inputStream().buffered()).use { input ->
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val entry = input.nextEntry ?: break
                require(++entries <= 20_000) { "Too many archive entries" }
                val path = entry.name.replace('\\', '/').substringAfter('/', "").trimEnd('/')
                if (path.isEmpty() && entry.isDirectory) continue
                require(path.isNotBlank() && path != INDEX && path != WORKSPACE_MARKER) { "Invalid archive entry" }
                val file = requireNotNull(safeZipEntryFile(stage, path)) { "Unsafe archive path" }
                if (entry.isDirectory) {
                    Files.createDirectories(file.toPath())
                    continue
                }
                Files.createDirectories(file.parentFile!!.toPath())
                if (!file.createNewFile()) throw IOException("Duplicate file in archive")
                file.outputStream().buffered().use { output ->
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        bytes += count
                        require(bytes <= 500L * 1024 * 1024) { "Archive exceeds 500 MB uncompressed" }
                        output.write(buffer, 0, count)
                    }
                }
                if (includeInPhoneSync(path)) index[path] = blobId(file)
                files++
            }
        }
        require(files > 0) { "GitHub archive contains no files" }
        savePhoneIndex(stage, index)
        File(stage, WORKSPACE_MARKER).writeText(buildJsonObject {
            put("repoFullName", repo)
            put("branch", branch)
            put("clonedAtMillis", System.currentTimeMillis())
            put("fileCount", files)
        }.toString())
        // Same-parent move without REPLACE_EXISTING. A concurrent clone must keep its destination.
        Files.move(stage.toPath(), destination.toPath())
        return files
    } finally {
        if (stage.exists()) stage.deleteRecursively()
    }
}
