package digital.vmstudio.code.feature.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import digital.vmstudio.code.core.ui.theme.VmTheme

@Composable
fun AiSettingsScreen(
    modifier: Modifier = Modifier,
    onOpenImageStudio: (() -> Unit)? = null,
) {
    val spacing = VmTheme.spacing
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            horizontal = spacing.screenHorizontal,
            vertical = spacing.md,
        ),
        verticalArrangement = Arrangement.spacedBy(spacing.sm),
    ) {
        if (onOpenImageStudio != null) {
            item { TextButton(onClick = onOpenImageStudio) { Text("Open Image Studio") } }
        }
        item { AiSettingsSection() }
    }
}
