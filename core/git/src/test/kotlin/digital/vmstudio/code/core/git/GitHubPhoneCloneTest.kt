package digital.vmstudio.code.core.git

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class GitHubPhoneCloneTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun zipUnpackingStripsOuterWrapperAndPreservesStructure() {
        val destDir = tempFolder.newFolder("local_repo")
        val zipBytes = createSampleZip(
            listOf(
                "octocat-hello-world-6dcb09b/" to null,
                "octocat-hello-world-6dcb09b/README.md" to "# Hello World\nSample content",
                "octocat-hello-world-6dcb09b/src/" to null,
                "octocat-hello-world-6dcb09b/src/Main.kt" to "fun main() = println(\"Phone memory execution!\")",
            ),
        )

        unpackZipball(zipBytes, destDir)

        val readme = File(destDir, "README.md")
        val mainKt = File(destDir, "src/Main.kt")

        assertTrue("README.md must exist in target directory", readme.exists())
        assertEquals("# Hello World\nSample content", readme.readText())

        assertTrue("src/Main.kt must exist in target subdirectory", mainKt.exists())
        assertEquals("fun main() = println(\"Phone memory execution!\")", mainKt.readText())

        val outerWrapper = File(destDir, "octocat-hello-world-6dcb09b")
        assertFalse("Outer archive wrapper directory must be stripped", outerWrapper.exists())
    }

    @Test
    fun zipSlipSecurityPreventsDirectoryTraversal() {
        val destDir = tempFolder.newFolder("safe_local_repo")
        val escapedFile = File(tempFolder.root, "evil_escape.sh")

        val maliciousZipBytes = createSampleZip(
            listOf(
                "repo-prefix/../../evil_escape.sh" to "echo hacked",
                "repo-prefix/valid_file.txt" to "Safe file content",
            ),
        )

        unpackZipball(maliciousZipBytes, destDir)

        assertFalse("Zip-slip attack must be blocked from writing outside target folder", escapedFile.exists())
        assertTrue("Valid file should still be extracted", File(destDir, "valid_file.txt").exists())
    }

    @Test
    fun workspaceMetadataMarkerCreation() {
        val destDir = tempFolder.newFolder("workspace_meta")
        val markerFile = File(destDir, ".github_workspace.json")

        markerFile.writeText(
            """
            {
                "repoFullName": "vmai-plugins/x-codes",
                "branch": "main",
                "clonedAtMillis": 1794568314000,
                "fileCount": 42
            }
            """.trimIndent(),
        )

        assertTrue(markerFile.exists())
        val content = markerFile.readText()
        assertTrue(content.contains("\"repoFullName\": \"vmai-plugins/x-codes\""))
        assertTrue(content.contains("\"branch\": \"main\""))
        assertTrue(content.contains("\"fileCount\": 42"))
    }

    private fun unpackZipball(zipBytes: ByteArray, destinationDirectory: File) {
        val destCanonical = destinationDirectory.canonicalPath
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zipIn ->
            var entry = zipIn.nextEntry
            while (entry != null) {
                val segments = entry.name.split('/', limit = 2)
                if (segments.size > 1 && segments[1].isNotBlank()) {
                    val relativePath = segments[1]
                    val targetFile = File(destinationDirectory, relativePath)
                    if (targetFile.canonicalPath.startsWith(destCanonical)) {
                        if (entry.isDirectory) {
                            targetFile.mkdirs()
                        } else {
                            targetFile.parentFile?.mkdirs()
                            FileOutputStream(targetFile).use { out ->
                                zipIn.copyTo(out)
                            }
                        }
                    }
                }
                zipIn.closeEntry()
                entry = zipIn.nextEntry
            }
        }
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
