package digital.vmstudio.code.feature.ai

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import digital.vmstudio.code.core.ai.omniroute.OmniRouteModels
import digital.vmstudio.code.core.ui.theme.VmTheme

private val WHITESPACE_REGEX = Regex("\\s+")

/**
 * The chip's text. The provider prefix stays visible (`cl/…` vs `agy/…`
 * matters — stripped ids are rejected with 404 by some pools), and long
 * ids middle-elide so both ends remain readable.
 */
internal fun modelChipLabel(selectedModel: String): String {
    val id = selectedModel.trim()
    if (id.isEmpty()) return "Select model"
    if (id.length <= 20) return id
    val prefix = id.substringBefore('/', "")
    val tail = id.substringAfterLast('/').ifBlank { id }
    val head = if (prefix.isNotEmpty() && tail != id) "$prefix/" else ""
    val budget = (20 - head.length - 1).coerceAtLeast(6)
    val shownTail = if (tail.length > budget) tail.takeLast(budget) else tail
    return "$head…$shownTail"
}

/** Compact context-window suffix for the chip, e.g. `1M ctx`, `128K ctx`. */
internal fun contextChipSuffix(tokens: Int): String = when {
    tokens >= 1_000_000 -> "${tokens / 1_000_000}M ctx"
    tokens >= 1_000 -> "${tokens / 1_000}K ctx"
    tokens > 0 -> "$tokens ctx"
    else -> ""
}

/**
 * Models whose id contains every word of [query], in any order and any case.
 * An id that starts with the first word comes first, so "gem" finds `gemini-…` before `…-gemma`.
 */
internal fun filterModels(ids: List<String>, query: String): List<String> {
    val words = query.trim().lowercase().split(WHITESPACE_REGEX).filter { it.isNotEmpty() }
    if (words.isEmpty()) return ids
    val matches = ids.filter { id -> words.all { id.lowercase().contains(it) } }
    return matches.sortedBy { id ->
        if (id.substringAfterLast('/').lowercase().startsWith(words.first())) 0 else 1
    }
}

/** Groups `vendor/model` ids under their vendor; ids without a vendor share one unnamed group. */
internal fun groupModels(ids: List<String>): List<Pair<String?, List<String>>> {
    if (ids.none { '/' in it }) return listOf(null to ids)
    return ids.groupBy { id -> id.substringBefore('/', "").ifEmpty { "other" } }
        .toList()
        .sortedBy { (vendor, _) -> vendor }
}

/** The chip in the composer; opens a searchable sheet of every model the user can pick. */
@Composable
internal fun ModelPicker(
    selectedModel: String,
    omniModels: OmniRouteModels,
    isSyncing: Boolean,
    enabled: Boolean,
    onModelChange: (String) -> Unit,
    onSync: () -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    val chipSuffix = buildList {
        if (selectedModel in omniModels.freeIds) add("FREE")
        omniModels.contextLimits[selectedModel]
            ?.let { contextChipSuffix(it) }
            ?.takeIf(String::isNotEmpty)
            ?.let { add(it) }
    }.joinToString(" · ")
    ComposerChip(
        label = if (chipSuffix.isBlank()) modelChipLabel(selectedModel) else "${modelChipLabel(selectedModel)} · $chipSuffix",
        enabled = enabled,
        onClick = { open = true },
    )
    if (open) {
        ModelPickerSheet(
            selectedModel = selectedModel,
            omniModels = omniModels,
            isSyncing = isSyncing,
            onPick = {
                onModelChange(it)
                open = false
            },
            onSync = onSync,
            onDismiss = { open = false },
        )
    }
}

/** What the picker lists: Smart Auto routes, only Free gateway models, or All models. */
internal enum class ModelFilter { SMART, FREE, ALL }

private val SMART_COMBO_IDS = setOf("opus", "opus-nvidia", "Kimi Coding")

internal fun isSmartRouteModel(id: String): Boolean =
    id.startsWith("auto/") || id in SMART_COMBO_IDS

