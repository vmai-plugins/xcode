package digital.vmstudio.code.feature.settings

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import digital.vmstudio.code.core.git.*
import java.security.cert.CertificateFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun RunActions(target: BuildScope, run: GitHubWorkflowRun, tools: BuildToolsViewModel) {
    if (!tools.matches(target)) return
    val details = tools.details[run.id] ?: return
    if (details.loading) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        return
    }
    details.hint?.let {
        Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
            Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (run.conclusion == "failure") Text("Build diagnosis", style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.error)
                Text(it, style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = { tools.inspect(target, run, force = true) }) { Text("Check again") }
            }
        }
    }
    details.artifacts.forEach { artifact ->
        val size = android.text.format.Formatter.formatShortFileSize(LocalContext.current, artifact.sizeInBytes)
        OutlinedButton(
            onClick = { tools.download(target, run, artifact) },
            enabled = !tools.busy && tools.choices.isEmpty(), modifier = Modifier.fillMaxWidth(),
        ) {
            Text(if (details.artifacts.size == 1) "Download APK · $size" else "Download ${artifact.name} · $size")
        }
    }
}

@Composable
internal fun BuildToolsPanel(target: BuildScope, tools: BuildToolsViewModel, references: Set<String>) {
    if (!tools.matches(target)) return
    var editing by remember(target) { mutableStateOf(false) }
    if (editing) PlaySigningDialog(target, tools, references) { editing = false }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        TextButton(onClick = { editing = true }) {
            Text(if (tools.profile.appId.isEmpty()) "Set up Play signing" else "Manage Play signing")
        }
        if (tools.busy) TextButton(onClick = tools::discard) { Text("Cancel") }
    }
    tools.notice?.let { Text(it, style = MaterialTheme.typography.labelLarge) }
    if (tools.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
    tools.saved?.let { apk ->
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("${apk.appId} · ${apk.version}", style = MaterialTheme.typography.titleSmall)
            Text(tools.profile.check(apk.appId, apk.signer, apk.debug), style = MaterialTheme.typography.bodyMedium)
            SelectionContainer {
                Text("Signer SHA-256\n" + apk.signer.chunked(2).joinToString(":"),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
internal fun DownloadDialogs(target: BuildScope, tools: BuildToolsViewModel) {
    if (!tools.matches(target)) return
    var launched by rememberSaveable { mutableStateOf<Long?>(null) }
    val save = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/vnd.android.package-archive")
    ) { uri ->
        val token = launched
        launched = null
        if (token != null) tools.picked(uri, token)
    }
    val pending = tools.destination
    LaunchedEffect(pending) {
        if (pending != null && launched == null) {
            launched = tools.pickerToken()
            save.launch(pending.displayName(tools.downloadRun))
        }
    }
    if (tools.choices.size > 1 && !tools.busy) {
        AlertDialog(onDismissRequest = tools::discard, title = { Text("Choose an APK") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    tools.choices.forEach { apk ->
                        TextButton(onClick = { tools.choose(apk) }) {
                            Text(apk.name + "\n" + tools.profile.check(apk.appId, apk.signer, apk.debug))
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = tools::discard) { Text("Cancel") } })
    }
}

@Composable
private fun PlaySigningDialog(
    target: BuildScope, tools: BuildToolsViewModel, references: Set<String>, close: () -> Unit,
) {
    val initial = tools.profile
    var appId by rememberSaveable { mutableStateOf(initial.appId.ifBlank { tools.saved?.appId.orEmpty() }) }
    var upload by rememberSaveable { mutableStateOf(initial.upload) }
    var play by rememberSaveable { mutableStateOf(initial.distribution) }
    var confirm by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    val handler = LocalUriHandler.current
    fun open(url: String) {
        try { handler.openUri(url) } catch (_: IllegalArgumentException) { message = "No browser available." }
    }
    val valid = appId.matches(Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")) &&
        (upload.isNotBlank() || play.isNotBlank()) &&
        listOf(upload, play).all { it.isBlank() || fingerprint(it) != null }
    AlertDialog(
        onDismissRequest = close, title = { Text("Play signing") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(target.repo.fullName, style = MaterialTheme.typography.titleSmall)
                Text("Save public SHA-256 fingerprints from Play Console on this device. Your upload certificate identifies builds sent to Play. Google uses the app-signing certificate for distribution.",
                    style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(appId, { appId = it.trim() }, label = { Text("Application ID") }, singleLine = true)
                CertificateField("Upload certificate", upload) { upload = it }
                CertificateField("App-signing certificate", play) { play = it }
                Text("GitHub Actions", style = MaterialTheme.typography.titleSmall)
                if (references.isEmpty()) {
                    Text("No signing secret references recognized in the inspected workflows. Verify your release job before publishing.")
                } else {
                    Text(references.joinToString(), style = MaterialTheme.typography.bodySmall)
                    OutlinedButton(onClick = { tools.checkSigning(target, references) }) { Text("Check repository secrets") }
                    tools.signingStatus?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                }
                TextButton({ open("https://github.com/${target.repo.fullName}/settings/secrets/actions") }) { Text("Manage GitHub secrets") }
                TextButton({ open("https://play.google.com/console/") }) { Text("Open Play Console") }
                message?.let { Text(it) }
                if (initial.appId.isNotBlank()) {
                    TextButton(onClick = {
                        if (confirm) { tools.saveProfile(target, PlayProfile()); close() } else confirm = true
                    }) { Text(if (confirm) "Confirm removal from device" else "Remove local profile") }
                }
            }
        },
        confirmButton = {
            Button(enabled = valid, onClick = {
                tools.saveProfile(target, PlayProfile(appId, fingerprint(upload).orEmpty(), fingerprint(play).orEmpty()))
                close()
            }) { Text("Save profile") }
        },
        dismissButton = { TextButton(onClick = close) { Text("Cancel") } },
    )
}

@Composable
private fun CertificateField(label: String, value: String, change: (String) -> Unit) {
    val resolver = LocalContext.current.contentResolver
    val scope = rememberCoroutineScope()
    var failure by remember { mutableStateOf(false) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) scope.launch {
            val fp = withContext(Dispatchers.IO) {
                runCatching {
                    val bytes = checkNotNull(resolver.openInputStream(uri)).use { input ->
                        val buffer = ByteArray(65537)
                        var count = 0
                        while (count < buffer.size) {
                            val n = input.read(buffer, count, buffer.size - count)
                            if (n <= 0) break
                            count += n
                        }
                        require(count in 1..65536)
                        buffer.copyOf(count)
                    }
                    val certificate = CertificateFactory.getInstance("X.509").generateCertificate(bytes.inputStream())
                    sha256Certificate(certificate.encoded)
                }.getOrNull()
            }
            failure = fp == null
            if (fp != null) change(fp)
        }
    }
    val invalid = value.isNotBlank() && fingerprint(value) == null
    OutlinedTextField(value, { failure = false; change(it.take(200)) }, label = { Text(label) },
        placeholder = { Text("SHA-256") }, isError = invalid || failure, maxLines = 4)
    if (invalid || failure) Text("Enter 64 hex digits or select a public X.509 certificate.", color = MaterialTheme.colorScheme.error)
    TextButton({ pick.launch(arrayOf("*/*")) }) { Text("Import public certificate") }
}
