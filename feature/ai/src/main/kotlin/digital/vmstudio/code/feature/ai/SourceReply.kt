package digital.vmstudio.code.feature.ai

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember

private val kotlinStart = Regex("""^(?:package\s+[\w.]+|import\s+[\w.]+|(?:(?:private|internal|public|override|suspend|data)\s+)*(?:fun|class|object|interface)\s+\w+)""")

internal fun isLongSourceReply(text: String): Boolean {
    val sample = text.take(4096).trimStart()
    return sample.length >= 600 && sample.count { it == '\n' } >= 10 &&
        kotlinStart.containsMatchIn(sample) && ('{' in sample || "\nimport " in sample)
}

@Composable
internal fun SourceReply(id: String, text: String, content: @Composable () -> Unit) {
    if (!isLongSourceReply(text)) {
        content()
        return
    }
    val expanded = remember(id) { mutableStateOf(false) }
    androidx.compose.foundation.layout.Column {
        TextButton(onClick = { expanded.value = !expanded.value }) {
            Text(if (expanded.value) "Hide source code" else "Show source code")
        }
        if (expanded.value) content()
    }
}
