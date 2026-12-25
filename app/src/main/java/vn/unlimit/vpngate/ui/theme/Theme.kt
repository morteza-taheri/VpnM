package vn.unlimit.vpngate.ui.theme

import android.app.Activity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat

private val LightColors = lightColorScheme(
    primary = PrimaryLight,
    onPrimary = OnPrimaryLight,
    primaryContainer = PrimaryContainerLight,
    onPrimaryContainer = OnPrimaryContainerLight,
    secondary = SecondaryLight,
    onSecondary = OnSecondaryLight,
    secondaryContainer = SecondaryContainerLight,
    onSecondaryContainer = OnSecondaryContainerLight,
    tertiary = TertiaryLight,
    background = BackgroundLight,
    onBackground = OnBackgroundLight,
    surface = SurfaceLight,
    onSurface = OnSurfaceLight,
    surfaceVariant = SurfaceVariantLight,
    onSurfaceVariant = OnSurfaceVariantLight,
    surfaceContainerLowest = SurfaceContainerLowestLight,
    surfaceContainerLow = SurfaceContainerLowLight,
    surfaceContainer = SurfaceContainerLight,
    surfaceContainerHigh = SurfaceContainerHighLight,
    surfaceContainerHighest = SurfaceContainerHighestLight,
    error = ErrorLight,
    errorContainer = ErrorContainerLight,
    onErrorContainer = OnErrorContainerLight,
    outline = OutlineLight,
    outlineVariant = OutlineVariantLight,
)

private val DarkColors = darkColorScheme(
    primary = PrimaryDark,
    onPrimary = OnPrimaryDark,
    primaryContainer = PrimaryContainerDark,
    onPrimaryContainer = OnPrimaryContainerDark,
    secondary = SecondaryDark,
    onSecondary = OnSecondaryDark,
    secondaryContainer = SecondaryContainerDark,
    onSecondaryContainer = OnSecondaryContainerDark,
    tertiary = TertiaryDark,
    background = BackgroundDark,
    onBackground = OnBackgroundDark,
    surface = SurfaceDark,
    onSurface = OnSurfaceDark,
    surfaceVariant = SurfaceVariantDark,
    onSurfaceVariant = OnSurfaceVariantDark,
    surfaceContainerLowest = SurfaceContainerLowestDark,
    surfaceContainerLow = SurfaceContainerLowDark,
    surfaceContainer = SurfaceContainerDark,
    surfaceContainerHigh = SurfaceContainerHighDark,
    surfaceContainerHighest = SurfaceContainerHighestDark,
    error = ErrorDark,
    errorContainer = ErrorContainerDark,
    onErrorContainer = OnErrorContainerDark,
    outline = OutlineDark,
    outlineVariant = OutlineVariantDark,
)

/** Extra semantic tokens shared by screens beyond the core M3 color scheme. */
data class ExtendedColors(
    val autoDisconnected: Color,
    val autoConnecting: Color,
    val autoConnected: Color,
    val autoError: Color,
    val link: Color,
    val goodStatus: Color,
    val primaryDark: Color,
    val starGold: Color,
    val cardBorder: Color,
)

val LocalExtendedColors = staticCompositionLocalOf {
    ExtendedColors(
        autoDisconnected = AutoDisconnectedLight,
        autoConnecting = AutoConnectingLight,
        autoConnected = AutoConnectedLight,
        autoError = AutoErrorLight,
        link = LinkLight,
        goodStatus = GoodStatusLight,
        primaryDark = PrimaryDarkLight,
        starGold = StarGoldLight,
        cardBorder = OutlineVariantLight,
    )
}

val ExtendedTheme: ExtendedColors
    @Composable get() = LocalExtendedColors.current

@Composable
fun isAppInDarkTheme(): Boolean {
    val dataUtil = vn.unlimit.vpngate.App.instance?.dataUtil
    val themeSetting = dataUtil?.getIntSetting(vn.unlimit.vpngate.utils.DataUtil.SETTING_THEME, 2) ?: 2
    return when (themeSetting) {
        1 -> false
        0 -> isSystemInDarkTheme()
        else -> true // default is 2 (Dark theme)
    }
}

@Composable
fun VpnGateTheme(
    darkTheme: Boolean = isAppInDarkTheme(),
    content: @Composable () -> Unit,
) {
    val extended = if (darkTheme) {
        ExtendedColors(
            autoDisconnected = AutoDisconnectedDark,
            autoConnecting = AutoConnectingDark,
            autoConnected = AutoConnectedDark,
            autoError = AutoErrorDark,
            link = LinkDark,
            goodStatus = GoodStatusDark,
            primaryDark = PrimaryDarkDark,
            starGold = StarGoldDark,
            cardBorder = OutlineVariantDark,
        )
    } else {
        ExtendedColors(
            autoDisconnected = AutoDisconnectedLight,
            autoConnecting = AutoConnectingLight,
            autoConnected = AutoConnectedLight,
            autoError = AutoErrorLight,
            link = LinkLight,
            goodStatus = GoodStatusLight,
            primaryDark = PrimaryDarkLight,
            starGold = StarGoldLight,
            cardBorder = OutlineVariantLight,
        )
    }

    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window ?: return@SideEffect
            val insetsController = WindowCompat.getInsetsController(window, view)
            insetsController.isAppearanceLightStatusBars = !darkTheme
            insetsController.isAppearanceLightNavigationBars = !darkTheme
        }
    }

    CompositionLocalProvider(LocalExtendedColors provides extended) {
        MaterialTheme(
            colorScheme = if (darkTheme) DarkColors else LightColors,
            typography = AppTypography,
            shapes = AppShapes,
            content = content,
        )
    }
}