internal fun smartRouteDescription(id: String): String? = when (id) {
    "auto/best-coding" -> "Smart Router · Best coding model with live failover"
    "auto/coding:free" -> "Smart Router · 100% free coding model with tool execution"
    "auto/best-free" -> "Smart Router · Free general model (auto-routes tools to coding:free)"
    "auto/best-reasoning" -> "Smart Router · Deep reasoning & architecture"
    "auto/best-fast" -> "Smart Router · Ultra-low latency instant responses"
    "auto/best-vision" -> "Smart Router · Multimodal vision & UI analysis"
    "auto/best-chat" -> "Smart Router · General engineering chat"
    "auto/best-coding-fast" -> "Smart Router · Fast code edits & completions"
    "auto/pro-coding" -> "Smart Router · Pro-tier coding cluster"
    "auto/pro-reasoning" -> "Smart Router · Pro-tier deep reasoning cluster"
    "opus" -> "Combo · Claude Opus 4.6 Thinking -> Sonnet 4.6 -> Nemotron 120B"
    "opus-nvidia" -> "Combo · Nemotron 120B -> Qwen 3.8 27B -> Codestral"
    "Kimi Coding" -> "Combo · Codestral Latest -> Qwen 3.8 27B -> GPT-OSS 120B"
    else -> null
}

/** The gateway ids a filter keeps, after the search. */
internal fun visibleGatewayModels(
    ids: List<String>,
    freeIds: Set<String>,
    query: String,
    filter: ModelFilter,
): List<String> = when (filter) {
    ModelFilter.SMART -> filterModels(ids.filter(::isSmartRouteModel), query)
    ModelFilter.FREE -> filterModels(ids.filter { it in freeIds }, query)
    ModelFilter.ALL -> filterModels(ids, query)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ModelPickerSheet(
    selectedModel: String,
    omniModels: OmniRouteModels,
    isSyncing: Boolean,
    onPick: (String) -> Unit,
    onSync: () -> Unit,
    onDismiss: () -> Unit,
) {
    var query by remember { mutableStateOf("") }
    val initialTab = remember {
        when {
            selectedModel in omniModels.freeIds && !selectedModel.startsWith("auto/best-coding") -> ModelFilter.FREE
            isSmartRouteModel(selectedModel) -> ModelFilter.SMART
            omniModels.freeIds.isNotEmpty() -> ModelFilter.FREE
            else -> ModelFilter.ALL
        }
    }
    var filter by remember { mutableStateOf(initialTab) }

    // Only sync if model catalog has never synced before
    androidx.compose.runtime.LaunchedEffect(Unit) {
        if (omniModels.isConfigured && !isSyncing && omniModels.syncedAtMillis == 0L && omniModels.ids.isEmpty()) {
            onSync()
        }
    }

    val effectiveFilter = if (query.isNotBlank() && filter == ModelFilter.SMART) ModelFilter.ALL else filter
    val groups = remember(omniModels.ids, omniModels.freeIds, query, effectiveFilter) {
        groupModels(visibleGatewayModels(omniModels.ids, omniModels.freeIds, query, effectiveFilter))
            .sortedBy { (vendor, _) ->
                when (vendor) {
                    "auto" -> "00_auto"
                    "other" -> "01_combos"
                    "antigravity", "agy" -> "02_$vendor"
                    "groq", "g4f-groq" -> "03_$vendor"
                    else -> "10_${vendor.orEmpty()}"
                }
            }
    }
    val smartCount = remember(omniModels.ids) { omniModels.ids.count(::isSmartRouteModel) }
    val freeCount = remember(omniModels.ids, omniModels.freeIds) {
        omniModels.ids.count { it in omniModels.freeIds }
    }
    val nothing = groups.all { it.second.isEmpty() }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(modifier = Modifier.padding(horizontal = 16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("OmniRoute AI Models", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    Text(
                        text = omniSectionTitle(omniModels, isSyncing),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                SyncButton(omniModels.isConfigured, isSyncing, onSync)
            }
            SearchField(query = query, onQueryChange = { query = it })
            FilterRow(
                filter = filter,
                smartCount = smartCount,
                freeCount = freeCount,
                allCount = omniModels.ids.size,
                onFilter = { filter = it },
            )
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 200.dp, max = 560.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                groups.forEach { (vendor, ids) ->
                    if (ids.isEmpty()) return@forEach
                    val headerTitle = when (vendor) {
                        "auto" -> "Smart Auto Routers"
                        "other" -> "Curated Failover Combos"
                        null -> "OmniRoute"
                        else -> vendor
                    }
                    item(key = "header-$vendor") { SectionLabel(headerTitle) }
                    items(ids, key = { "omni-$it" }) { id ->
                        val isSmart = isSmartRouteModel(id)
                        val isReasoning = id.contains("reasoning", ignoreCase = true) || id.contains("opus", ignoreCase = true)
                        val isFast = id.contains("fast", ignoreCase = true)
                        ModelRow(
                            title = id.substringAfterLast('/'),
                            subtitle = smartRouteDescription(id) ?: id.takeIf { '/' in it },
                            vendor = vendor ?: id,
                            selected = id == selectedModel,
                            free = id in omniModels.freeIds,
                            isSmart = isSmart,
                            isReasoning = isReasoning,
                            isFast = isFast,
                        ) { onPick(id) }
                    }
                }
                if (nothing) item(key = "empty") { EmptyHint(query, omniModels, filter) }
            }
        }
    }
}

@Composable
private fun FilterRow(
    filter: ModelFilter,
    smartCount: Int,
    freeCount: Int,
    allCount: Int,
    onFilter: (ModelFilter) -> Unit,
) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.padding(bottom = 6.dp),
    ) {
        FilterChip(
            selected = filter == ModelFilter.SMART,
            onClick = { onFilter(ModelFilter.SMART) },
            label = { Text(if (smartCount > 0) "Smart · $smartCount" else "Smart") },
        )
        FilterChip(
            selected = filter == ModelFilter.FREE,
            onClick = { onFilter(ModelFilter.FREE) },
            label = { Text(if (freeCount > 0) "Free · $freeCount" else "Free") },
            leadingIcon = {
                Icon(Icons.Default.Bolt, contentDescription = null, modifier = Modifier.size(16.dp))
            },
            colors = FilterChipDefaults.filterChipColors(
                selectedContainerColor = VmTheme.colors.successContainer,
                selectedLabelColor = VmTheme.colors.onSuccessContainer,
                selectedLeadingIconColor = VmTheme.colors.onSuccessContainer,
            ),
        )
        FilterChip(
            selected = filter == ModelFilter.ALL,
            onClick = { onFilter(ModelFilter.ALL) },
            label = { Text(if (allCount > 0) "All · $allCount" else "All") },
        )
    }
}

