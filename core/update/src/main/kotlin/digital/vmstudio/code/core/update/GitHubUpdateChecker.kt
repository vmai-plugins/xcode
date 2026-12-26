package digital.vmstudio.code.core.update

import android.os.Build
import android.content.Context
import androidx.core.content.pm.PackageInfoCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import digital.vmstudio.code.core.update.model.GitHubReleaseAsset
import okhttp3.HttpUrl.Companion.toHttpUrl
import digital.vmstudio.code.core.common.error.VmError
import digital.vmstudio.code.core.common.preferences.ReleaseChannel
import digital.vmstudio.code.core.common.preferences.UserPreferencesSource
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.common.result.flatMap
import digital.vmstudio.code.core.common.result.vmCatching
import digital.vmstudio.code.core.common.version.AppVersionProvider
import digital.vmstudio.code.core.network.http.RetryPolicy
import digital.vmstudio.code.core.network.http.VmHttpClient
import digital.vmstudio.code.core.security.store.SecureCredentialStore
import digital.vmstudio.code.core.update.model.GitHubRelease
import digital.vmstudio.code.core.update.model.UpdateInfo
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Request
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Checks GitHub's Releases API for a release newer than the installed version.
 *
 * Supports both STABLE (full releases via latest) and PRE_RELEASE (compatible beta releases),
 * and automatically attaches the configured GitHub Personal Access Token if present
 * to avoid unauthenticated API rate limits.
 */
