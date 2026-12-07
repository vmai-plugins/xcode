package digital.vmstudio.code.core.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance

data class VmColorOption(
    val hex: String,
    val name: String,
)

/** Shared accent palette and hex color helpers used across Projects, Chats, and Appearance. */
object VmColorPalette {
    val Accents: List<VmColorOption> = listOf(
        VmColorOption("#8957E5", "GitHub Violet"),
        VmColorOption("#10B981", "Terminal Emerald"),
        VmColorOption("#0284C7", "Electric Azure"),
        VmColorOption("#F59E0B", "Android Amber"),
        VmColorOption("#6366F1", "Indigo Glow"),
        VmColorOption("#06B6D4", "Cyber Cyan"),
        VmColorOption("#EC4899", "Electric Pink"),
        VmColorOption("#EF4444", "Crimson Red"),
        VmColorOption("#14B8A6", "Mint Teal"),
        VmColorOption("#F97316", "Sunset Orange"),
    )

    fun parseHexColor(
        hex: String?,
        fallbackSeed: String = "",
        defaultFallbackHex: String? = null,
    ): Color {
        val effectiveHex = hex ?: defaultFallbackHex
        if (!effectiveHex.isNullOrBlank()) {
            try {
                val cleanHex = effectiveHex.trim().removePrefix("#")
                val fullHex = if (cleanHex.length == 6) "FF$cleanHex" else cleanHex
                return Color(fullHex.toLong(16))
            } catch (_: Exception) {
            }
        }
        val index = Math.floorMod(fallbackSeed.hashCode(), Accents.size)
        val fallbackHex = Accents[index].hex.removePrefix("#")
        return Color("FF$fallbackHex".toLong(16))
    }

    fun tryParseHexOrNull(hex: String?): Color? {
        if (hex.isNullOrBlank()) return null
        return try {
            val clean = hex.trim().removePrefix("#")
            val full = if (clean.length == 6) "FF$clean" else clean
            Color(full.toLong(16))
        } catch (_: Exception) {
            null
        }
    }
}

/** Accessible foreground color (dark slate vs light off-white) for a background [Color]. */
fun Color.contrastOnColor(): Color =
    if (luminance() > 0.179f) Color(0xFF111827) else Color(0xFFF3F4F6)
