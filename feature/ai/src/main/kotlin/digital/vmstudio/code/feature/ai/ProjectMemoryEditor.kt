package digital.vmstudio.code.feature.ai

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import digital.vmstudio.code.core.ai.background.ProjectMemory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun ProjectMemoryEditor(memory: ProjectMemory, server: String?, folder: String, branch: String?) {
    var editing by remember { mutableStateOf(false) }
    var saved by remember { mutableStateOf<String?>(null) }
    var note by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) {
        try {
            saved = memory.read(server, folder, branch)
        } catch (e: java.io.IOException) {
            problem = "Cannot load project memory. Reopen Run details to retry."
        }
    }
    if (!editing) {
        TextButton(
            enabled = saved != null,
            onClick = { note = saved.orEmpty(); editing = true },
        ) { Text(if (saved.isNullOrEmpty()) "Add project memory" else "Edit project memory") }
    } else {
        OutlinedTextField(
            value = note,
            onValueChange = { if (it.length <= 2000) note = it },
            enabled = !busy,
            modifier = Modifier.fillMaxWidth(),
            label = { Text("Project memory") },
            placeholder = { Text("Build commands, test conventions or decisions to remember") },
            supportingText = { Text("Saved on this device and sent with future tasks for this folder and branch. Keep secrets out. ${note.length}/2000") },
            minLines = 3, maxLines = 7,
        )
        Row {
            Button(enabled = !busy && note.trim() != saved, onClick = {
                busy = true
                scope.launch {
                    try {
                        memory.save(server, folder, branch, note)
                        saved = memory.read(server, folder, branch)
                        editing = false
                        problem = null
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        problem = "Could not save these notes. Please retry."
                    } finally {
                        busy = false
                    }
                }
            }) { Text(if (note.isBlank()) "Delete notes" else "Save") }
            TextButton(enabled = !busy, onClick = { editing = false }) { Text("Cancel") }
        }
    }
    problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
}
