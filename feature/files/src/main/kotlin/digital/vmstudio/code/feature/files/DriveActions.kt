package digital.vmstudio.code.feature.files

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.CreateDocument
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import digital.vmstudio.code.core.connectors.drive.DriveCollection

@Composable
internal fun DriveActions(vm: DriveFilesViewModel, openGoogle: (DriveFileRow) -> Unit) {
    val resolver = LocalContext.current.contentResolver
    val csv = rememberLauncherForActivityResult(CreateDocument("text/csv")) { vm.export(it, resolver) }
    val txt = rememberLauncherForActivityResult(CreateDocument("text/plain")) { vm.export(it, resolver) }
    OutlinedTextField(
        value = vm.search, onValueChange = vm::updateSearch,
        modifier = Modifier.fillMaxWidth(), singleLine = true,
        placeholder = { Text(if (vm.canGoUp) "Search this folder" else "Search by name") },
        trailingIcon = {
            if (vm.search.isNotEmpty()) TextButton(onClick = { vm.updateSearch("") }) { Text("Clear") }
        },
        shape = MaterialTheme.shapes.large,
    )
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        DriveCollection.entries.forEach { filter ->
            FilterChip(vm.collection == filter && !vm.canGoUp, { vm.choose(filter) }, { Text(filter.title) })
        }
    }
    if (vm.creating) LinearProgressIndicator(Modifier.fillMaxWidth())
    if (vm.createDialog) {
        var name by rememberSaveable { mutableStateOf("") }
        var sheet by rememberSaveable { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = vm::closeCreate,
            title = { Text("New in " + vm.folderName, maxLines = 2, overflow = TextOverflow.Ellipsis) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(!sheet, { sheet = false }, { Text("Folder") })
                        FilterChip(sheet, { sheet = true }, { Text("Spreadsheet") })
                    }
                    OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true)
                }
            },
            confirmButton = {
                Button({ vm.create(name.trim(), sheet) }, enabled = name.isNotBlank()) { Text("Create") }
            },
            dismissButton = { TextButton(vm::closeCreate) { Text("Cancel") } },
        )
    }
    vm.selected?.let { file ->
        val sheet = file.google?.isSheet == true
        val data = vm.content
        val error = vm.previewError
        AlertDialog(
            onDismissRequest = vm::closePreview,
            title = { Text(file.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    val kind = if (sheet) "First sheet · CSV" else "Document · Plain text"
                    Text(if ((data?.length ?: 0) > 6000) "$kind · Preview truncated" else kind,
                        style = MaterialTheme.typography.labelMedium)
                    when {
                        error != null -> Text(error, color = MaterialTheme.colorScheme.error)
                        data == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                        else -> Text(data.take(6000).ifEmpty { "Empty file" },
                            Modifier.heightIn(max = 300.dp).verticalScroll(rememberScrollState()),
                            fontFamily = if (sheet) FontFamily.Monospace else FontFamily.Default,
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                Button({
                    vm.prepareExport()
                    val name = file.name.replace('/', '_')
                    if (sheet) csv.launch("$name.csv") else txt.launch("$name.txt")
                }, enabled = data != null) { Text(if (sheet) "Save CSV" else "Save TXT") }
            },
            dismissButton = {
                Row {
                    TextButton(vm::closePreview) { Text("Close") }
                    TextButton({ openGoogle(file) }) { Text("Open in Drive") }
                }
            },
        )
    }
}