@Composable
private fun SyncButton(configured: Boolean, isSyncing: Boolean, onSync: () -> Unit) {
    if (isSyncing) {
        CircularProgressIndicator(modifier = Modifier.padding(12.dp).size(20.dp), strokeWidth = 2.dp)
    } else {
        IconButton(onClick = onSync, enabled = configured) {
            Icon(Icons.Default.Refresh, contentDescription = "Sync models now")
        }
    }
}

@Composable
private fun SearchField(query: String, onQueryChange: (String) -> Unit) {
    TextField(
        value = query,
        onValueChange = onQueryChange,
        singleLine = true,
        placeholder = { Text("Search models") },
        leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
        trailingIcon = {
            if (query.isNotEmpty()) {
                IconButton(onClick = { onQueryChange("") }) {
                    Icon(Icons.Default.Close, contentDescription = "Clear search")
                }
            }
        },
        shape = RoundedCornerShape(24.dp),
        colors = TextFieldDefaults.colors(
            focusedIndicatorColor = Color.Transparent,
            unfocusedIndicatorColor = Color.Transparent,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
    )
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text = text.uppercase(),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 14.dp, bottom = 4.dp, start = 8.dp),
    )
}

/** A round badge with the provider's initial, tinted per provider so a long list scans by colour. */
@Composable
private fun ProviderAvatar(vendor: String) {
    val palette = listOf(
        MaterialTheme.colorScheme.primaryContainer to MaterialTheme.colorScheme.onPrimaryContainer,
        MaterialTheme.colorScheme.secondaryContainer to MaterialTheme.colorScheme.onSecondaryContainer,
        MaterialTheme.colorScheme.tertiaryContainer to MaterialTheme.colorScheme.onTertiaryContainer,
        VmTheme.colors.infoContainer to VmTheme.colors.onInfoContainer,
        VmTheme.colors.agentContainer to VmTheme.colors.onAgentContainer,
    )
    val (background, foreground) = palette[(vendor.lowercase().hashCode() and Int.MAX_VALUE) % palette.size]
    Box(
        modifier = Modifier
            .size(32.dp)
            .clip(CircleShape)
            .background(background),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = vendor.firstOrNull { it.isLetterOrDigit() }?.uppercase() ?: "?",
            style = MaterialTheme.typography.labelLarge,
            color = foreground,
        )
    }
}

