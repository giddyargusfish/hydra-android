package io.github.giddyargusfish.hydrang.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.filled.Archive
import androidx.compose.material.icons.filled.Audiotrack
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import io.github.giddyargusfish.hydrang.Categories
import io.github.giddyargusfish.hydrang.ThemeMode

/*
 * Hydra's desktop palette (Windows 11 dialog style: #F0F0F0 chrome, white
 * content surfaces, #0078D7 accent, #CCE8FF selection, hairline grid),
 * re-expressed as a Material 3 colour scheme. Values are the published
 * colours; the code is HydraNG's.
 */

@Immutable
data class HydraColors(
    val chrome: Color,
    val surface: Color,
    val text: Color,
    val dim: Color,
    val grid: Color,
    val border: Color,
    val selection: Color,
    val hover: Color,
    val accent: Color,
    val progress: Color,
    val chunk: Color,
    val chunkTrack: Color,
    val dark: Boolean,
)

val LightHydra = HydraColors(
    chrome = Color(0xFFF0F0F0), surface = Color(0xFFFFFFFF), text = Color(0xFF1A1A1A), dim = Color(0xFF6D6D6D),
    grid = Color(0xFFE5E5E5), border = Color(0xFFADADAD), selection = Color(0xFFCCE8FF), hover = Color(0xFFE5F1FB),
    accent = Color(0xFF0067C0), progress = Color(0xFF3A9E3A), chunk = Color(0xFF3B6FD4), chunkTrack = Color(0xFFDDE6F5), dark = false,
)

val DarkHydra = HydraColors(
    chrome = Color(0xFF2B2B2B), surface = Color(0xFF1E1E1E), text = Color(0xFFFFFFFF), dim = Color(0xFF9D9D9D),
    grid = Color(0xFF3A3A3A), border = Color(0xFF5A5A5A), selection = Color(0xFF264F78), hover = Color(0xFF2D3B48),
    accent = Color(0xFF4CA0E8), progress = Color(0xFF4CB84C), chunk = Color(0xFF5B8BE4), chunkTrack = Color(0xFF2C3545), dark = true,
)

val LocalHydra = staticCompositionLocalOf { LightHydra }

private fun scheme(c: HydraColors): ColorScheme = if (c.dark) {
    darkColorScheme(
        primary = c.accent, onPrimary = Color.White, primaryContainer = c.selection, onPrimaryContainer = c.text,
        secondary = c.accent, secondaryContainer = c.selection, onSecondaryContainer = c.text,
        background = c.chrome, onBackground = c.text, surface = c.surface, onSurface = c.text,
        surfaceVariant = c.chrome, onSurfaceVariant = c.dim, outline = c.border, outlineVariant = c.grid,
        surfaceContainer = c.chrome, surfaceContainerHigh = Color(0xFF333333), surfaceContainerHighest = Color(0xFF3A3A3A),
        surfaceContainerLow = c.surface, surfaceContainerLowest = c.surface,
    )
} else {
    lightColorScheme(
        primary = Color(0xFF0078D7), onPrimary = Color.White, primaryContainer = c.selection, onPrimaryContainer = c.text,
        secondary = c.accent, secondaryContainer = c.selection, onSecondaryContainer = c.text,
        background = c.chrome, onBackground = c.text, surface = c.surface, onSurface = c.text,
        surfaceVariant = c.chrome, onSurfaceVariant = c.dim, outline = c.border, outlineVariant = c.grid,
        surfaceContainer = Color(0xFFF9F9F9), surfaceContainerHigh = Color(0xFFF9F9F9), surfaceContainerHighest = Color(0xFFF3F3F3),
        surfaceContainerLow = c.surface, surfaceContainerLowest = c.surface,
    )
}

@Composable
fun HydraTheme(mode: ThemeMode, content: @Composable () -> Unit) {
    val dark = when (mode) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }
    val colors = if (dark) DarkHydra else LightHydra
    androidx.compose.runtime.CompositionLocalProvider(LocalHydra provides colors) {
        MaterialTheme(
            colorScheme = scheme(colors),
            // Win11 dialogs: small radii.
            shapes = Shapes(
                extraSmall = RoundedCornerShape(2.dp), small = RoundedCornerShape(4.dp), medium = RoundedCornerShape(6.dp),
                large = RoundedCornerShape(8.dp), extraLarge = RoundedCornerShape(10.dp),
            ),
            content = content,
        )
    }
}

/** Toolbar icon tints, in the spirit of the desktop's coloured line icons. */
object ToolTint {
    val add = Color(0xFF2EA56B)
    val resume = Color(0xFF5B7FA6)
    val stop = Color(0xFF7A8794)
    val stopAll = Color(0xFF8A7F74)
    val delete = Color(0xFF7D8590)
    val deleteCompleted = Color(0xFFD6336C)
    val options = Color(0xFFE8833A)
    val scheduler = Color(0xFFE5484D)
    val startQueue = Color(0xFF1E88E5)
    val stopQueue = Color(0xFF6E7C8C)
    val speed = Color(0xFF7B61C9)
}

/** Category icon and colour, as in the desktop tree. */
fun categoryIcon(name: String): Pair<ImageVector, Color> = when (name) {
    "Compressed" -> Icons.Filled.Archive to Color(0xFFC9A227)
    "Documents" -> Icons.Filled.Description to Color(0xFF5B7FA6)
    "Music" -> Icons.Filled.Audiotrack to Color(0xFF3B6FD4)
    Categories.PROGRAMS -> Icons.Filled.Terminal to Color(0xFF4A6DA7)
    "Video" -> Icons.Filled.Movie to Color(0xFF2F3A4A)
    Categories.AI -> Icons.Filled.Hub to Color(0xFF8E5BD6)
    else -> Icons.AutoMirrored.Filled.InsertDriveFile to Color(0xFF7D8590)
}
