package com.example.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp

private val LightColors = lightColorScheme(
    primary = Crimson600,
    onPrimary = PureWhite,
    primaryContainer = Crimson50,
    onPrimaryContainer = Crimson800,
    secondary = StatusGreen,
    onSecondary = PureWhite,
    secondaryContainer = StatusGreenContainer,
    onSecondaryContainer = StatusGreenOnContainer,
    tertiary = StatusAmber,
    onTertiary = PureWhite,
    tertiaryContainer = StatusAmberContainer,
    onTertiaryContainer = StatusAmberOnContainer,
    error = ErrorBrick,
    onError = PureWhite,
    errorContainer = ErrorBrickContainer,
    onErrorContainer = ErrorBrickOnContainer,
    background = PorcelainBg,
    onBackground = Ink900,
    surface = PureWhite,
    onSurface = Ink900,
    surfaceVariant = BlushHigh,
    onSurfaceVariant = Ink600,
    outline = BlushOutline,
    outlineVariant = BlushDivider,
    surfaceContainerLowest = BlushLowest,
    surfaceContainerLow = BlushLow,
    surfaceContainer = BlushContainer,
    surfaceContainerHigh = BlushHigh,
    surfaceContainerHighest = BlushHighest,
)

private val DarkColors = darkColorScheme(
    primary = Crimson400,
    onPrimary = Charcoal950,
    primaryContainer = Crimson900,
    onPrimaryContainer = Crimson100,
    secondary = StatusGreenLight,
    onSecondary = Charcoal950,
    secondaryContainer = StatusGreenDarkContainer,
    onSecondaryContainer = StatusGreenLight,
    tertiary = StatusAmberLight,
    onTertiary = Charcoal950,
    tertiaryContainer = StatusAmberDarkContainer,
    onTertiaryContainer = StatusAmberLight,
    error = Crimson300,
    onError = Charcoal950,
    errorContainer = Crimson900,
    onErrorContainer = Crimson100,
    background = Charcoal900,
    onBackground = Charcoal100,
    surface = Charcoal850,
    onSurface = Charcoal100,
    surfaceVariant = Charcoal800,
    onSurfaceVariant = Charcoal400,
    outline = Charcoal700,
    outlineVariant = Charcoal800,
    surfaceContainerLowest = Charcoal950,
    surfaceContainerLow = Charcoal900,
    surfaceContainer = Charcoal850,
    surfaceContainerHigh = Charcoal800,
    surfaceContainerHighest = Charcoal700,
)

private val PhoneMcpShapes = Shapes(
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(22.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

@Composable
fun PhoneMcpTheme(
    darkTheme: Boolean = false,
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkColors else LightColors,
        typography = PhoneMcpTypography,
        shapes = PhoneMcpShapes,
        content = content,
    )
}
