package digital.vmstudio.code.core.git

import java.security.MessageDigest

/** Use a small local set of signatures. No log lines, environment values or credentials leave this parser. */
fun diagnoseBuild(log: String): String {
    val tail = log.takeLast(512 * 1024)
    val agp = Regex("""(?i)Android Gradle Plugin version (\d+(?:\.\d+){1,3})\b""")
        .findAll(tail).map { it.groupValues[1] }.distinct().take(2).toList()
    if (agp.size == 2 && tail.contains("lower than Flutter's minimum", true)) {
        return "Flutter requires Android Gradle Plugin ${agp[1]}. Update com.android.application from ${agp[0]} in android/settings.gradle(.kts), then rebuild."
    }
    fun has(vararg markers: String) = markers.any { tail.contains(it, ignoreCase = true) }
    return when {
        has("keystore was tampered", "keystore password was incorrect", "failed to read key", "keystore file not found",
            "signingconfig \"release\" is missing", "validateSigningRelease FAILED") ->
            "Signing failed. Check the keystore path, alias and password secrets in the release job."
        has("no space left on device") -> "Runner storage is full. Free disk space or reduce build outputs."
        has("outofmemoryerror", "java heap space") -> "The JVM ran out of memory. Reduce parallel workers or adjust the Gradle heap."
        has("requires java", "unsupported class file major version", "invalid source release") ->
            "Check the workflow JDK against the Gradle wrapper and Android plugin versions."
        has("permission denied: ./gradlew", "./gradlew: permission denied") ->
            "The wrapper cannot execute. Commit its executable bit or run chmod +x gradlew before the build."
        has("version solving failed", "could not resolve all", "could not find com.android") ->
            "Dependency resolution failed. Check repository access, pinned versions and the lockfile."
        has("manifest merger failed") -> "Android manifest merge failed. Check conflicting attributes and minimum SDK requirements."
        has("resource linking failed", "aapt: error") -> "Android resources failed to link. Check the resource references and compile SDK."
        has("compilation error", "e: file:", "error: cannot find symbol", ".dart: error:", "kernel_snapshot_program failed") ->
            "Compilation failed. Open the failed step and fix the first compiler error before retrying."
        has("too many requests", "status code 429", "http 429") ->
            "A dependency service rate-limited the runner. Check caches and retry after the limit resets."
        else -> "No recognized error in the log excerpt. Review the first error in the failed step."
    }
}

fun signingReferences(source: String): Set<String> =
    Regex("""(?i)\bsecrets(?:\.|\[['"])([a-z_][a-z_0-9]*)""")
        .findAll(source.lineSequence().joinToString("\n") { it.substringBefore('#') })
        .map { it.groupValues[1].uppercase() }
        .filter { it.contains("KEYSTORE") || it.contains("SIGNING") || it.endsWith("KEY_ALIAS") ||
            it.endsWith("KEY_PASSWORD") || it.endsWith("STORE_PASSWORD") || it.contains("UPLOAD_KEY") }
        .toSortedSet()

fun fingerprint(input: String): String? = input.replace(Regex("""[:\s]"""), "").uppercase()
    .takeIf { it.matches(Regex("[A-F0-9]{64}")) }

fun sha256Certificate(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02X".format(it) }

data class PlayProfile(val appId: String = "", val upload: String = "", val distribution: String = "") {
    fun check(packageName: String, signer: String, debug: Boolean): String = when {
        debug -> "Test build · Debug signing or debugging enabled. Keep out of production."
        appId.isBlank() -> "Signing unverified · Set up Play signing for this repository."
        appId != packageName -> "Package mismatch · Expected $appId."
        fingerprint(signer) == null -> "Signer unavailable"
        upload == signer && distribution == signer -> "Matches both configured certificates."
        upload == signer -> "Matches the upload certificate."
        distribution == signer -> "Matches the Play app-signing certificate."
        else -> "Unexpected signing certificate · Verify before use."
    }
}
