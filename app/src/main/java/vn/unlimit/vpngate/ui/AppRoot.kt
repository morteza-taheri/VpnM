package vn.unlimit.vpngate.ui

import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoMode
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Insights
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.outlined.AutoMode
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Insights
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarDefaults
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import kotlinx.coroutines.launch
import vn.unlimit.vpngate.R
import vn.unlimit.vpngate.ui.screens.about.AboutScreen
import vn.unlimit.vpngate.ui.screens.automode.AutoModeScreen
import vn.unlimit.vpngate.ui.screens.home.HomeScreen
import vn.unlimit.vpngate.ui.screens.settings.SettingsScreen
import vn.unlimit.vpngate.ui.screens.status.StatusScreen
import vn.unlimit.vpngate.ui.theme.ExtendedTheme
import vn.unlimit.vpngate.ui.theme.rememberWindowMetrics

object NavRoutes {
    const val HOME = "home"
    const val AUTO = "auto"
    const val STATUS = "status"
    const val SETTINGS = "settings"
    const val ABOUT = "about"
}

private data class NavDestination(
    val route: String,
    val labelRes: Int,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
)

private val destinations = listOf(
    NavDestination(
        NavRoutes.AUTO,
        R.string.auto_mode,
        Icons.Filled.AutoMode,
        Icons.Outlined.AutoMode,
    ),
    NavDestination(
        NavRoutes.HOME,
        R.string.home,
        Icons.Filled.Dns,
        Icons.Outlined.Dns,
    ),
    NavDestination(
        NavRoutes.STATUS,
        R.string.status,
        Icons.Filled.Insights,
        Icons.Outlined.Insights,
    ),
    NavDestination(
        NavRoutes.SETTINGS,
        R.string.setting,
        Icons.Filled.Settings,
        Icons.Outlined.Settings,
    ),
    NavDestination(
        NavRoutes.ABOUT,
        R.string.about,
        Icons.Filled.Info,
        Icons.Outlined.Info,
    ),
)

/**
 * The fully-Compose app shell: layered Scaffold, hairline-bordered bottom
 * NavigationBar, smooth fade NavHost transitions, and styled SnackbarHost.
 */
@Composable
fun AppRoot(
    connectionListViewModel: vn.unlimit.vpngate.viewmodels.ConnectionListViewModel,
    startDestination: String,
    onNavigateHomeRequested: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val navController = rememberNavController()
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route ?: startDestination
    val context = LocalContext.current
    val connectOneWarning = stringResource(R.string.connect_one_warning)

    fun navigate(route: String) {
        if (route == NavRoutes.STATUS) {
            val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(context)
            val sstpHostName = prefs.getString(kittoku.osc.preference.OscPrefKey.HOME_HOSTNAME.toString(), "")
            val hasConnection = vn.unlimit.vpngate.App.instance?.dataUtil?.lastVPNConnection != null ||
                !sstpHostName.isNullOrEmpty()
            if (!hasConnection) {
                scope.launch { snackbarHostState.showSnackbar(connectOneWarning) }
                return
            }
        }
        if (route != currentRoute) {
            navController.navigate(route) {
                popUpTo(startDestination) { saveState = true }
                launchSingleTop = true
                restoreState = true
            }
        }
    }

    val metrics = rememberWindowMetrics()
    val navLabelSize = when {
        metrics.isVeryCompactWidth -> 9.5.sp
        metrics.isCompactWidth -> 10.sp
        else -> 11.sp
    }

    Scaffold(
        modifier = modifier,
        containerColor = MaterialTheme.colorScheme.background,
        bottomBar = {
            Column {
                HorizontalDivider(
                    thickness = 0.75.dp,
                    color = ExtendedTheme.cardBorder,
                )
                NavigationBar(
                    modifier = Modifier.height(metrics.bottomBarHeight),
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    tonalElevation = 0.dp,
                    windowInsets = NavigationBarDefaults.windowInsets,
                ) {
                    destinations.forEach { dest ->
                        val selected = currentRoute == dest.route
                        NavigationBarItem(
                            selected = selected,
                            onClick = { navigate(dest.route) },
                            icon = {
                                Icon(
                                    if (selected) dest.selectedIcon else dest.unselectedIcon,
                                    contentDescription = stringResource(dest.labelRes),
                                    modifier = Modifier.size(if (metrics.isCompactWidth) 20.dp else 23.dp),
                                )
                            },
                            label = {
                                Text(
                                    text = stringResource(dest.labelRes),
                                    style = MaterialTheme.typography.labelSmall.copy(
                                        fontSize = navLabelSize,
                                        letterSpacing = if (metrics.isCompactWidth) 0.sp else 0.1.sp,
                                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                    ),
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                            alwaysShowLabel = !metrics.isVeryCompactWidth || selected,
                            colors = NavigationBarItemDefaults.colors(
                                selectedIconColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                selectedTextColor = MaterialTheme.colorScheme.primary,
                                indicatorColor = MaterialTheme.colorScheme.primaryContainer,
                                unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            ),
                        )
                    }
                }
            }
        },
        snackbarHost = {
            SnackbarHost(snackbarHostState) { data ->
                Snackbar(
                    snackbarData = data,
                    shape = RoundedCornerShape(14.dp),
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                    actionColor = MaterialTheme.colorScheme.primary,
                )
            }
        },
    ) { padding ->
        NavHost(
            navController = navController,
            startDestination = startDestination,
            enterTransition = { fadeIn(animationSpec = tween(180)) },
            exitTransition = { fadeOut(animationSpec = tween(140)) },
            popEnterTransition = { fadeIn(animationSpec = tween(180)) },
            popExitTransition = { fadeOut(animationSpec = tween(140)) },
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            composable(NavRoutes.HOME) {
                HomeScreen(
                    connectionListViewModel = connectionListViewModel,
                    onOpenStatus = { navigate(NavRoutes.STATUS) },
                )
            }
            composable(NavRoutes.AUTO) {
                AutoModeScreen(
                    onNavigateHome = { navigate(NavRoutes.HOME) },
                )
            }
            composable(NavRoutes.STATUS) {
                StatusScreen(
                    onOpenSettings = { navigate(NavRoutes.SETTINGS) },
                )
            }
            composable(NavRoutes.SETTINGS) {
                SettingsScreen(
                    onNavigateHomeRequested = onNavigateHomeRequested,
                )
            }
            composable(NavRoutes.ABOUT) {
                AboutScreen()
            }
        }
    }
}