@Singleton
class GitHubUpdateChecker @Inject constructor(
    @ApplicationContext private val context: Context,
    private val httpClient: VmHttpClient,
    private val json: Json,
    private val appVersionProvider: AppVersionProvider,
    private val preferences: UserPreferencesSource,
    private val credentialStore: SecureCredentialStore,
) : UpdateChecker {

    override suspend fun checkForUpdate(): VmResult<UpdateInfo?> {
        val prefs = preferences.preferences.first()
        val isPreRelease = prefs.releaseChannel == ReleaseChannel.PRE_RELEASE

        val endpoint = if (isPreRelease) {
            "https://api.github.com/repos/$OWNER/$REPO/releases?per_page=5"
        } else {
            "https://api.github.com/repos/$OWNER/$REPO/releases/latest"
        }

        val requestBuilder = Request.Builder()
            .url(endpoint)
            .header("Accept", "application/vnd.github+json")

        // Include user's stored GitHub PAT if available to bypass IP rate limits
        prefs.githubTokenCredentialId?.let { credId ->
            (credentialStore.read(credId) as? VmResult.Success)?.value?.let { secret ->
                try {
                    secret.useAsString { token ->
                        requestBuilder.header("Authorization", "Bearer $token")
                    }
                } finally {
                    secret.wipe()
                }
            }
        }

        val request = requestBuilder.build()

        val githubResult = httpClient.execute(request, RetryPolicy.NONE)
            .flatMap { body ->
                vmCatching {
                    val releases = if (isPreRelease) json.decodeFromString<List<GitHubRelease>>(body)
                    else listOf(json.decodeFromString<GitHubRelease>(body))
                    releases.firstNotNullOfOrNull { it.toUpdateInfoOrNull(isPreRelease) }
                }
            }
        if (githubResult is VmResult.Success && githubResult.value != null) return githubResult
        val hub = checkVpsAppHub()
        return when {
            hub is VmResult.Success && hub.value != null -> hub
            githubResult is VmResult.Failure -> githubResult
            else -> hub
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun checkVpsAppHub(): VmResult<UpdateInfo?> {
        val request = Request.Builder().url("https://apps.vmstudio.digital/x-codes-version.json").build()
        return httpClient.execute(request, RetryPolicy.NONE).flatMap { body ->
            vmCatching(mapper = {
                VmError.Unexpected(summary = "Invalid App Hub update", reason = it.message, cause = it)
            }) {
                val installed = context.packageManager.getPackageInfo(context.packageName, 0)
                parseHub(json, body, context.packageName, PackageInfoCompat.getLongVersionCode(installed))
            }
        }
    }

    private fun GitHubRelease.toUpdateInfoOrNull(allowPreRelease: Boolean): UpdateInfo? {
        if (draft) return null
        if (!allowPreRelease && prerelease) return null
        val remoteVersion = tagName.removePrefix("v")

        // The nightly workflow publishes a separate debug application, not an upgrade.
        if (remoteVersion.equals("nightly", true)) return null
        if (context.packageName != "digital.vmstudio.code") return null
        if (!allowPreRelease && '-' in remoteVersion) return null
        if (!remoteVersion.isNewerThan(appVersionProvider.versionName)) return null
        val apk = selectApk(assets, Build.SUPPORTED_ABIS.toList())
            ?: error("No compatible APK for this device")
        return UpdateInfo(
            versionName = remoteVersion,
            releaseNotes = body?.takeIf { it.isNotBlank() },
            htmlUrl = htmlUrl,
            apkDownloadUrl = apk.browserDownloadUrl,
            apkAssetName = apk.name,
        )
    }

    private companion object {
        const val OWNER = "vmai-plugins"
        const val REPO = "xcode"
    }
}

internal fun parseHub(json: Json, body: String, packageName: String, installedCode: Long): UpdateInfo? {
    val data = json.parseToJsonElement(body).jsonObject
    fun field(key: String) = data[key]?.jsonPrimitive?.content
    val version = requireNotNull(field("version")).removePrefix("v")
    require(Regex("[0-9]+([.][0-9]+)+").matches(version)) { "Invalid App Hub version" }
    val code = requireNotNull(field("versionCode")?.toLongOrNull()).also { require(it > 0) }
    for (key in listOf("packageName", "applicationId")) {
        field(key)?.let { require(it == packageName) { "Wrong application package" } }
    }
    field("appId")?.let { require(it in setOf(packageName, "x-codes", "xcodes")) { "Wrong App Hub identity" } }
    val url = requireNotNull(field("apkUrl")).toHttpUrl()
    require(url.isHttps && url.host in setOf("apps.vmstudio.digital", "vmstudio.digital", "github.com") &&
        url.encodedPath.endsWith(".apk", true)) { "Invalid App Hub APK URL" }
    if (packageName != "digital.vmstudio.code" && field("packageName") != packageName &&
        field("applicationId") != packageName && field("appId") != packageName) return null
    if (code <= installedCode) return null
    return UpdateInfo(version, field("releaseNotes"), "https://apps.vmstudio.digital", url.toString(), "xcodes-$code.apk", code)
}

private val abiPattern = Regex("(?<![a-z0-9])(arm64-v8a|armeabi-v7a|x86_64|x86|riscv64)(?![a-z0-9])")

internal fun selectApk(assets: List<GitHubReleaseAsset>, abis: List<String>): GitHubReleaseAsset? {
    val candidates = assets.filter {
        it.name.endsWith(".apk", true) && it.browserDownloadUrl.startsWith("https://") &&
            !it.name.contains("debug", true) && !it.name.contains("unsigned", true)
    }
    for (abi in abis) {
        candidates.firstOrNull { abiPattern.find(it.name.lowercase())?.value == abi }?.let { return it }
    }
    return candidates.firstOrNull {
        val name = it.name.lowercase()
        !Regex("arm|x86|riscv|mips|aarch|i686").containsMatchIn(name) &&
            ("universal" in name || Regex("(x-?codes|app)(-release|-v?[0-9.]+)?[.]apk").matches(name))
    }
}

private fun String.isNewerThan(other: String): Boolean {
    require(Regex("[0-9]+([.][0-9]+)+(-[a-zA-Z0-9.-]+)?").matches(this)) { "Invalid release version" }
    val theseParts = versionParts()
    val otherParts = other.versionParts()
    for (i in 0 until maxOf(theseParts.size, otherParts.size)) {
        val a = theseParts.getOrElse(i) { 0 }
        val b = otherParts.getOrElse(i) { 0 }
        if (a != b) return a > b
    }
    return false
}

private fun String.versionParts(): List<Int> =
    removePrefix("v").substringBefore("-").split(".").map { it.toInt() }
