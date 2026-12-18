package digital.vmstudio.code.core.git

import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GitHubPhoneCloneTest {
    @get:Rule val tempFolder = TemporaryFolder()

    private fun archive(vararg files: Pair<String, String?>): File =
        tempFolder.newFile().apply { writeBytes(createSampleZip(files.toList())) }

    private fun json(text: String) = Json.parseToJsonElement(text).jsonObject

    @Test
    fun preservesExistingWorkAndRejectsEmptyOrUnsafeArchives() {
        val root = File(tempFolder.root, "owner@repo")
        val valid = archive("repo/main.kt" to "original")
        assertEquals(1, importPhoneArchive(valid, root, "owner/repo", "feature/ui"))
        val file = File(root, "main.kt")
        file.writeText("unsaved")
        assertThrows(java.io.IOException::class.java) {
            importPhoneArchive(valid, root, "other/repo", "main")
        }
        assertEquals("unsaved", file.readText())
        val other = File(tempFolder.root, "other@repo")
        for (zip in listOf(archive(), archive("repo/../../escape" to "bad"), archive("repo/.github_index.json" to "bad"))) {
            assertThrows(IllegalArgumentException::class.java) {
                importPhoneArchive(zip, other, "other/repo", "main")
            }
            assertFalse(other.exists())
        }
        assertEquals("feature/ui", json(File(root, WORKSPACE_MARKER).readText())["branch"]?.jsonPrimitive?.content)
    }

    @Test
    fun scannerIgnoresPrivateAndGeneratedFilesAndRecognizesLegacyTimestamps() {
        val root = tempFolder.newFolder()
        val file = File(root, "tracked").apply { writeText("text") }
        File(root, ".github_index.json").writeText("""{"tracked":${file.lastModified()},"build/report":1,"gone":1}""")
        for (path in listOf(".xcodes/attachments/a.jpg", "app/build/classes/A", "local.properties", ".env", ".git/info/exclude")) {
            File(root, path).apply {
                parentFile?.mkdirs()
                writeText("local")
            }
        }
        val first = scanPhoneSnapshot(root)
        assertEquals(listOf("gone"), first.changes.map { it.relativePath })
        savePhoneIndex(root, first.current)
        val time = file.lastModified()
        file.writeText("edit")
        file.setLastModified(time)
        assertEquals(LocalFileChange.ChangeType.MODIFIED, scanPhoneSnapshot(root).changes.single().type)
    }

    @Test
    fun binaryEditAndDeletionUseOneTreeAndPreserveConcurrentEdits() = runBlocking {
        val root = File(tempFolder.root, "copy")
        importPhoneArchive(archive("repo/bin" to "previous", "repo/gone" to "old"), root, "owner/repo", "main")
        val binary = byteArrayOf(0, -1, 1, -128)
        val file = File(root, "bin")
        file.writeBytes(binary)
        File(root, "gone").delete()
        val snapshot = scanPhoneSnapshot(root)
        val baseline = snapshot.baseline
        val requests = mutableListOf<String>()
        val commit = pushPhoneSnapshot(snapshot, "feature/ui", "message", {}) { method, path, body ->
            requests.add("$method $path")
            when (path) {
                "ref/heads/feature/ui" -> json("""{"object":{"sha":"head"}}""")
                "trees/head?recursive=1" -> json("""{"sha":"tree","truncated":false,"tree":[
                    {"path":"bin","mode":"100755","sha":"${baseline["bin"]}"},
                    {"path":"gone","mode":"100644","sha":"${baseline["gone"]}"}
                ]}""")
                "blobs" -> {
                    assertEquals(Base64.getEncoder().encodeToString(binary), body?.get("content")?.jsonPrimitive?.content)
                    file.writeText("edited during upload")
                    json("""{"sha":"${snapshot.current["bin"]}"}""")
                }
                "trees" -> {
                    val entries = requireNotNull(body)["tree"]!!.jsonArray.associateBy { it.jsonObject["path"]!!.jsonPrimitive.content }
                    assertEquals(JsonNull, entries.getValue("gone").jsonObject["sha"])
                    assertEquals("100755", entries.getValue("bin").jsonObject["mode"]!!.jsonPrimitive.content)
                    json("""{"sha":"newTree"}""")
                }
                "commits" -> json("""{"sha":"newCommit"}""")
                "refs/heads/feature/ui" -> {
                    assertEquals("false", body?.get("force")?.jsonPrimitive?.content)
                    json("""{"object":{"sha":"newCommit"}}""")
                }
                else -> error(path)
            }
        }
        assertEquals("newCommit", commit)
        assertEquals("PATCH refs/heads/feature/ui", requests.last())
        assertEquals(1, requests.count { it == "POST commits" })
        savePhoneIndex(root, snapshot.current)
        assertEquals("bin", scanPhoneSnapshot(root).changes.single().relativePath)
    }

    @Test
    fun remoteConflictStopsBeforeUpload() {
        val root = File(tempFolder.root, "copy")
        importPhoneArchive(archive("repo/bin" to "before"), root, "owner/repo", "main")
        File(root, "bin").writeText("my change")
        val snapshot = scanPhoneSnapshot(root)
        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                pushPhoneSnapshot(snapshot, "main", "test", {}) { method, path, _ ->
                    assertEquals("GET", method)
                    if (path.startsWith("ref/")) json("""{"object":{"sha":"head"}}""")
                    else json("""{"sha":"tree","truncated":false,"tree":[{"path":"bin","mode":"100644","sha":"other"}]}""")
                }
            }
        }
        assertEquals(snapshot, scanPhoneSnapshot(root))
    }

    private fun createSampleZip(entries: List<Pair<String, String?>>): ByteArray {
        val byteOut = ByteArrayOutputStream()
        ZipOutputStream(byteOut).use { zipOut ->
            for ((name, content) in entries) {
                zipOut.putNextEntry(ZipEntry(name))
                if (content != null) {
                    zipOut.write(content.toByteArray(Charsets.UTF_8))
                }
                zipOut.closeEntry()
            }
        }
        return byteOut.toByteArray()
    }
}
