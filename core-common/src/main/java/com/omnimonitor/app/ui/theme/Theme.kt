package com.omnimonitor.app.ui.theme

import android.os.Build
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.spring
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.omnimonitor.app.core.datastore.OmniThemeMode

object OmniColors {
    // Light — Crisp Instrument Paper
    val LightBackground = Color(0xFFF7F8FA)
    val LightSurface = Color(0xFFFFFFFF)
    val LightSurfaceVariant = Color(0xFFEEF1F5)
    val LightOnSurface = Color(0xFF111418)
    val LightOnSurfaceVariant = Color(0xFF56606D)
    val LightOutline = Color(0xFFD0D7E0)
    val LightPrimary = Color(0xFF0A66C2)
    val LightPrimaryContainer = Color(0xFFD7E8FF)
    val LightOnPrimaryContainer = Color(0xFF062E59)

    // Charcoal Dark — Default Dark (#0F1114)
    val CharcoalBackground = Color(0xFF0F1114)
    val CharcoalSurface = Color(0xFF161A20)
    val CharcoalSurfaceVariant = Color(0xFF1E242D)
    val CharcoalOnSurface = Color(0xFFE6E8EB)
    val CharcoalOnSurfaceVariant = Color(0xFF9BA5B4)
    val CharcoalOutline = Color(0xFF2D3542)
    val CharcoalPrimary = Color(0xFF7EC2FF)
    val CharcoalPrimaryContainer = Color(0xFF10395E)
    val CharcoalOnPrimaryContainer = Color(0xFFD1E8FF)

    // AMOLED Dark — Opt-in True Black (#000000) with softened #E6E8EB ink
    val AmoledBackground = Color(0xFF000000)
    val AmoledSurface = Color(0xFF0B0D10)
    val AmoledSurfaceVariant = Color(0xFF14181E)
    val AmoledOnSurface = Color(0xFFE6E8EB)
    val AmoledOnSurfaceVariant = Color(0xFF95A0AF)
    val AmoledOutline = Color(0xFF242A33)
}

@Immutable
data class OmniSemanticColors(
    val good: Color,
    val goodContainer: Color,
    val warning: Color,
    val warningContainer: Color,
    val critical: Color,
    val criticalContainer: Color,
    val info: Color,
    val infoContainer: Color,
    val accentMuted: Color
)

private val LightSemanticColors = OmniSemanticColors(
    good = Color(0xFF0F6E3F),
    goodContainer = Color(0xFFDDF5E7),
    warning = Color(0xFF8F5200),
    warningContainer = Color(0xFFFFECCC),
    critical = Color(0xFFB3282A),
    criticalContainer = Color(0xFFFFE0DF),
    info = Color(0xFF0A66C2),
    infoContainer = Color(0xFFDCEBFF),
    accentMuted = Color(0xFF5E6D80)
)

private val DarkSemanticColors = OmniSemanticColors(
    good = Color(0xFF52D18A),
    goodContainer = Color(0xFF113823),
    warning = Color(0xFFF3B24D),
    warningContainer = Color(0xFF3E2B0C),
    critical = Color(0xFFFF7A78),
    criticalContainer = Color(0xFF471616),
    info = Color(0xFF7EC2FF),
    infoContainer = Color(0xFF11304E),
    accentMuted = Color(0xFF8B97A8)
)

val LocalOmniSemanticColors = staticCompositionLocalOf { DarkSemanticColors }

object OmniMotion {
    val spatialSpring: SpringSpec<Float> = spring(dampingRatio = 0.8f, stiffness = 380f)
    val spatialSizeSpring: SpringSpec<IntSize> = spring(dampingRatio = 0.8f, stiffness = 380f)
    val effectsSpring: SpringSpec<Float> = spring(dampingRatio = 1.0f, stiffness = 500f)
}

val OmniShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(28.dp)
)

val OmniType = Typography(
    displaySmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 32.sp,
        lineHeight = 38.sp,
        fontFeatureSettings = "tnum"
    ),
    headlineMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 26.sp,
        lineHeight = 32.sp,
        fontFeatureSettings = "tnum"
    ),
    headlineSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 22.sp,
        lineHeight = 28.sp,
        fontFeatureSettings = "tnum"
    ),
    titleLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 19.sp,
        lineHeight = 25.sp,
        fontFeatureSettings = "tnum"
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 16.sp,
        lineHeight = 22.sp,
        fontFeatureSettings = "tnum"
    ),
    titleSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        fontFeatureSettings = "tnum"
    ),
    bodyLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 15.sp,
        lineHeight = 22.sp,
        fontFeatureSettings = "tnum"
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 13.5.sp,
        lineHeight = 19.sp,
        fontFeatureSettings = "tnum"
    ),
    bodySmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        fontFeatureSettings = "tnum"
    ),
    labelLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        fontFeatureSettings = "tnum"
    ),
    labelMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 11.5.sp,
        lineHeight = 16.sp,
        fontFeatureSettings = "tnum"
    ),
    labelSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 10.5.sp,
        lineHeight = 14.sp,
        fontFeatureSettings = "tnum"
    )
)

