package com.vaultkeep.app.theme

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val LightVaultColors = lightColorScheme(
    primary = Color(0xFF3B66F5),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFEBF1FF),
    onPrimaryContainer = Color(0xFF1E3A8A),
    secondary = Color(0xFF0EA5A4),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFE0F7F6),
    onSecondaryContainer = Color(0xFF0F4C4C),
    tertiary = Color(0xFFD97706),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFFEF3C7),
    onTertiaryContainer = Color(0xFF78350F),
    background = Color(0xFFF3F6FB),
    onBackground = Color(0xFF0F172A),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF0F172A),
    surfaceVariant = Color(0xFFEEF3FA),
    onSurfaceVariant = Color(0xFF64748B),
    outline = Color(0xFFCBD5E1),
    outlineVariant = Color(0xFFE2E8F0),
    error = Color(0xFFEF4444),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFEF2F2),
    onErrorContainer = Color(0xFF991B1B)
)

private val DarkVaultColors = darkColorScheme(
    primary = Color(0xFF6C8CFF),
    onPrimary = Color(0xFF081433),
    primaryContainer = Color(0xFF1E3163),
    onPrimaryContainer = Color(0xFFDBE6FF),
    secondary = Color(0xFF4FD1C5),
    onSecondary = Color(0xFF042F2E),
    secondaryContainer = Color(0xFF114544),
    onSecondaryContainer = Color(0xFFCCFBF1),
    tertiary = Color(0xFFFBBF24),
    onTertiary = Color(0xFF451A03),
    tertiaryContainer = Color(0xFF78350F),
    onTertiaryContainer = Color(0xFFFEF3C7),
    background = Color(0xFF0B1120),
    onBackground = Color(0xFFF1F5F9),
    surface = Color(0xFF131C2E),
    onSurface = Color(0xFFF1F5F9),
    surfaceVariant = Color(0xFF1D2940),
    onSurfaceVariant = Color(0xFF94A3B8),
    outline = Color(0xFF2D3D59),
    outlineVariant = Color(0xFF25344E),
    error = Color(0xFFF87171),
    onError = Color(0xFF450A0A),
    errorContainer = Color(0xFF3F1D24),
    onErrorContainer = Color(0xFFFECACA)
)

private val VaultTypography = Typography(
    headlineMedium = TextStyle(
        fontWeight = FontWeight.Bold,
        fontSize = 24.sp,
        lineHeight = 32.sp
    ),
    titleLarge = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 20.sp,
        lineHeight = 28.sp
    ),
    titleMedium = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 16.sp,
        lineHeight = 22.sp
    ),
    bodyLarge = TextStyle(
        fontSize = 15.sp,
        lineHeight = 22.sp
    ),
    bodyMedium = TextStyle(
        fontSize = 14.sp,
        lineHeight = 20.sp
    ),
    labelMedium = TextStyle(
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp
    )
)

object VaultDesignTokens {
    val PrimaryGradientStart = Color(0xFF3B66F5)
    val PrimaryGradientEnd = Color(0xFF0EA5A4)
    val PrimaryGradientBrush = Brush.horizontalGradient(
        listOf(PrimaryGradientStart, PrimaryGradientEnd)
    )
    val CardShape = RoundedCornerShape(14.dp)
    val PillShape = RoundedCornerShape(10.dp)
    val InputShape = RoundedCornerShape(10.dp)
    val CompactChipShape = RoundedCornerShape(8.dp)
    val LightCardBorder = Color(0xFFE2E8F2)
    val DarkCardBorder = Color(0xFF25344E)
    val TotpCodeLight = Color(0xFF2B4ACB)
    val TotpCodeDark = Color(0xFF8CA8FF)

    @Composable
    fun cardBorderColor(): Color =
        if (MaterialTheme.colorScheme.background.luminance() < 0.5f) DarkCardBorder else LightCardBorder

    @Composable
    fun cardBorderStroke(): BorderStroke = BorderStroke(1.dp, cardBorderColor())

    @Composable
    fun softWellColor(): Color =
        if (MaterialTheme.colorScheme.background.luminance() < 0.5f) Color(0xFF182338) else Color(0xFFF5F8FC)

    @Composable
    fun iconWellColor(): Color =
        if (MaterialTheme.colorScheme.background.luminance() < 0.5f) Color(0xFF1D2F57) else Color(0xFFEEF3FF)
}

enum class ThemePreference(val label: String) {
    SYSTEM("跟随系统"),
    LIGHT("浅色"),
    DARK("深色")
}

@Composable
internal fun vaultColorScheme(preference: ThemePreference): androidx.compose.material3.ColorScheme {
    val useDark = when (preference) {
        ThemePreference.SYSTEM -> isSystemInDarkTheme()
        ThemePreference.LIGHT -> false
        ThemePreference.DARK -> true
    }
    return if (useDark) DarkVaultColors else LightVaultColors
}

@Composable
fun VaultKeepTheme(
    preference: ThemePreference = ThemePreference.SYSTEM,
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = vaultColorScheme(preference),
        typography = VaultTypography,
        content = content
    )
}