@Composable
private fun FreeBadge() {
    Text(
        text = "FREE",
        style = MaterialTheme.typography.labelSmall,
        color = VmTheme.colors.onSuccessContainer,
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(VmTheme.colors.successContainer)
            .padding(horizontal = 6.dp, vertical = 2.dp),
    )
}

@Composable
private fun CapabilityBadge(text: String, background: Color, foreground: Color) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.Bold,
        color = foreground,
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(background)
            .padding(horizontal = 6.dp, vertical = 2.dp),
    )
}

@Composable
private fun ModelRow(
    title: String,
    subtitle: String?,
    vendor: String,
    selected: Boolean,
    free: Boolean,
    isSmart: Boolean = false,
    isReasoning: Boolean = false,
    isFast: Boolean = false,
    onClick: () -> Unit,
) {
    val background = if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(background)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ProviderAvatar(vendor)
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (subtitle != null) {
                Text(
                    text = subtitle,
                    style = VmTheme.code.mono.copy(fontSize = MaterialTheme.typography.bodySmall.fontSize),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.widthIn(max = 320.dp),
                )
            }
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (free) FreeBadge()
            if (isSmart) CapabilityBadge("SMART", MaterialTheme.colorScheme.primaryContainer, MaterialTheme.colorScheme.onPrimaryContainer)
            else if (isReasoning) CapabilityBadge("THINK", MaterialTheme.colorScheme.tertiaryContainer, MaterialTheme.colorScheme.onTertiaryContainer)
            else if (isFast) CapabilityBadge("FAST", MaterialTheme.colorScheme.secondaryContainer, MaterialTheme.colorScheme.onSecondaryContainer)
        }
        if (selected) {
            Icon(
                imageVector = Icons.Default.Check,
                contentDescription = "Selected",
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

@Composable
private fun EmptyHint(query: String, omniModels: OmniRouteModels, filter: ModelFilter) {
    val text = when {
        query.isNotBlank() -> "No model matches “${query.trim()}”."
        filter == ModelFilter.FREE && omniModels.ids.isNotEmpty() ->
            "The gateway marks none of its models as free. Tap All to see every model."
        !omniModels.isConfigured -> "Set the gateway URL and key in Settings to see its models."
        else -> "No models yet. Tap the refresh button to sync."
    }
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(16.dp),
    )
}

internal fun omniSectionTitle(models: OmniRouteModels, isSyncing: Boolean): String = when {
    isSyncing -> "OmniRoute · syncing…"
    !models.isConfigured -> "OmniRoute · not set up"
    models.syncedAtMillis == 0L -> "OmniRoute · not synced yet"
    else -> buildString {
        append("OmniRoute · ${models.ids.size} models")
        if (models.freeIds.isNotEmpty()) append(", ${models.freeIds.size} free")
        append(" · synced ${relativeAge(models.syncedAtMillis)}")
    }
}

private fun relativeAge(millis: Long): String {
    val minutes = (System.currentTimeMillis() - millis) / MILLIS_PER_MINUTE
    return when {
        minutes < 1 -> "just now"
        minutes < MINUTES_PER_HOUR -> "$minutes min ago"
        else -> "${minutes / MINUTES_PER_HOUR} h ago"
    }
}

private const val MILLIS_PER_MINUTE = 60_000L
private const val MINUTES_PER_HOUR = 60L
