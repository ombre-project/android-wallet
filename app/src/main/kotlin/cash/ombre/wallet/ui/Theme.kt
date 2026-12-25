// SPDX-License-Identifier: BSD-3-Clause
package cash.ombre.wallet.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/**
 * The colors of Material 3 for the plum of the app's icon. Both schemes use the lightness that Material 3 gives to each
 * role, so text has a contrast of at least 5 to 1 everywhere.
 */
@Composable
fun OmbreTheme(content: @Composable () -> Unit) =
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) Dark else Light, content = content)

private val Light = lightColorScheme(
    primary = Color(0xFF973565),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFFED9E7),
    onPrimaryContainer = Color(0xFF7B194D),
    secondary = Color(0xFF765562),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFFED9E7),
    onSecondaryContainer = Color(0xFF5D3E4B),
    tertiary = Color(0xFF8C4F24),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFFEDCC7),
    onTertiaryContainer = Color(0xFF70370C),
    error = Color(0xFFBF0120),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFFDAD5),
    onErrorContainer = Color(0xFF930016),
    background = Color(0xFFFEF7FB),
    onBackground = Color(0xFF201A1D),
    surface = Color(0xFFFEF7FB),
    onSurface = Color(0xFF201A1D),
    surfaceVariant = Color(0xFFF0DEE7),
    onSurfaceVariant = Color(0xFF51434A),
    outline = Color(0xFF83737B),
    outlineVariant = Color(0xFFD3C2CA),
    inverseSurface = Color(0xFF352E32),
    inverseOnSurface = Color(0xFFF7EEF3),
    inversePrimary = Color(0xFFFEB0D0),
    surfaceDim = Color(0xFFE1D8DC),
    surfaceBright = Color(0xFFFEF7FB),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFFAF1F6),
    surfaceContainer = Color(0xFFF5EBF0),
    surfaceContainerHigh = Color(0xFFEFE6EA),
    surfaceContainerHighest = Color(0xFFE9E0E4),
)

private val Dark = darkColorScheme(
    primary = Color(0xFFFEB0D0),
    onPrimary = Color(0xFF63003A),
    primaryContainer = Color(0xFF811F52),
    onPrimaryContainer = Color(0xFFFED9E7),
    secondary = Color(0xFFE2BCCB),
    onSecondary = Color(0xFF452734),
    secondaryContainer = Color(0xFF5D3E4B),
    onSecondaryContainer = Color(0xFFFED9E7),
    tertiary = Color(0xFFFFB789),
    onTertiary = Color(0xFF502400),
    tertiaryContainer = Color(0xFF70370C),
    onTertiaryContainer = Color(0xFFFEDCC7),
    error = Color(0xFFFFB4AA),
    onError = Color(0xFF68010B),
    errorContainer = Color(0xFF930016),
    onErrorContainer = Color(0xFFFFDAD5),
    background = Color(0xFF181115),
    onBackground = Color(0xFFE9E0E4),
    surface = Color(0xFF181115),
    onSurface = Color(0xFFE9E0E4),
    surfaceVariant = Color(0xFF51434A),
    onSurfaceVariant = Color(0xFFD3C2CA),
    outline = Color(0xFF9D8C94),
    outlineVariant = Color(0xFF51434A),
    inverseSurface = Color(0xFFE9E0E4),
    inverseOnSurface = Color(0xFF352E32),
    inversePrimary = Color(0xFF973565),
    surfaceDim = Color(0xFF181115),
    surfaceBright = Color(0xFF3E373B),
    surfaceContainerLowest = Color(0xFF140C10),
    surfaceContainerLow = Color(0xFF201A1D),
    surfaceContainer = Color(0xFF241E21),
    surfaceContainerHigh = Color(0xFF2F282B),
    surfaceContainerHighest = Color(0xFF3A3336),
)
