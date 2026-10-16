package dev.sago.app.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/*
 * Rams Receiver: warm grey enamel (light) and anthracite (dark), one orange key, a green lamp
 * that lights only while the internet is in use. Values come from design/mockups/conversation.html.
 */

private val Light = lightColorScheme(
    primary = Color(0xFFEC671D),
    onPrimary = Color(0xFF1E1306),
    primaryContainer = Color(0xFFFFDBC9),
    onPrimaryContainer = Color(0xFF341100),
    inversePrimary = Color(0xFFFF9A5C),
    secondary = Color(0xFF55534E),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFD2CEC5),
    onSecondaryContainer = Color(0xFF21201D),
    tertiary = Color(0xFF3A9B49),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFBDEFC0),
    onTertiaryContainer = Color(0xFF002106),
    background = Color(0xFFE7E4DD),
    onBackground = Color(0xFF21201D),
    surface = Color(0xFFE7E4DD),
    onSurface = Color(0xFF21201D),
    surfaceVariant = Color(0xFFDCD8D0),
    onSurfaceVariant = Color(0xFF55534E),
    surfaceTint = Color(0xFFE7E4DD),
    surfaceBright = Color(0xFFEEEBE5),
    surfaceDim = Color(0xFFD6D2C9),
    surfaceContainerLowest = Color(0xFFF3F1EC),
    surfaceContainerLow = Color(0xFFEEEBE5),
    surfaceContainer = Color(0xFFDCD8D0),
    surfaceContainerHigh = Color(0xFFD6D2C9),
    surfaceContainerHighest = Color(0xFFD2CEC5),
    inverseSurface = Color(0xFF21201D),
    inverseOnSurface = Color(0xFFE7E4DD),
    outline = Color(0xFF8D8981),
    outlineVariant = Color(0xFFC3BEB4),
    error = Color(0xFFB3261E),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFF9DEDC),
    onErrorContainer = Color(0xFF410E0B),
    scrim = Color(0xFF000000),
)

private val Dark = darkColorScheme(
    primary = Color(0xFFF27A2E),
    onPrimary = Color(0xFF1C0F04),
    primaryContainer = Color(0xFF6B2E00),
    onPrimaryContainer = Color(0xFFFFDBC9),
    inversePrimary = Color(0xFFB44A0C),
    secondary = Color(0xFFA9A59C),
    onSecondary = Color(0xFF1C1C1B),
    secondaryContainer = Color(0xFF33332F),
    onSecondaryContainer = Color(0xFFECE9E2),
    tertiary = Color(0xFF5CC56A),
    onTertiary = Color(0xFF00390C),
    tertiaryContainer = Color(0xFF005316),
    onTertiaryContainer = Color(0xFFBDEFC0),
    background = Color(0xFF1C1C1B),
    onBackground = Color(0xFFECE9E2),
    surface = Color(0xFF1C1C1B),
    onSurface = Color(0xFFECE9E2),
    surfaceVariant = Color(0xFF292927),
    onSurfaceVariant = Color(0xFFA9A59C),
    surfaceTint = Color(0xFF1C1C1B),
    surfaceBright = Color(0xFF33332F),
    surfaceDim = Color(0xFF161615),
    surfaceContainerLowest = Color(0xFF161615),
    surfaceContainerLow = Color(0xFF252524),
    surfaceContainer = Color(0xFF292927),
    surfaceContainerHigh = Color(0xFF2F2F2D),
    surfaceContainerHighest = Color(0xFF33332F),
    inverseSurface = Color(0xFFECE9E2),
    inverseOnSurface = Color(0xFF1C1C1B),
    outline = Color(0xFF7A776F),
    outlineVariant = Color(0xFF393835),
    error = Color(0xFFF2B8B5),
    onError = Color(0xFF601410),
    errorContainer = Color(0xFF8C1D18),
    onErrorContainer = Color(0xFFF9DEDC),
    scrim = Color(0xFF000000),
)

/**
 * Sago roles Material has no slot for: the grille's holes, the lamp at rest, and the mark drawn on a
 * camera picture (a light ring with a dark rim, the same in both themes, as it sits on the picture).
 */
@Immutable
data class SagoColors(
    val hole: Color,
    val holeLit: Color,
    val lampOff: Color,
    val markOnPicture: Color = Color(0xFFFFFFFF),
    val markRim: Color = Color(0xA6000000),
)

private val LightSago = SagoColors(hole = Color(0xFFBCB7AD), holeLit = Color(0xFF2A2926), lampOff = Color(0xFFABA79E))
private val DarkSago = SagoColors(hole = Color(0xFF3A3936), holeLit = Color(0xFFECE8E0), lampOff = Color(0xFF4D4B47))

val LocalSagoColors = staticCompositionLocalOf { LightSago }

/**
 * Material's type scale in the platform sans, set slightly tight like a Braun grotesque.
 * Tracking stays in sp like Material's own: text fields animate their label between styles, and
 * Compose can't interpolate em against sp (it crashed Settings on the phone).
 */
private val SagoTypography = Typography().run {
    copy(
        titleLarge = titleLarge.copy(fontWeight = FontWeight.Medium, letterSpacing = (-0.22).sp), // -0.01 em at 22 sp
        bodyLarge = bodyLarge.copy(letterSpacing = 0.08.sp), // 0.005 em at 16 sp
        labelLarge = labelLarge.copy(letterSpacing = 0.14.sp), // 0.01 em at 14 sp
        labelSmall = labelSmall.copy(letterSpacing = 0.33.sp), // 0.03 em at 11 sp
    )
}

/** The latest answer: titleLarge's size with a reading line height, regular weight. */
val Typography.answer: TextStyle
    get() = titleLarge.copy(fontWeight = FontWeight.Normal, lineHeight = 30.sp, letterSpacing = (-0.11).sp)

@Composable
fun SagoTheme(dark: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    val scheme: ColorScheme = if (dark) Dark else Light
    CompositionLocalProvider(LocalSagoColors provides if (dark) DarkSago else LightSago) {
        MaterialTheme(colorScheme = scheme, typography = SagoTypography, content = content)
    }
}

object SagoTheme {
    val colors: SagoColors
        @Composable get() = LocalSagoColors.current
}
