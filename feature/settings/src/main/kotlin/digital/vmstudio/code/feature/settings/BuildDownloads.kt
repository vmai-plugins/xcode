package digital.vmstudio.code.feature.settings

import android.content.ContentValues
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.git.*
import java.io.File
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext

internal data class ApkDetails(
    val file: File,
    val name: String,
    val appId: String,
    val version: String,
    val signer: String,
    val debug: Boolean,
)

@Suppress("DEPRECATION")
private fun inspect(context: Context, file: File, name: String): ApkDetails? {
    val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
    val info = context.packageManager.getPackageArchiveInfo(file.path, flags) ?: return null
    val signatures = if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners else info.signatures
    val bytes = signatures?.singleOrNull()?.toByteArray() ?: return null
    val cert = CertificateFactory.getInstance("X.509").generateCertificate(bytes.inputStream()) as X509Certificate
    val debug = cert.subjectX500Principal.name.contains("CN=Android Debug", true) ||
        ((info.applicationInfo?.flags ?: 0) and ApplicationInfo.FLAG_DEBUGGABLE) != 0
    return ApkDetails(file, name, info.packageName, info.versionName.orEmpty(), sha256Certificate(cert.encoded), debug)
}

private suspend fun File.verifyArchive(artifact: GitHubArtifact) {
    require(length() == artifact.sizeInBytes) { "Archive size mismatch" }
    val expected = artifact.digest ?: return
    val hash = MessageDigest.getInstance("SHA-256")
    inputStream().use { input ->
        val buffer = ByteArray(65536)
        while (true) {
            coroutineContext.ensureActive()
            val count = input.read(buffer)
            if (count < 0) break
            hash.update(buffer, 0, count)
        }
    }
    require(expected.equals("sha256:" + hash.digest().joinToString("") { "%02x".format(it) }, true)) {
        "Archive checksum mismatch"
    }
}

internal suspend fun GitHubRepositoryClient.readBuild(
    context: Context, repo: String, artifact: GitHubArtifact,
): List<ApkDetails> {
    require(!artifact.isExpired && artifact.sizeInBytes in 1..APK_ARCHIVE_LIMIT)
    val dir = File(context.cacheDir, "run-downloads").apply { mkdirs() }
    val zip = File.createTempFile("artifact-", ".zip", dir)
    val extracted = mutableListOf<File>()
    try {
        when (val result = downloadArtifact(repo, artifact.id, zip)) {
            is VmResult.Failure -> throw BuildDownloadError(result.error.summary)
            is VmResult.Success -> Unit
        }
        zip.verifyArchive(artifact)
        val files = extractApks(zip, dir) { true }
        extracted.addAll(files.map { it.second })
        val choices = files.mapNotNull { (name, file) ->
            coroutineContext.ensureActive()
            inspect(context, file, name).also { if (it == null) file.delete() }
        }
        if (choices.isEmpty()) throw BuildDownloadError("No readable, single-signer APK in this artifact.")
        return choices
    } catch (failure: Exception) {
        extracted.forEach { it.delete() }
        throw failure
    } finally {
        zip.delete()
    }
}

internal class BuildDownloadError(message: String) : Exception(message)

internal fun ApkDetails.displayName(run: Long): String =
    "${appId.take(90)}-$run-${name.takeLast(90)}".replace(Regex("[^a-zA-Z0-9_.-]"), "_")

internal suspend fun saveBuild(context: Context, apk: ApkDetails, run: Long, pickedUri: Uri?) {
    val resolver = context.contentResolver
    val target = pickedUri ?: if (Build.VERSION.SDK_INT >= 29) {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, apk.displayName(run))
            put(MediaStore.MediaColumns.MIME_TYPE, "application/vnd.android.package-archive")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        checkNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values))
    } else error("Choose a file location")
    try {
        checkNotNull(resolver.openOutputStream(target, "wt")).use { output ->
            apk.file.inputStream().use { input ->
                val buffer = ByteArray(65536)
                while (true) {
                    coroutineContext.ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    output.write(buffer, 0, count)
                }
            }
        }
        coroutineContext.ensureActive()
        if (pickedUri == null && Build.VERSION.SDK_INT >= 29) {
            val ready = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            check(resolver.update(target, ready, null, null) == 1)
        }
    } catch (failure: Exception) {
        if (pickedUri == null) runCatching { resolver.delete(target, null, null) }
        throw failure
    }
}
