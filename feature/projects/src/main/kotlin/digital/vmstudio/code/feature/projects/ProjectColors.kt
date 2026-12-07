package digital.vmstudio.code.feature.projects

import androidx.compose.ui.graphics.Color
import digital.vmstudio.code.core.ui.theme.VmColorPalette

object ProjectColors {
    // Dedicated Brand Accents by Project Type
    val BrandGitHub = Color(0xFF8957E5) // GitHub Violet
    val BrandVPS = Color(0xFF10B981)    // Terminal Emerald
    val BrandVMHub = Color(0xFF0284C7)  // Electric Azure
    val BrandLocal = Color(0xFFF59E0B)  // Android Amber
    val BrandDrive = Color(0xFF2563EB)  // Cloud Royal Blue

    val Palette = VmColorPalette.Accents.map { ProjectColorOption(it.hex, it.name) }

    fun colorForCategory(remotePath: String, isLocal: Boolean): Color = when {
        remotePath.startsWith("/github/") -> BrandGitHub
        remotePath.startsWith("/vmhub/") -> BrandVMHub
        remotePath.contains("drive", ignoreCase = true) -> BrandDrive
        isLocal -> BrandLocal
        else -> BrandVPS
    }

    fun parseColor(hex: String?, fallbackSeed: String = "", defaultFallbackHex: String? = null): Color =
        VmColorPalette.parseHexColor(hex, fallbackSeed, defaultFallbackHex)
}

data class ProjectColorOption(
    val hex: String,
    val name: String,
)
