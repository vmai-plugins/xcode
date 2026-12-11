package digital.vmstudio.code.feature.settings

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import digital.vmstudio.code.core.common.error.VmError
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.git.GitHubRepositoryClient
import digital.vmstudio.code.core.update.ApkInstaller
import digital.vmstudio.code.core.update.ApkPackageDetails
import java.io.File
import java.io.IOException
import java.util.zip.ZipFile
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

data class GitHubDownloadedApk(val name: String, val file: File, val details: ApkPackageDetails)

class GitHubApkDownloads @Inject constructor(
    @ApplicationContext private val context: Context,
    private val github: GitHubRepositoryClient,
    private val installer: ApkInstaller,
) {
    suspend fun download(repo: String, artifactId: Long): VmResult<List<GitHubDownloadedApk>> = withContext(Dispatchers.IO) {
        val created = mutableListOf<File>()
        var keepApks = false
        try {
            val folder = File(context.cacheDir, "downloads").apply { mkdirs() }
            val archive = File.createTempFile("github-artifact-", ".zip", folder).also(created::add)
            when (val result = github.downloadWorkflowArtifact(repo, artifactId, archive)) {
                is VmResult.Failure -> return@withContext result
                is VmResult.Success -> Unit
            }
            val apks = mutableListOf<GitHubDownloadedApk>()
            var expandedBytes = 0L
            ZipFile(archive).use { zip ->
                val entries = zip.entries().asSequence()
                    .filter { !it.isDirectory && it.name.endsWith(".apk", ignoreCase = true) }
                    .take(MAX_APKS + 1).toList()
                if (entries.size > MAX_APKS) throw IOException("This artifact contains too many APKs")
                for (entry in entries) {
                    ensureActive()
                    val destination = File.createTempFile("github-apk-", ".apk", folder).also(created::add)
                    zip.getInputStream(entry).use { input ->
                        destination.outputStream().use { output ->
                            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                            while (true) {
                                ensureActive()
                                val count = input.read(buffer)
                                if (count < 0) break
                                expandedBytes += count
                                if (expandedBytes > MAX_EXPANDED_BYTES) throw IOException("The APKs exceed the allowed size")
                                output.write(buffer, 0, count)
                            }
                        }
                    }
                    val details = installer.inspect(destination)
                    if (details == null) {
                        destination.delete()
                    } else {
                        apks.add(GitHubDownloadedApk(entry.name.substringAfterLast('/').substringAfterLast('\\'), destination, details))
                    }
                }
            }
            if (apks.isEmpty()) return@withContext VmResult.Failure(VmError.Validation(summary = "This artifact contains no readable APK"))
            archive.delete()
            keepApks = true
            VmResult.Success(apks)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: IOException) {
            VmResult.Failure(VmError.FileSystem(summary = "Could not unpack the APK artifact", reason = error.message))
        } finally {
            if (!keepApks) created.forEach { it.delete() }
        }
    }

    companion object {
        private const val MAX_APKS = 8
        private const val MAX_EXPANDED_BYTES = 384L * 1024 * 1024
    }
}
