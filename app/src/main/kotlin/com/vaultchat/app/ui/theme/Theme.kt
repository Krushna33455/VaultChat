package com.vaultchat.app.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

@Immutable
data class VaultChatExtendedColors(
    val topBarContainer: Color,
    val sentBubble: Color,
    val receivedBubble: Color,
    val chatWallpaper: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val divider: Color,
    val selectedRow: Color,
    val encryptionBannerBg: Color,
    val encryptionBannerText: Color,
    val chipActive: Color,
    val chipInactive: Color,
    val readTickBlue: Color,
    val accentGreen: Color
)

private val LightExtendedColors = VaultChatExtendedColors(
    topBarContainer = VaultTealPrimary,
    sentBubble = VaultSentBubbleLight,
    receivedBubble = VaultReceivedBubbleLight,
    chatWallpaper = VaultWallpaperLight,
    textPrimary = VaultTextPrimaryLight,
    textSecondary = VaultTextSecondaryLight,
    divider = VaultDividerLight,
    selectedRow = VaultSelectionLight,
    encryptionBannerBg = VaultEncryptionBannerBgLight,
    encryptionBannerText = VaultEncryptionBannerTextLight,
    chipActive = VaultChipActiveLight,
    chipInactive = VaultChipInactiveLight,
    readTickBlue = VaultReadBlue,
    accentGreen = VaultGreenAccent
)

private val DarkExtendedColors = VaultChatExtendedColors(
    topBarContainer = VaultHeaderDark,
    sentBubble = VaultSentBubbleDark,
    receivedBubble = VaultReceivedBubbleDark,
    chatWallpaper = VaultBackgroundDark,
    textPrimary = VaultTextPrimaryDark,
    textSecondary = VaultTextSecondaryDark,
    divider = VaultDividerDark,
    selectedRow = VaultSelectionDark,
    encryptionBannerBg = VaultEncryptionBannerBgDark,
    encryptionBannerText = VaultEncryptionBannerTextDark,
    chipActive = VaultChipActiveDark,
    chipInactive = VaultChipInactiveDark,
    readTickBlue = VaultReadBlue,
    accentGreen = VaultGreenAccentDark
)

val LocalVaultChatColors = staticCompositionLocalOf { LightExtendedColors }

private val LightColorScheme = lightColorScheme(
    primary = VaultTealPrimary,
    onPrimary = Color.White,
    secondary = VaultGreenAccent,
    onSecondary = Color.White,
    background = VaultBackgroundLight,
    onBackground = VaultTextPrimaryLight,
    surface = VaultSurfaceLight,
    onSurface = VaultTextPrimaryLight,
    error = VaultDangerRed
)

private val DarkColorScheme = darkColorScheme(
    primary = VaultGreenAccentDark,
    onPrimary = Color.Black,
    secondary = VaultGreenAccentDark,
    onSecondary = Color.Black,
    background = VaultBackgroundDark,
    onBackground = VaultTextPrimaryDark,
    surface = VaultSurfaceDark,
    onSurface = VaultTextPrimaryDark,
    error = Color(0xFFFF6B6B)
)

@Composable
fun VaultChatTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    val extendedColors = if (darkTheme) DarkExtendedColors else LightExtendedColors
    val colorScheme = if (darkTheme) DarkColorScheme else LightColorScheme

    CompositionLocalProvider(LocalVaultChatColors provides extendedColors) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = VaultChatTypography,
            content = content
        )
    }
}

object VaultChatThemeTokens {
    val colors: VaultChatExtendedColors
        @Composable get() = LocalVaultChatColors.current
}
