// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.designsystem

import android.app.Activity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat

/**
 * CloudBridge identity: "harbour at dusk". Deep ink-blue surfaces, a warm copper accent for the bridge between two
 * worlds, and a sea-glass secondary. Serif display type gives an editorial, calm feel; body text stays sans-serif
 * for legibility. Original palette; it does not borrow from any Apple product.
 */
object CloudBridgePalette {
    val Ink950 = Color(0xFF0B1116)
    val Ink900 = Color(0xFF111A21)
    val Ink850 = Color(0xFF16222B)
    val Ink800 = Color(0xFF1C2A35)
    val Ink700 = Color(0xFF2A3C49)
    val Mist100 = Color(0xFFF4F1EC)
    val Mist200 = Color(0xFFE9E4DC)
    val Mist300 = Color(0xFFD9D2C6)
    val Copper300 = Color(0xFFF0B48A)
    val Copper500 = Color(0xFFC8794A)
    val Copper700 = Color(0xFF8E4B26)
    val SeaGlass300 = Color(0xFFA6D3CC)
    val SeaGlass600 = Color(0xFF3E7F78)
    val Signal = Color(0xFFE5C07B)
    val Alert = Color(0xFFE07A6B)
    val AlertDeep = Color(0xFFA43A2E)
}

private val Dark = darkColorScheme(
    primary = CloudBridgePalette.Copper300,
    onPrimary = Color(0xFF3A1C0A),
    primaryContainer = CloudBridgePalette.Copper700,
    onPrimaryContainer = Color(0xFFFFDCC6),
    secondary = CloudBridgePalette.SeaGlass300,
    onSecondary = Color(0xFF0D2E2A),
    secondaryContainer = Color(0xFF214A45),
    onSecondaryContainer = Color(0xFFC6EEE7),
    tertiary = CloudBridgePalette.Signal,
    onTertiary = Color(0xFF3B2A05),
    background = CloudBridgePalette.Ink950,
    onBackground = CloudBridgePalette.Mist200,
    surface = CloudBridgePalette.Ink950,
    onSurface = CloudBridgePalette.Mist200,
    surfaceVariant = CloudBridgePalette.Ink800,
    onSurfaceVariant = Color(0xFFB8C2C9),
    surfaceContainerLowest = Color(0xFF070C10),
    surfaceContainerLow = CloudBridgePalette.Ink900,
    surfaceContainer = CloudBridgePalette.Ink850,
    surfaceContainerHigh = CloudBridgePalette.Ink800,
    surfaceContainerHighest = CloudBridgePalette.Ink700,
    outline = Color(0xFF5E6E79),
    outlineVariant = Color(0xFF34444F),
    error = CloudBridgePalette.Alert,
    onError = Color(0xFF3D0B05),
)

private val Light = lightColorScheme(
    primary = CloudBridgePalette.Copper700,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFFFDCC6),
    onPrimaryContainer = Color(0xFF331300),
    secondary = CloudBridgePalette.SeaGlass600,
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFC6EEE7),
    onSecondaryContainer = Color(0xFF00201C),
    tertiary = Color(0xFF7A5A00),
    background = CloudBridgePalette.Mist100,
    onBackground = CloudBridgePalette.Ink900,
    surface = CloudBridgePalette.Mist100,
    onSurface = CloudBridgePalette.Ink900,
    surfaceVariant = CloudBridgePalette.Mist200,
    onSurfaceVariant = Color(0xFF46525B),
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFF9F6F1),
    surfaceContainer = CloudBridgePalette.Mist200,
    surfaceContainerHigh = CloudBridgePalette.Mist300,
    surfaceContainerHighest = Color(0xFFCFC7BA),
    outline = Color(0xFF76828B),
    outlineVariant = Color(0xFFC5CBCF),
    error = CloudBridgePalette.AlertDeep,
    onError = Color.White,
)

private val Display = FontFamily.Serif
private val Body = FontFamily.SansSerif