private val LightColors = lightColorScheme(
    primary = OmniColors.LightPrimary,
    onPrimary = Color.White,
    primaryContainer = OmniColors.LightPrimaryContainer,
    onPrimaryContainer = OmniColors.LightOnPrimaryContainer,
    secondary = Color(0xFF455A70),
    tertiary = Color(0xFF63547C),
    secondaryContainer = Color(0xFFD9E4F0),
    onSecondaryContainer = Color(0xFF1D2F42),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFFFFFFF),
    surfaceContainer = Color(0xFFF7F8FA),
    surfaceContainerHigh = Color(0xFFFFFFFF),
    surfaceContainerHighest = Color(0xFFEEF1F5),
    background = OmniColors.LightBackground,
    onBackground = OmniColors.LightOnSurface,
    surface = OmniColors.LightSurface,
    onSurface = OmniColors.LightOnSurface,
    surfaceVariant = OmniColors.LightSurfaceVariant,
    onSurfaceVariant = OmniColors.LightOnSurfaceVariant,
    outline = OmniColors.LightOutline,
    outlineVariant = OmniColors.LightOutline
)

private val CharcoalDarkColors = darkColorScheme(
    primary = OmniColors.CharcoalPrimary,
    onPrimary = Color(0xFF002442),
    primaryContainer = OmniColors.CharcoalPrimaryContainer,
    onPrimaryContainer = OmniColors.CharcoalOnPrimaryContainer,
    secondary = Color(0xFFB3C5D8),
    tertiary = Color(0xFFCBBEE6),
    secondaryContainer = Color(0xFF26374A),
    onSecondaryContainer = Color(0xFFD5E3F3),
    surfaceContainerLowest = Color(0xFF0F1114),
    surfaceContainerLow = Color(0xFF161A20),
    surfaceContainer = Color(0xFF161A20),
    surfaceContainerHigh = Color(0xFF1A1F27),
    surfaceContainerHighest = Color(0xFF1E242D),
    background = OmniColors.CharcoalBackground,
    onBackground = OmniColors.CharcoalOnSurface,
    surface = OmniColors.CharcoalSurface,
    onSurface = OmniColors.CharcoalOnSurface,
    surfaceVariant = OmniColors.CharcoalSurfaceVariant,
    onSurfaceVariant = OmniColors.CharcoalOnSurfaceVariant,
    outline = OmniColors.CharcoalOutline,
    outlineVariant = OmniColors.CharcoalOutline
)

private val AmoledDarkColors = darkColorScheme(
    primary = OmniColors.CharcoalPrimary,
    onPrimary = Color(0xFF002442),
    primaryContainer = OmniColors.CharcoalPrimaryContainer,
    onPrimaryContainer = OmniColors.CharcoalOnPrimaryContainer,
    secondary = Color(0xFFB3C5D8),
    tertiary = Color(0xFFCBBEE6),
    secondaryContainer = Color(0xFF1C2B3B),
    onSecondaryContainer = Color(0xFFD5E3F3),
    surfaceContainerLowest = Color(0xFF000000),
    surfaceContainerLow = Color(0xFF0B0D10),
    surfaceContainer = Color(0xFF0B0D10),
    surfaceContainerHigh = Color(0xFF10141A),
    surfaceContainerHighest = Color(0xFF14181E),
    background = OmniColors.AmoledBackground,
    onBackground = OmniColors.AmoledOnSurface,
    surface = OmniColors.AmoledSurface,
    onSurface = OmniColors.AmoledOnSurface,
    surfaceVariant = OmniColors.AmoledSurfaceVariant,
    onSurfaceVariant = OmniColors.AmoledOnSurfaceVariant,
    outline = OmniColors.AmoledOutline,
    outlineVariant = OmniColors.AmoledOutline
)

@Composable
fun OmniMonitorTheme(
    themeMode: OmniThemeMode = OmniThemeMode.CHARCOAL_DARK,
    useDynamicColor: Boolean = false,
    content: @Composable () -> Unit
) {
    val systemDark = isSystemInDarkTheme()
    val useDark = when (themeMode) {
        OmniThemeMode.SYSTEM -> systemDark
        OmniThemeMode.LIGHT -> false
        OmniThemeMode.CHARCOAL_DARK, OmniThemeMode.AMOLED_DARK -> true
    }

    val context = LocalContext.current
    val baseScheme = when {
        useDynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            val dyn = if (useDark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
            if (themeMode == OmniThemeMode.AMOLED_DARK) {
                dyn.copy(
                    background = OmniColors.AmoledBackground,
                    surface = OmniColors.AmoledSurface,
                    surfaceVariant = OmniColors.AmoledSurfaceVariant,
                    onSurface = OmniColors.AmoledOnSurface
                )
            } else {
                dyn
            }
        }
        themeMode == OmniThemeMode.AMOLED_DARK -> AmoledDarkColors
        useDark -> CharcoalDarkColors
        else -> LightColors
    }

    val semantic = if (useDark) DarkSemanticColors else LightSemanticColors
    val view = androidx.compose.ui.platform.LocalView.current
    if (!view.isInEditMode) {
        androidx.compose.runtime.SideEffect {
            val window = (view.context as? android.app.Activity)?.window
            if (window != null) {
                val controller = androidx.core.view.WindowCompat.getInsetsController(window, view)
                controller.isAppearanceLightStatusBars = !useDark
                controller.isAppearanceLightNavigationBars = !useDark
            }
        }
    }

    CompositionLocalProvider(LocalOmniSemanticColors provides semantic) {
        MaterialTheme(
            colorScheme = baseScheme,
            typography = OmniType,
            shapes = OmniShapes,
            content = content
        )
    }
}
