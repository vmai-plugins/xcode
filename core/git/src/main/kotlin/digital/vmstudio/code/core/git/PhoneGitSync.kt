package digital.vmstudio.code.core.git

import java.util.Base64
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

private fun JsonObject.string(key: String) = getValue(key).jsonPrimitive.content

/** All object writes are unreachable until a single non-forced ref update succeeds. */
internal suspend fun pushPhoneSnapshot(
    snapshot: PhoneSnapshot,
    encodedBranch: String,
    message: String,
    onProgress: (String) -> Unit,
    request: suspend (String, String, JsonObject?) -> JsonObject,
): String {
    val head = request("GET", "ref/heads/$encodedBranch", null).getValue("object").jsonObject.string("sha")
    val tree = request("GET", "trees/$head?recursive=1", null)
    check(!tree.getValue("truncated").jsonPrimitive.boolean) { "GitHub returned a partial tree. Sync stopped." }
    val remote = tree.getValue("tree").jsonArray.map { it.jsonObject }.associateBy { it.string("path") }
    val entries = buildJsonArray {
        for ((index, change) in snapshot.changes.withIndex()) {
            val path = change.relativePath
            require(includeInPhoneSync(path)) { "Excluded file in sync. Refresh the project." }
            val old = remote[path]
            val mode = old?.string("mode") ?: "100644"
            check(mode == "100644" || mode == "100755") { "Unsupported Git entry at $path" }
            val original = snapshot.baseline[path]
            val incoming = snapshot.current[path]
            val existing = old?.string("sha")
            if (existing == incoming) continue // Retry after a lost response.
            check(original?.toLongOrNull() == null) {
                "This older copy has no original hash for $path. Keep your edits and compare them with a fresh clone before syncing."
            }
            check(existing == original) {
                "GitHub changed $path. Review the remote version before syncing."
            }
            onProgress("Preparing ${index + 1}/${snapshot.changes.size} · $path")
            if (incoming != null) {
                val file = requireNotNull(change.file)
                check(file.length() <= 16L * 1024 * 1024) { "$path exceeds the 16 MB phone sync limit." }
                val content = Base64.getEncoder().encodeToString(file.readBytes())
                val blob = request("POST", "blobs", buildJsonObject {
                    put("content", content)
                    put("encoding", "base64")
                })
                check(blob.string("sha") == incoming) { "$path changed during upload. Review and retry." }
            }
            add(buildJsonObject {
                put("path", path)
                put("mode", mode)
                put("type", "blob")
                if (incoming == null) put("sha", JsonNull) else put("sha", incoming)
            })
        }
    }
    if (entries.isEmpty()) return head
    val newTree = request("POST", "trees", buildJsonObject {
        put("base_tree", tree.string("sha"))
        put("tree", entries)
    })
    val commit = request("POST", "commits", buildJsonObject {
        put("message", message)
        put("tree", newTree.string("sha"))
        put("parents", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive(head)) })
    }).string("sha")
    val updated = request("PATCH", "refs/heads/$encodedBranch", buildJsonObject {
        put("sha", commit)
        put("force", false)
    })
    check(updated.getValue("object").jsonObject.string("sha") == commit) {
        "Could not confirm GitHub updated the selected branch. Refresh and retry."
    }
    return commit
}