val CloudBridgeTypography = Typography(
    // Display sizes are used for the cover-to-inner "hero" moments (empty viewer pane, dashboard on DeX).
    displayLarge = TextStyle(fontFamily = Display, fontWeight = FontWeight.Normal, fontSize = 52.sp, lineHeight = 58.sp, letterSpacing = (-1).sp),
    displayMedium = TextStyle(fontFamily = Display, fontWeight = FontWeight.Normal, fontSize = 44.sp, lineHeight = 50.sp, letterSpacing = (-0.75).sp),
    displaySmall =TextStyle(fontFamily = Display, fontWeight = FontWeight.Normal, fontSize = 36.sp, lineHeight = 42.sp, letterSpacing = (-0.5).sp),
    headlineLarge = TextStyle(fontFamily = Display, fontWeight = FontWeight.Normal, fontSize = 32.sp, lineHeight = 38.sp, letterSpacing = (-0.25).sp),
    headlineMedium = TextStyle(fontFamily = Display, fontWeight = FontWeight.Normal, fontSize = 26.sp, lineHeight = 32.sp),
    headlineSmall = TextStyle(fontFamily = Display, fontWeight = FontWeight.Normal, fontSize = 22.sp, lineHeight = 28.sp),
    titleLarge = TextStyle(fontFamily = Body, fontWeight = FontWeight.SemiBold, fontSize = 20.sp, lineHeight = 26.sp),
    titleMedium = TextStyle(fontFamily = Body, fontWeight = FontWeight.SemiBold, fontSize = 16.sp, lineHeight = 22.sp, letterSpacing = 0.1.sp),
    titleSmall = TextStyle(fontFamily = Body, fontWeight = FontWeight.Medium, fontSize = 14.sp, lineHeight = 20.sp, letterSpacing = 0.1.sp),
    bodyLarge = TextStyle(fontFamily = Body, fontSize = 16.sp, lineHeight = 24.sp),
    bodyMedium = TextStyle(fontFamily = Body, fontSize = 14.sp, lineHeight = 20.sp),
    bodySmall = TextStyle(fontFamily = Body, fontSize = 12.sp, lineHeight = 16.sp),
    labelLarge = TextStyle(fontFamily = Body, fontWeight = FontWeight.Medium, fontSize = 14.sp, lineHeight = 20.sp, letterSpacing = 0.2.sp),
    labelMedium = TextStyle(fontFamily = Body, fontWeight = FontWeight.Medium, fontSize = 12.sp, lineHeight = 16.sp, letterSpacing = 0.6.sp),
    labelSmall = TextStyle(fontFamily = Body, fontWeight = FontWeight.Medium, fontSize = 11.sp, lineHeight = 16.sp, letterSpacing = 0.8.sp),
)

val CloudBridgeShapes = Shapes(
    extraSmall = androidx.compose.foundation.shape.RoundedCornerShape(6.dp),
    small = androidx.compose.foundation.shape.RoundedCornerShape(10.dp),
    medium = androidx.compose.foundation.shape.RoundedCornerShape(18.dp),
    large = androidx.compose.foundation.shape.RoundedCornerShape(28.dp),
    extraLarge = androidx.compose.foundation.shape.RoundedCornerShape(36.dp),
)

fun cloudBridgeColorScheme(dark: Boolean): ColorScheme = if (dark) Dark else Light

/**
 * App theme. [reducedMotion] (the system "Remove animations" preference, see [rememberSystemReducedMotion]) is
 * published through [LocalReducedMotion] so every [MotionScheme] and shared element honours it.
 */
@Composable
fun CloudBridgeTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    reducedMotion: Boolean = false,
    content: @Composable () -> Unit,
) {
    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window ?: return@SideEffect
            val controller = WindowCompat.getInsetsController(window, view)
            controller.isAppearanceLightStatusBars = !darkTheme
            controller.isAppearanceLightNavigationBars = !darkTheme
        }
    }
    CompositionLocalProvider(LocalReducedMotion provides reducedMotion) {
        MaterialTheme(
            colorScheme = cloudBridgeColorScheme(darkTheme),
            typography = CloudBridgeTypography,
            shapes = CloudBridgeShapes,
            content = content,
        )
    }
}

/** The darkroom variant of the scheme: surfaces that hold photos (viewer, tabletop deck) are always dark. */
private val Stage = Dark.copy(
    background = PhotoStage.background,
    surface = PhotoStage.background,
    surfaceContainerLowest = PhotoStage.background,
    surfaceContainerLow = PhotoStage.deck,
    surfaceContainer = PhotoStage.deck,
    surfaceContainerHigh = PhotoStage.deckRaised,
    surfaceContainerHighest = PhotoStage.deckRaised,
    onBackground = PhotoStage.onStage,
    onSurface = PhotoStage.onStage,
    onSurfaceVariant = PhotoStage.onStageMuted,
    outlineVariant = PhotoStage.hairline,
)

/** Wraps photo-holding surfaces so they stay dark and neutral in the light theme too. */
@Composable
fun PhotoStageTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = Stage, typography = CloudBridgeTypography, shapes = CloudBridgeShapes, content = content)
}
