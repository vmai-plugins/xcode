package digital.vmstudio.code.core.update

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import dagger.hilt.android.qualifiers.ApplicationContext
import digital.vmstudio.code.core.common.error.VmError
import digital.vmstudio.code.core.common.result.VmResult
import java.io.File
import androidx.core.content.pm.PackageInfoCompat
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Launches the system package installer for a downloaded APK.
 *
 * If the user has not yet allowed "install unknown apps" for this app, the
 * installer itself shows that system prompt before proceeding, or this launcher
 * redirects to the unknown app sources permission setting directly.
 */
@Singleton
class ApkInstaller @Inject constructor(
    @ApplicationContext private val context: Context,
) {

    enum class Launch { PERMISSION_SETTINGS, INSTALLER }

    fun install(apkFile: File): VmResult<Launch> = runCatching {
        val packageManager = context.packageManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
            val settingsIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}"),
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(settingsIntent)
            return@runCatching Launch.PERMISSION_SETTINGS
        }

        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(intent)
        Launch.INSTALLER
    }.fold(
        onSuccess = { VmResult.Success(it) },
        onFailure = { failure ->
            VmResult.Failure(
                VmError.Unexpected(
                    summary = "Could not open the installer",
                    reason = failure.message,
                    suggestedAction = "Allow this app to install unknown apps in Android settings, then try again.",
                    cause = failure,
                ),
            )
        },
    )

    @Suppress("DEPRECATION")
    internal fun verify(apkFile: File, expectedCode: Long?): Boolean = runCatching {
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            PackageManager.GET_SIGNATURES
        }
        val archive = pm.getPackageArchiveInfo(apkFile.absolutePath, flags) ?: return false
        val installed = pm.getPackageInfo(context.packageName, flags)
        val code = PackageInfoCompat.getLongVersionCode(archive)
        archive.packageName == context.packageName &&
            code > PackageInfoCompat.getLongVersionCode(installed) &&
            (expectedCode == null || code == expectedCode) &&
            signers(installed).let { it.isNotEmpty() && it == signers(archive) }
    }.getOrDefault(false)

    @Suppress("DEPRECATION")
    private fun signers(info: PackageInfo): Set<Signature> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.signingInfo?.apkContentsSigners.orEmpty().toSet()
        } else {
            info.signatures.orEmpty().toSet()
        }
}
