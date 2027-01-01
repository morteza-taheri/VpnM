package vn.unlimit.vpngate.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Adaptive layout metrics derived from the current window dimensions and
 * system font scale. Used across Compose screens so narrow phones (320–359dp),
 * short phones (<680dp), split-screen panes, and enlarged accessibility fonts
 * remain balanced, legible, and free of clipping or crowding.
 */
@Immutable
data class WindowMetrics(
    val widthDp: Int,
    val heightDp: Int,
    val fontScale: Float,
) {
    val isVeryCompactWidth: Boolean get() = widthDp < 330
    val isCompactWidth: Boolean get() = widthDp < 360
    val isCompactHeight: Boolean get() = heightDp < 680
    val isVeryCompactHeight: Boolean get() = heightDp < 600
    val isLargeFontScale: Boolean get() = fontScale >= 1.15f
    val isCompact: Boolean get() = isCompactWidth || isCompactHeight

    /** General outer horizontal screen padding for lists and cards. */
    val screenPaddingHorizontal: Dp
        get() = if (isCompactWidth) 12.dp else 16.dp

    /** Outer horizontal screen padding for the Auto Connect screen. */
    val autoModePaddingHorizontal: Dp
        get() = if (isCompactWidth) 14.dp else 20.dp

    /** Standard inner card padding. */
    val cardPadding: Dp
        get() = if (isCompactWidth) 12.dp else 16.dp

    /** Vertical spacing between stacked cards/items. */
    val sectionSpacing: Dp
        get() = if (isCompact) 9.dp else 12.dp

    /** Primary button height. */
    val buttonHeight: Dp
        get() = if (isCompactHeight || isCompactWidth) 46.dp else 52.dp

    /** Outer hero canvas size for AutoConnectHeroButton (base design = 260dp). */
    val heroOuterSize: Dp
        get() = when {
            widthDp < 330 || heightDp < 600 -> 192.dp
            widthDp < 360 || heightDp < 680 -> 216.dp
            else -> 260.dp
        }

    /** Proportional scale factor for hero rings, ripples, and core button. */
    val heroScale: Float
        get() = heroOuterSize / 260.dp

    /** Adaptive heights for the collapsible Developer Log Console. */
    val logCollapsedHeight: Dp
        get() = when {
            isVeryCompactHeight -> 185.dp
            isCompactHeight -> 215.dp
            else -> 270.dp
        }

    val logExpandedHeight: Dp
        get() = ((heightDp * 0.56f).toInt().coerceIn(280, 460)).dp

    /** Adaptive height for the bottom NavigationBar. */
    val bottomBarHeight: Dp
        get() = if (isCompactHeight || isCompactWidth) 64.dp else 76.dp
}

@Composable
fun rememberWindowMetrics(): WindowMetrics {
    val configuration = LocalConfiguration.current
    val widthDp = configuration.screenWidthDp
    val heightDp = configuration.screenHeightDp
    val fontScale = configuration.fontScale
    return remember(widthDp, heightDp, fontScale) {
        WindowMetrics(
            widthDp = widthDp,
            heightDp = heightDp,
            fontScale = fontScale,
        )
    }
}
