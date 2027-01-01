package vn.unlimit.vpngate.ui.screens.automode

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.NetworkCheck
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.livedata.observeAsState
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import vn.unlimit.vpngate.App
import vn.unlimit.vpngate.R
import vn.unlimit.vpngate.automode.AutoModeController
import vn.unlimit.vpngate.automode.AutoModeEngine
import vn.unlimit.vpngate.automode.AutoModeLogStore
import vn.unlimit.vpngate.automode.AutoModeProtocol
import vn.unlimit.vpngate.automode.AutoModeState
import vn.unlimit.vpngate.automode.ConnectionOrigin
import vn.unlimit.vpngate.state.VpnConnectionStatus
import vn.unlimit.vpngate.ui.components.FlagImage
import vn.unlimit.vpngate.ui.theme.ExtendedTheme
import vn.unlimit.vpngate.ui.theme.MonospaceStyle
import vn.unlimit.vpngate.ui.theme.rememberWindowMetrics
import vn.unlimit.vpngate.utils.DataUtil
import vn.unlimit.vpngate.viewmodels.AutoModeDisplayState
import vn.unlimit.vpngate.viewmodels.AutoModeViewModel
import vn.unlimit.vpngate.viewmodels.combineAutoModeState
import vn.unlimit.vpngate.viewmodels.tryNextEnabled
import vn.unlimit.vpngate.viewmodels.tryNextProtocolEnabled
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Modern Auto Mode screen with a state-aware animated hero connection button,
 * comprehensive Android permission & battery optimization checks, and full
 * "Try next server" loop iteration support.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AutoModeScreen(
    onNavigateHome: () -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val viewModel: AutoModeViewModel = viewModel()
    val state by viewModel.state.observeAsState(AutoModeState.Disconnected)

    // AUTOCONNECT-DEVICE-BUGS-FIX (BUG-1, spec §1.6.32): the hero button renders
    // from the Auto Mode state *combined with* the app-wide tunnel tracker, so a
    // tunnel this run does not own still shows as Connected. `state` above stays
    // the Auto Mode run state and still drives the log, the error card and the
    // "Try next server" affordance.
    val displayState by viewModel.displayState.observeAsState(
        combineAutoModeState(AutoModeState.Disconnected, VpnConnectionStatus.DISCONNECTED),
    )

    var showBatteryDialog by remember { mutableStateOf(false) }

    // v1.0.52 (§1.6.44) TASK B.1: "Auto-Reconnect in Auto Mode" moved here from
    // Settings. Same persisted key (`SETTING_AUTO_RECONNECT_IN_AUTO_MODE`) and
    // same default (true), so a user's existing choice keeps applying and no
    // migration is needed — only the control's location changed, to the screen
    // whose behaviour it governs.
    var autoReconnect by remember {
        mutableStateOf(viewModel.dataUtil.getAutoReconnectInAutoMode())
    }

    // Developer mode
    var developerMode by remember {
        mutableStateOf(viewModel.dataUtil.getDeveloperMode())
    }
    var selectedCountry by remember { mutableStateOf(viewModel.autoModeCountry()) }
    var excludedCountries by remember { mutableStateOf(viewModel.autoModeExcludedCountries()) }
    var countryMenuExpanded by remember { mutableStateOf(false) }
    var availableCountries by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    val lifecycleOwner = LocalLifecycleOwner.current

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                developerMode = viewModel.dataUtil.getDeveloperMode()
                excludedCountries = viewModel.autoModeExcludedCountries()
                selectedCountry = viewModel.autoModeCountry()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(Unit) {
        availableCountries = withContext(Dispatchers.IO) { AutoModeEngine.availableCountries() }
        if (selectedCountry != AutoModeEngine.COUNTRY_RANDOM &&
            availableCountries.none { it.first.equals(selectedCountry, ignoreCase = true) }
        ) {
            selectedCountry = AutoModeEngine.COUNTRY_RANDOM
            viewModel.setAutoModeCountry(selectedCountry)
        }
    }

    LaunchedEffect(state) {
        developerMode = viewModel.dataUtil.getDeveloperMode()
        excludedCountries = viewModel.autoModeExcludedCountries()
    }

    // Permission launchers
    val vpnPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            viewModel.onButtonPressed()
        } else {
            Toast.makeText(
                context,
                context.getString(R.string.auto_mode_error_vpn_permission),
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    fun launchVpnPrepareOrToggle() {
        try {
            val prepareIntent = VpnService.prepare(context)
            if (prepareIntent == null) {
                viewModel.onButtonPressed()
            } else {
                vpnPermissionLauncher.launch(prepareIntent)
            }
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(
                context,
                context.getString(R.string.auto_mode_error_vpn_permission),
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    val batteryOptimizationLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) {
        launchVpnPrepareOrToggle()
    }

    fun checkBatteryThenPrepareVpn() {
        // 2. Check Battery Optimization exemption (one-shot prompt)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            val isIgnoringBattery = powerManager?.isIgnoringBatteryOptimizations(context.packageName) ?: true
            if (!isIgnoringBattery && !viewModel.hasAskedBatteryOptimization()) {
                showBatteryDialog = true
                return
            }
        }

        // 3. Check VPN Service Prepare intent
        launchVpnPrepareOrToggle()
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { _ ->
        // Continue to battery check then VPN permission check after notification prompt
        checkBatteryThenPrepareVpn()
    }

    fun proceedWithPermissionsAndConnect() {
        // 1. Check Notification permission on Android 13+
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS,
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }

        checkBatteryThenPrepareVpn()
    }

    fun startAutoModeWithAllChecks() {
        // AUTOCONNECT-DEVICE-BUGS-FIX (BUG-1, spec §1.6.32): decide from the same
        // combined state the button renders, so the tap always matches what the
        // user sees. Reading the LiveData value here — rather than a value
        // captured at composition — keeps the decision on the freshest tracker
        // snapshot at click time.
        val shown = viewModel.displayState.value
            ?: combineAutoModeState(
                viewModel.state.value ?: AutoModeState.Disconnected,
                VpnConnectionStatus.DISCONNECTED,
            )
        val current = shown.display
        val isStart = current is AutoModeState.Disconnected || current is AutoModeState.Error
        if (!isStart) {
            if (shown.isExternal) {
                // The tunnel belongs to something else — a manual connect, or a
                // service-level reconnect. AutoModeController's D-4 guard refuses
                // to start in that situation, so pressing here used to do nothing
                // at all while the button read "Connected". Tear the tunnel down
                // instead, which is what "Connected" + tap means to the user.
                viewModel.disconnectExternalTunnel()
            } else {
                // Already connecting or connected: toggle/disconnect immediately
                viewModel.onButtonPressed()
            }
            return
        }

        scope.launch(Dispatchers.IO) {
            val cache = viewModel.dataUtil.connectionsCache
            val count = if (cache != null && cache.size() > 0) {
                cache.size()
            } else {
                val app = context.applicationContext as? App
                try {
                    app?.vpnGateItemDao?.count() ?: 0
                } catch (_: Exception) {
                    0
                }
            }

            if (count == 0) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        context,
                        context.getString(R.string.update_server_list_first),
                        Toast.LENGTH_LONG,
                    ).show()
                    onNavigateHome()
                }
                // Kick off a background acquisition so the list is populated by
                // the time the user lands on Home. It goes through the same
                // acceptance gate as the Update button: a fallback may fill an
                // empty store, a degraded dataset may not.
                try {
                    AutoModeEngine.defaultServers()
                } catch (_: Throwable) {
                    // Network failures are tolerated; Home shows its own error state
                }
                return@launch
            }

            withContext(Dispatchers.Main) {
                proceedWithPermissionsAndConnect()
            }
        }
    }

    if (showBatteryDialog) {
        AlertDialog(
            onDismissRequest = {
                showBatteryDialog = false
                // BUG-3: the prompt is one-shot — record it on every exit path.
                viewModel.onBatteryDialogDismissed()
                launchVpnPrepareOrToggle()
            },
            icon = {
                Icon(
                    Icons.Rounded.BatteryChargingFull,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                )
            },
            title = {
                Text(
                    stringResource(R.string.auto_mode_permission_battery_title),
                    style = MaterialTheme.typography.titleMedium,
                )
            },
            text = {
                Text(
                    stringResource(R.string.auto_mode_permission_battery_desc),
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            confirmButton = {
                Button(onClick = {
                    showBatteryDialog = false
                    // BUG-3: record the ask before leaving for system Settings.
                    viewModel.onBatteryDialogDismissed()
                    val launched = try {
                        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                            data = Uri.parse("package:${context.packageName}")
                        }
                        batteryOptimizationLauncher.launch(intent)
                        true
                    } catch (_: Exception) {
                        try {
                            batteryOptimizationLauncher.launch(
                                Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
                            )
                            true
                        } catch (_: Exception) {
                            false
                        }
                    }
                    if (!launched) {
                        launchVpnPrepareOrToggle()
                    }
                }) {
                    Text(stringResource(R.string.auto_mode_permission_battery_allow))
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    showBatteryDialog = false
                    // BUG-3: "Later" is an answer — never ask again.
                    viewModel.onBatteryDialogDismissed()
                    launchVpnPrepareOrToggle()
                }) {
                    Text(stringResource(R.string.auto_mode_permission_battery_skip))
                }
            },
        )
    }

    // The "Default Protocol" setting and its badge were both removed. Auto
    // Connect Protocol Priority (Settings) is now the single source of which
    // protocol is tried and in what order, read by AutoModeController through
    // protocolPriorityProvider(). Nothing here depends on a default protocol.

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
    ) { padding ->
        val metrics = rememberWindowMetrics()
        val countryNameByCode = remember(availableCountries) {
            availableCountries.associate { it.first.uppercase() to it.second }
        }
        val activeDisplay = displayState.display
        val heroStageTint = when (activeDisplay) {
            is AutoModeState.Connected -> Color(0xFF10B981).copy(alpha = 0.08f)
            is AutoModeState.Connecting -> Color(0xFFF59E0B).copy(alpha = 0.08f)
            is AutoModeState.Error -> MaterialTheme.colorScheme.error.copy(alpha = 0.07f)
            else -> MaterialTheme.colorScheme.primary.copy(alpha = 0.04f)
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(padding)
                .padding(
                    horizontal = metrics.autoModePaddingHorizontal,
                    vertical = if (metrics.isCompactHeight) 8.dp else 14.dp,
                ),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // Modernized top header strip with excluded-count indicator
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = if (metrics.isCompactHeight) 6.dp else 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Security,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp),
                    )
                    Text(
                        text = stringResource(R.string.auto_mode_status_header),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
                if (excludedCountries.isNotEmpty()) {
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        border = BorderStroke(0.5.dp, ExtendedTheme.cardBorder),
                    ) {
                        Text(
                            text = stringResource(
                                R.string.auto_mode_excluded_count_badge,
                                excludedCountries.size,
                            ),
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontFeatureSettings = "tnum",
                                fontWeight = FontWeight.Medium,
                            ),
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        )
                    }
                }
            }

            // Modern atmospheric stage hosting the hero connection button
            Surface(
                shape = RoundedCornerShape(28.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                border = BorderStroke(0.75.dp, ExtendedTheme.cardBorder),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(heroStageTint, Color.Transparent),
                            ),
                        )
                        .padding(vertical = if (metrics.isCompactHeight) 10.dp else 18.dp),
                ) {
                    // Hero Connection Button
                    //
                    // BUG-1: renders from the combined display state, not the Auto Mode
                    // run state, so a tunnel this run does not own shows as Connected.
                    AutoConnectHeroButton(
                        state = activeDisplay,
                        isExternal = displayState.isExternal,
                        onClick = { startAutoModeWithAllChecks() },
                    )
                }
            }

            // Active / Connecting server info card — rendered from displayState.display so
            // manual/external tunnels also show their country flag, country name, host, and protocol.
            when (val s = activeDisplay) {
                is AutoModeState.Connecting -> {
                    val resolvedCountryName = s.countryLong?.takeIf { it.isNotBlank() }
                        ?: s.countryShort?.trim()?.uppercase()?.let { countryNameByCode[it] ?: it }
                    ServerInfoCard(
                        hostname = s.hostname,
                        ip = s.ip,
                        countryShort = s.countryShort,
                        countryName = resolvedCountryName,
                        protocol = s.protocol?.id?.replace('_', ' ').orEmpty(),
                        origin = s.origin,
                        speed = s.speed,
                        ping = s.ping,
                        attempt = s.attempt.takeIf { it > 0 },
                        total = s.total.takeIf { it > 0 },
                    )
                }
                is AutoModeState.Connected -> {
                    val resolvedCountryName = s.countryLong?.takeIf { it.isNotBlank() }
                        ?: s.countryShort?.trim()?.uppercase()?.let { countryNameByCode[it] ?: it }
                    ServerInfoCard(
                        hostname = s.hostname,
                        ip = s.ip,
                        countryShort = s.countryShort,
                        countryName = resolvedCountryName,
                        protocol = s.protocol?.id?.replace('_', ' ').orEmpty(),
                        origin = s.origin,
                        speed = s.speed,
                        ping = s.ping,
                        attempt = null,
                        total = null,
                    )
                }
                else -> Unit
            }

            Spacer(modifier = Modifier.height(if (metrics.isCompactHeight) 12.dp else 16.dp))

            // Split Try Next controls: (A) another server, (B) another protocol on the same server
            val canTryNextServer = tryNextEnabled(activeDisplay)
            val canTryNextProtocol = tryNextProtocolEnabled(activeDisplay)
            if (metrics.isVeryCompactWidth || metrics.isLargeFontScale) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    TryNextServerButton(
                        enabled = canTryNextServer,
                        onClick = { viewModel.tryNextServer() },
                        compact = metrics.isCompactWidth,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .testTag("try_next_server_button"),
                    )
                    TryNextProtocolButton(
                        enabled = canTryNextProtocol,
                        onClick = { viewModel.tryNextProtocol() },
                        compact = metrics.isCompactWidth,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .testTag("try_next_protocol_button"),
                    )
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    TryNextServerButton(
                        enabled = canTryNextServer,
                        onClick = { viewModel.tryNextServer() },
                        compact = metrics.isCompactWidth,
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag("try_next_server_button"),
                    )
                    TryNextProtocolButton(
                        enabled = canTryNextProtocol,
                        onClick = { viewModel.tryNextProtocol() },
                        compact = metrics.isCompactWidth,
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag("try_next_protocol_button"),
                    )
                }
            }

            // Target Country filter — applied by the engine before history/quality ranking.
            val selectedCountryName = if (selectedCountry == AutoModeEngine.COUNTRY_RANDOM) {
                stringResource(R.string.auto_mode_random_server)
            } else {
                availableCountries.firstOrNull { it.first.equals(selectedCountry, ignoreCase = true) }?.second
                    ?: stringResource(R.string.auto_mode_random_server)
            }
            val selectedCountryIsExcluded = selectedCountry != AutoModeEngine.COUNTRY_RANDOM &&
                selectedCountry.uppercase() in excludedCountries

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 12.dp),
            ) {
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 52.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .clickable { countryMenuExpanded = true }
                        .testTag("auto_mode_country_selector"),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                    shape = RoundedCornerShape(16.dp),
                    border = BorderStroke(
                        0.75.dp,
                        if (selectedCountryIsExcluded) {
                            MaterialTheme.colorScheme.error.copy(alpha = 0.55f)
                        } else {
                            ExtendedTheme.cardBorder
                        },
                    ),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = if (metrics.isCompactWidth) 12.dp else 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Row(
                            modifier = Modifier.weight(1f),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            FlagImage(
                                countryCode = selectedCountry.takeUnless { it == AutoModeEngine.COUNTRY_RANDOM },
                                modifier = Modifier.size(if (metrics.isCompactWidth) 28.dp else 32.dp),
                                corner = 8.dp,
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = stringResource(R.string.auto_mode_target_country),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = selectedCountryName,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        Icon(
                            Icons.Rounded.KeyboardArrowDown,
                            contentDescription = stringResource(R.string.auto_mode_target_country),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                DropdownMenu(
                    expanded = countryMenuExpanded,
                    onDismissRequest = { countryMenuExpanded = false },
                    modifier = Modifier.fillMaxWidth(0.9f),
                ) {
                    DropdownMenuItem(
                        text = {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                FlagImage(
                                    modifier = Modifier.size(28.dp),
                                    corner = 6.dp,
                                )
                                Text(stringResource(R.string.auto_mode_random_server))
                            }
                        },
                        onClick = {
                            selectedCountry = AutoModeEngine.COUNTRY_RANDOM
                            viewModel.setAutoModeCountry(selectedCountry)
                            countryMenuExpanded = false
                        },
                    )
                    availableCountries.forEach { (code, name) ->
                        val isExcluded = code.uppercase() in excludedCountries
                        DropdownMenuItem(
                            text = {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    FlagImage(
                                        countryCode = code,
                                        modifier = Modifier.size(28.dp),
                                        corner = 6.dp,
                                    )
                                    Text(
                                        text = name,
                                        color = if (isExcluded) {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        } else {
                                            MaterialTheme.colorScheme.onSurface
                                        },
                                        modifier = Modifier.weight(1f),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (isExcluded) {
                                        Text(
                                            text = "×",
                                            style = MaterialTheme.typography.labelLarge,
                                            color = MaterialTheme.colorScheme.error,
                                        )
                                    }
                                }
                            },
                            onClick = {
                                selectedCountry = code
                                viewModel.setAutoModeCountry(code)
                                countryMenuExpanded = false
                            },
                        )
                    }
                }
            }

            if (selectedCountryIsExcluded) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 6.dp, start = 4.dp, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.WarningAmber,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = stringResource(R.string.auto_mode_country_excluded_warning),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }

            // Error display card
            if (state is AutoModeState.Error) {
                val error = state as AutoModeState.Error
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.85f),
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    ),
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 14.dp),
                ) {
                    Row(
                        modifier = Modifier.padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            Icons.Rounded.ErrorOutline,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(28.dp),
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Text(
                            text = when {
                                error.message == context.getString(
                                    R.string.update_server_list_first,
                                ) -> error.message
                                error.message == AutoModeController.ERROR_NO_SERVER ->
                                    stringResource(R.string.auto_mode_error_no_server)
                                error.message == AutoModeController.ERROR_NO_MORE_UNTRIED ->
                                    stringResource(R.string.auto_mode_error_no_more_untried)
                                error.message == AutoModeController.ERROR_NO_ENABLED_PROTOCOL ->
                                    stringResource(R.string.auto_mode_error_no_enabled_protocol)
                                error.message == AutoModeController.ERROR_VPN_PERMISSION ->
                                    stringResource(R.string.auto_mode_error_vpn_permission)
                                error.message == AutoModeController.ERROR_NO_NETWORK ->
                                    stringResource(R.string.auto_mode_error_no_network)
                                else -> stringResource(R.string.auto_mode_error_generic)
                            },
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    if (error.message == context.getString(R.string.update_server_list_first)) {
                        Spacer(modifier = Modifier.width(8.dp))
                        TextButton(onClick = onNavigateHome) {
                            Text(stringResource(R.string.auto_mode_go_to_server_list))
                        }
                    }
                }
            }

            // Auto-Reconnect toggle bar (>= 48.dp touch target)
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceContainer,
                border = BorderStroke(0.75.dp, ExtendedTheme.cardBorder),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 12.dp)
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .toggleable(
                        value = autoReconnect,
                        role = Role.Switch,
                        onValueChange = {
                            autoReconnect = it
                            viewModel.dataUtil.setAutoReconnectInAutoMode(it)
                            AutoModeEngine.onAutoReconnectSettingChanged(it)
                        },
                    )
                    .testTag("auto_reconnect_toggle"),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = stringResource(R.string.setting_auto_reconnect_label),
                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Switch(
                        checked = autoReconnect,
                        onCheckedChange = null,
                        modifier = Modifier.scale(0.86f),
                    )
                }
            }

            // Modernized Developer Log Console
            if (developerMode) {
                DeveloperLogPanel(
                    state = state,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 16.dp, bottom = 12.dp),
                )
            }
        }
    }
}

@Composable
private fun TryNextServerButton(
    enabled: Boolean,
    onClick: () -> Unit,
    compact: Boolean,
    modifier: Modifier = Modifier,
) {
    FilledTonalButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier,
        shape = RoundedCornerShape(16.dp),
        colors = ButtonDefaults.filledTonalButtonColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            disabledContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
        ),
    ) {
        Icon(
            Icons.Rounded.SkipNext,
            contentDescription = null,
            modifier = Modifier.size(if (compact) 18.dp else 20.dp),
        )
        Spacer(modifier = Modifier.width(6.dp))
        Text(
            text = stringResource(R.string.auto_mode_try_next_server),
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun TryNextProtocolButton(
    enabled: Boolean,
    onClick: () -> Unit,
    compact: Boolean,
    modifier: Modifier = Modifier,
) {
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(
            width = 1.dp,
            color = if (enabled) {
                MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)
            } else {
                ExtendedTheme.cardBorder
            },
        ),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainer,
            contentColor = MaterialTheme.colorScheme.primary,
            disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
        ),
    ) {
        Icon(
            Icons.Rounded.Sync,
            contentDescription = null,
            modifier = Modifier.size(if (compact) 18.dp else 20.dp),
        )
        Spacer(modifier = Modifier.width(6.dp))
        Text(
            text = stringResource(R.string.auto_mode_try_next_protocol),
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Modern circular hero button with animated pulse, rotation, and distinctive
 * color themes for each state:
 * - Disconnected: Sleek Slate Charcoal with Power icon
 * - Connecting: Radiant Amber with spinning Sync icon and breathing pulse rings
 * - Connected: Vivid Emerald Green with Shield icon and ambient aura
 * - Error: Crimson Coral with Refresh icon
 */
/**
 * BLOCK v1.0.81 — the connecting spinner.
 *
 * The old hero rotated the Material `Sync` glyph. Its two arrows are drawn
 * counter-clockwise, so rotating the whole glyph clockwise made the arrows run
 * against their own direction — the operator's "the arrows spin backwards".
 * A drawn arc cannot be backwards: it is a stroke that sweeps clockwise inside a
 * faint track ring, which is also the shape every modern progress indicator uses.
 */
@Composable
private fun ConnectingSpinner(
    modifier: Modifier = Modifier,
    color: Color = Color.White,
) {
    val transition = rememberInfiniteTransition(label = "connectingSpinner")
    val angleState = transition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 950, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "spinnerAngle",
    )
    Canvas(modifier = modifier) {
        val stroke = size.minDimension * 0.10f
        val inset = stroke / 2f
        val arcSize = androidx.compose.ui.geometry.Size(
            size.width - stroke,
            size.height - stroke,
        )
        // Track: a quiet full ring so the moving arc reads as progress.
        drawArc(
            color = color.copy(alpha = 0.20f),
            startAngle = 0f,
            sweepAngle = 360f,
            useCenter = false,
            topLeft = Offset(inset, inset),
            size = arcSize,
            style = Stroke(width = stroke, cap = StrokeCap.Round),
        )
        // The head: a 260-degree arc fading in behind the leading edge.
        rotate(angleState.value) {
            drawArc(
                brush = Brush.sweepGradient(
                    0.0f to color.copy(alpha = 0.05f),
                    0.7f to color,
                    1.0f to color,
                ),
                startAngle = 0f,
                sweepAngle = 260f,
                useCenter = false,
                topLeft = Offset(inset, inset),
                size = arcSize,
                style = Stroke(width = stroke, cap = StrokeCap.Round),
            )
        }
    }
}

@Composable
private fun AutoConnectHeroButton(
    state: AutoModeState,
    isExternal: Boolean = false,
    onClick: () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    val pressScaleState = animateFloatAsState(
        targetValue = if (isPressed) 0.93f else 1f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMediumLow,
        ),
        label = "pressScale",
    )

    val staticOne = remember { mutableFloatStateOf(1f) }
    val staticZero = remember { mutableFloatStateOf(0f) }

    // Only run continuous infinite transitions while actively Connecting or Connected;
    // Disconnected and Error keep zero background Choreographer frame callbacks.
    val connectingTransition = if (state is AutoModeState.Connecting) {
        rememberInfiniteTransition(label = "heroConnectingAnimations")
    } else {
        null
    }
    val connectedTransition = if (state is AutoModeState.Connected) {
        rememberInfiniteTransition(label = "heroConnectedAnimations")
    } else {
        null
    }

    val connectingPulseState: State<Float> = connectingTransition?.animateFloat(
        initialValue = 0.95f,
        targetValue = 1.06f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 900, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "connectingPulse",
    ) ?: staticOne

    val ripple1State: State<Float> = connectingTransition?.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1900, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "ripple1",
    ) ?: staticZero

    val ripple2State: State<Float> = connectingTransition?.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1900, delayMillis = 950, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "ripple2",
    ) ?: staticZero

    val outerOrbitCwState: State<Float> = connectingTransition?.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 2100, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "outerOrbitCw",
    ) ?: staticZero

    val innerOrbitCcwState: State<Float> = connectingTransition?.animateFloat(
        initialValue = 360f,
        targetValue = 0f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1500, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "innerOrbitCcw",
    ) ?: staticZero

    val statusDotAlphaState: State<Float> = connectingTransition?.animateFloat(
        initialValue = 1f,
        targetValue = 0.25f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 680, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "statusDotAlpha",
    ) ?: staticOne

    val connectedBreathState: State<Float> = connectedTransition?.animateFloat(
        initialValue = 0.98f,
        targetValue = 1.07f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 2400, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "connectedBreath",
    ) ?: staticOne

    val connectedSheenAngleState: State<Float> = connectedTransition?.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 4600, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "connectedSheenAngle",
    ) ?: staticZero

    // One-shot tactile horizontal shake when entering Error state
    val shakeOffset = remember { Animatable(0f) }
    LaunchedEffect(state is AutoModeState.Error) {
        if (state is AutoModeState.Error) {
            val keyframes = listOf(-14f, 14f, -10f, 10f, -6f, 6f, -3f, 0f)
            keyframes.forEach { target ->
                shakeOffset.animateTo(
                    targetValue = target,
                    animationSpec = tween(durationMillis = 48, easing = LinearEasing),
                )
            }
        } else {
            shakeOffset.snapTo(0f)
        }
    }

    // State-specific palette & metadata
    val cfg = when (state) {
        is AutoModeState.Disconnected -> StateConfig(
            color = Color(0xFF475569), // Slate Steel
            secondaryColor = Color(0xFF64748B),
            glowColor = Color(0x2864748B),
            icon = Icons.Rounded.PowerSettingsNew,
            titleRes = R.string.auto_mode_state_disconnected,
            subtitleRes = R.string.auto_mode_tap_to_connect,
        )
        is AutoModeState.Connecting -> StateConfig(
            color = Color(0xFFF59E0B), // Vivid Amber
            secondaryColor = Color(0xFFEA580C), // Radiant Orange
            glowColor = Color(0x52F59E0B),
            icon = Icons.Rounded.Sync,
            titleRes = R.string.auto_mode_state_connecting,
            subtitleRes = R.string.auto_mode_tap_to_stop,
        )
        is AutoModeState.Connected -> StateConfig(
            color = Color(0xFF10B981), // Vivid Emerald
            secondaryColor = Color(0xFF0D9488), // Deep Teal
            glowColor = Color(0x5210B981),
            icon = Icons.Rounded.Shield,
            titleRes = R.string.auto_mode_state_connected,
            subtitleRes = when (state.origin) {
                ConnectionOrigin.AUTO_CONNECT -> R.string.automode_origin_auto_connect
                ConnectionOrigin.AUTO_RECONNECT -> R.string.automode_origin_auto_reconnect
                ConnectionOrigin.MANUAL -> R.string.automode_origin_manual
            },
        )
        is AutoModeState.Error -> StateConfig(
            color = Color(0xFFEF4444), // Crimson
            secondaryColor = Color(0xFFE11D48), // Coral Rose
            glowColor = Color(0x55EF4444),
            icon = Icons.Rounded.Refresh,
            titleRes = R.string.auto_mode_state_error,
            subtitleRes = R.string.auto_mode_tap_to_retry,
        )
    }

    val animPrimary by animateColorAsState(
        targetValue = cfg.color,
        animationSpec = tween(durationMillis = 380),
        label = "animPrimary",
    )
    val animSecondary by animateColorAsState(
        targetValue = cfg.secondaryColor,
        animationSpec = tween(durationMillis = 380),
        label = "animSecondary",
    )
    val animGlow by animateColorAsState(
        targetValue = cfg.glowColor,
        animationSpec = tween(durationMillis = 380),
        label = "animGlow",
    )

    val outerAuraScaleState = when (state) {
        is AutoModeState.Connecting -> connectingPulseState
        is AutoModeState.Connected -> connectedBreathState
        is AutoModeState.Disconnected, is AutoModeState.Error -> staticOne
    }

    val stateKey = when (state) {
        is AutoModeState.Disconnected -> 0
        is AutoModeState.Connecting -> 1
        is AutoModeState.Connected -> 2
        is AutoModeState.Error -> 3
    }

    val connectingAttempt = (state as? AutoModeState.Connecting)?.let {
        if (it.total > 0) "${it.attempt}/${it.total}" else null
    }

    val metrics = rememberWindowMetrics()
    val heroScale = metrics.heroScale
    val outerBoxSize = metrics.heroOuterSize
    val glowSize = 226.dp * heroScale
    val canvasSize = 220.dp * heroScale
    val haloSize = 176.dp * heroScale
    val coreSize = 146.dp * heroScale
    val iconSize = 60.dp * heroScale

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.padding(top = if (metrics.isCompactHeight) 4.dp else 10.dp),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(outerBoxSize)
                .graphicsLayer {
                    translationX = shakeOffset.value * density
                },
        ) {
            // 1. State-specific ambient aura & radar ripple waves (drawn in Canvas to avoid layout thrashing)
            if (state is AutoModeState.Connecting) {
                Canvas(modifier = Modifier.size(outerBoxSize)) {
                    val center = Offset(size.width / 2f, size.height / 2f)
                    val baseR = (76.dp * heroScale).toPx()
                    val spanR = (52.dp * heroScale).toPx()
                    val r1 = ripple1State.value
                    val r2 = ripple2State.value
                    drawCircle(
                        color = animPrimary.copy(alpha = (1f - r1) * 0.58f),
                        radius = baseR + spanR * r1,
                        center = center,
                        style = Stroke(width = (2f * heroScale).coerceAtLeast(1.4f).dp.toPx()),
                    )
                    drawCircle(
                        color = animSecondary.copy(alpha = (1f - r2) * 0.48f),
                        radius = baseR + spanR * r2,
                        center = center,
                        style = Stroke(width = (1.6f * heroScale).coerceAtLeast(1.1f).dp.toPx()),
                    )
                }
            }

            // Soft radial ambient glow behind button
            Box(
                modifier = Modifier
                    .size(glowSize)
                    .graphicsLayer {
                        val s = outerAuraScaleState.value
                        scaleX = s
                        scaleY = s
                    }
                    .clip(CircleShape)
                    .background(
                        Brush.radialGradient(
                            colors = listOf(
                                animGlow,
                                animPrimary.copy(alpha = 0.08f),
                                Color.Transparent,
                            ),
                        ),
                    ),
            )

            // 2. Precision orbital Canvas layer tailored to each of the 4 states
            Canvas(modifier = Modifier.size(canvasSize)) {
                val center = Offset(size.width / 2f, size.height / 2f)
                val outerR = size.minDimension / 2f - 8.dp.toPx() * heroScale
                val innerR = outerR - 14.dp.toPx() * heroScale

                when (state) {
                    is AutoModeState.Disconnected -> {
                        // Subtle architectural compass-tick idle ring
                        val tickCount = 36
                        for (i in 0 until tickCount) {
                            val angleRad = (i * (360f / tickCount)) * (PI / 180.0)
                            val isMajor = i % 3 == 0
                            val r1 = outerR - if (isMajor) 7.dp.toPx() else 4.dp.toPx()
                            val start = Offset(
                                center.x + (r1 * cos(angleRad)).toFloat(),
                                center.y + (r1 * sin(angleRad)).toFloat(),
                            )
                            val end = Offset(
                                center.x + (outerR * cos(angleRad)).toFloat(),
                                center.y + (outerR * sin(angleRad)).toFloat(),
                            )
                            drawLine(
                                color = animPrimary.copy(alpha = if (isMajor) 0.42f else 0.18f),
                                start = start,
                                end = end,
                                strokeWidth = if (isMajor) 2.dp.toPx() else 1.2.dp.toPx(),
                                cap = StrokeCap.Round,
                            )
                        }
                        drawCircle(
                            color = animPrimary.copy(alpha = 0.18f),
                            radius = innerR,
                            center = center,
                            style = Stroke(width = 1.dp.toPx()),
                        )
                    }
                    is AutoModeState.Connecting -> {
                        // Dual counter-rotating segmented orbital arcs
                        val outerSize = androidx.compose.ui.geometry.Size(outerR * 2f, outerR * 2f)
                        val outerTopLeft = Offset(center.x - outerR, center.y - outerR)
                        rotate(outerOrbitCwState.value, pivot = center) {
                            drawArc(
                                color = animPrimary.copy(alpha = 0.85f),
                                startAngle = 0f,
                                sweepAngle = 82f,
                                useCenter = false,
                                topLeft = outerTopLeft,
                                size = outerSize,
                                style = Stroke(width = 3.2.dp.toPx(), cap = StrokeCap.Round),
                            )
                            drawArc(
                                color = animSecondary.copy(alpha = 0.55f),
                                startAngle = 180f,
                                sweepAngle = 64f,
                                useCenter = false,
                                topLeft = outerTopLeft,
                                size = outerSize,
                                style = Stroke(width = 2.6.dp.toPx(), cap = StrokeCap.Round),
                            )
                        }
                        val innerSize = androidx.compose.ui.geometry.Size(innerR * 2f, innerR * 2f)
                        val innerTopLeft = Offset(center.x - innerR, center.y - innerR)
                        rotate(innerOrbitCcwState.value, pivot = center) {
                            drawArc(
                                color = animSecondary.copy(alpha = 0.72f),
                                startAngle = 45f,
                                sweepAngle = 70f,
                                useCenter = false,
                                topLeft = innerTopLeft,
                                size = innerSize,
                                style = Stroke(width = 2.2.dp.toPx(), cap = StrokeCap.Round),
                            )
                            drawArc(
                                color = animPrimary.copy(alpha = 0.48f),
                                startAngle = 225f,
                                sweepAngle = 55f,
                                useCenter = false,
                                topLeft = innerTopLeft,
                                size = innerSize,
                                style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round),
                            )
                        }
                    }
                    is AutoModeState.Connected -> {
                        // Solid protected double ring with rotating specular sweep sheen
                        drawCircle(
                            color = animPrimary.copy(alpha = 0.24f),
                            radius = outerR,
                            center = center,
                            style = Stroke(width = 2.4.dp.toPx()),
                        )
                        drawCircle(
                            color = animSecondary.copy(alpha = 0.35f),
                            radius = innerR,
                            center = center,
                            style = Stroke(width = 1.4.dp.toPx()),
                        )
                        val outerSize = androidx.compose.ui.geometry.Size(outerR * 2f, outerR * 2f)
                        val outerTopLeft = Offset(center.x - outerR, center.y - outerR)
                        rotate(connectedSheenAngleState.value, pivot = center) {
                            drawArc(
                                brush = Brush.sweepGradient(
                                    0f to Color.Transparent,
                                    0.6f to animPrimary.copy(alpha = 0.2f),
                                    0.85f to Color(0xFF6EE7B7),
                                    1f to Color.Transparent,
                                ),
                                startAngle = 0f,
                                sweepAngle = 360f,
                                useCenter = false,
                                topLeft = outerTopLeft,
                                size = outerSize,
                                style = Stroke(width = 3.dp.toPx(), cap = StrokeCap.Round),
                            )
                        }
                    }
                    is AutoModeState.Error -> {
                        // High-visibility dashed/broken warning ring (clear even without color)
                        drawCircle(
                            color = animPrimary.copy(alpha = 0.72f),
                            radius = outerR,
                            center = center,
                            style = Stroke(
                                width = 2.6.dp.toPx(),
                                cap = StrokeCap.Round,
                                pathEffect = PathEffect.dashPathEffect(
                                    floatArrayOf(18.dp.toPx(), 12.dp.toPx()),
                                    0f,
                                ),
                            ),
                        )
                        drawCircle(
                            color = animSecondary.copy(alpha = 0.28f),
                            radius = innerR,
                            center = center,
                            style = Stroke(
                                width = 1.5.dp.toPx(),
                                pathEffect = PathEffect.dashPathEffect(
                                    floatArrayOf(8.dp.toPx(), 8.dp.toPx()),
                                    4.dp.toPx(),
                                ),
                            ),
                        )
                    }
                }
            }

            // 3. Tactile halo glass disc around core button
            Box(
                modifier = Modifier
                    .size(haloSize)
                    .graphicsLayer {
                        val s = connectingPulseState.value
                        scaleX = s
                        scaleY = s
                    }
                    .clip(CircleShape)
                    .background(
                        Brush.radialGradient(
                            colors = listOf(
                                animPrimary.copy(alpha = 0.25f),
                                animSecondary.copy(alpha = 0.08f),
                            ),
                        ),
                    )
                    .border(
                        width = 1.dp,
                        color = animPrimary.copy(alpha = 0.38f),
                        shape = CircleShape,
                    ),
            )

            // 4. Primary clickable circular button core with gradient + press spring
            Surface(
                modifier = Modifier
                    .size(coreSize)
                    .graphicsLayer {
                        val s = pressScaleState.value
                        scaleX = s
                        scaleY = s
                    }
                    .shadow(
                        elevation = when (state) {
                            is AutoModeState.Connected -> 22.dp
                            is AutoModeState.Connecting -> 20.dp
                            is AutoModeState.Error -> 18.dp
                            is AutoModeState.Disconnected -> 12.dp
                        },
                        shape = CircleShape,
                        ambientColor = animPrimary,
                        spotColor = animPrimary,
                    )
                    .clip(CircleShape)
                    .clickable(
                        interactionSource = interactionSource,
                        indication = null,
                        onClick = onClick,
                    ),
                shape = CircleShape,
                color = animPrimary,
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.linearGradient(
                                colors = listOf(
                                    animPrimary,
                                    animSecondary,
                                ),
                            ),
                        )
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(
                                    Color.White.copy(alpha = 0.22f),
                                    Color.Transparent,
                                    Color.Black.copy(alpha = 0.16f),
                                ),
                            ),
                        ),
                ) {
                    // Subtle inner specular highlight ring
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(5.dp)
                            .clip(CircleShape)
                            .border(
                                width = 1.dp,
                                color = Color.White.copy(alpha = 0.22f),
                                shape = CircleShape,
                            ),
                    )
                    AnimatedContent(
                        targetState = stateKey,
                        transitionSpec = {
                            (fadeIn(tween(220)) + scaleIn(initialScale = 0.72f, animationSpec = tween(220)))
                                .togetherWith(fadeOut(tween(150)) + scaleOut(targetScale = 0.72f, animationSpec = tween(150)))
                        },
                        label = "heroIconTransition",
                    ) { key ->
                        when (key) {
                            1 -> ConnectingSpinner(modifier = Modifier.size(62.dp * heroScale))
                            2 -> Icon(
                                imageVector = Icons.Rounded.Shield,
                                contentDescription = stringResource(cfg.titleRes),
                                tint = Color.White,
                                modifier = Modifier.size(iconSize),
                            )
                            3 -> Icon(
                                imageVector = Icons.Rounded.Refresh,
                                contentDescription = stringResource(cfg.titleRes),
                                tint = Color.White,
                                modifier = Modifier.size(iconSize),
                            )
                            else -> Icon(
                                imageVector = Icons.Rounded.PowerSettingsNew,
                                contentDescription = stringResource(cfg.titleRes),
                                tint = Color.White,
                                modifier = Modifier.size(iconSize),
                            )
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        // Live status pill + animated title + optional attempt counter
        Surface(
            shape = RoundedCornerShape(50),
            color = animPrimary.copy(alpha = 0.14f),
            border = BorderStroke(0.9.dp, animPrimary.copy(alpha = 0.38f)),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 7.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .graphicsLayer {
                            alpha = statusDotAlphaState.value
                        }
                        .clip(CircleShape)
                        .background(animPrimary),
                )
                AnimatedContent(
                    targetState = stateKey,
                    transitionSpec = {
                        fadeIn(tween(180)).togetherWith(fadeOut(tween(120)))
                    },
                    label = "pillTitleTransition",
                ) { _ ->
                    Text(
                        text = stringResource(cfg.titleRes),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = animPrimary,
                    )
                }
                if (connectingAttempt != null) {
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = animPrimary.copy(alpha = 0.18f),
                    ) {
                        Text(
                            text = connectingAttempt,
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontFeatureSettings = "tnum",
                                fontWeight = FontWeight.Bold,
                            ),
                            color = animPrimary,
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        // State Subtitle / Hint
        Text(
            text = stringResource(cfg.subtitleRes),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

private data class StateConfig(
    val color: Color,
    val secondaryColor: Color,
    val glowColor: Color,
    val icon: ImageVector,
    val titleRes: Int,
    val subtitleRes: Int,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ServerInfoCard(
    hostname: String?,
    ip: String?,
    countryShort: String?,
    countryName: String?,
    protocol: String,
    origin: ConnectionOrigin,
    speed: Long,
    ping: Int,
    attempt: Int?,
    total: Int?,
) {
    val metrics = rememberWindowMetrics()
    val hasSpeed = speed > 0L
    val hasPing = ping > 0
    val displayCountry = countryName?.takeIf { it.isNotBlank() }
        ?: countryShort?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }
        ?: stringResource(R.string.auto_mode_unknown_country)
    val originLabelRes = when (origin) {
        ConnectionOrigin.AUTO_CONNECT -> R.string.automode_origin_auto_connect
        ConnectionOrigin.AUTO_RECONNECT -> R.string.automode_origin_auto_reconnect
        ConnectionOrigin.MANUAL -> R.string.automode_origin_manual
    }

    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(0.75.dp, ExtendedTheme.cardBorder),
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = if (metrics.isCompactHeight) 10.dp else 14.dp)
            .testTag("active_server_info_card"),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(metrics.cardPadding),
            verticalArrangement = Arrangement.spacedBy(if (metrics.isCompactWidth) 9.dp else 12.dp),
        ) {
            // Header: Country flag + Country name + Host/IP + Protocol pill
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                FlagImage(
                    countryCode = countryShort,
                    modifier = Modifier.size(if (metrics.isCompactWidth) 38.dp else 44.dp),
                    corner = 10.dp,
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = displayCountry,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = hostname ?: stringResource(R.string.auto_mode_server_name, "-"),
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (!ip.isNullOrBlank()) {
                        Text(
                            text = stringResource(R.string.auto_mode_server_ip, ip),
                            style = MonospaceStyle.copy(
                                fontSize = if (metrics.isCompactWidth) 11.sp else 12.sp,
                                fontFeatureSettings = "tnum",
                            ),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (protocol.isNotBlank()) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.primaryContainer,
                        border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.25f)),
                    ) {
                        Text(
                            text = protocol,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            maxLines = 1,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                        )
                    }
                }
            }

            // Origin pill
            Surface(
                shape = RoundedCornerShape(50),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                border = BorderStroke(0.5.dp, ExtendedTheme.cardBorder),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.CheckCircle,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(14.dp),
                    )
                    Text(
                        text = stringResource(originLabelRes),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            // Metrics row: shown only when real measurements are available (avoids bogus 0 values on external tunnels)
            if (hasSpeed || hasPing) {
                if (metrics.isVeryCompactWidth || metrics.isLargeFontScale || !(hasSpeed && hasPing)) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (hasSpeed) {
                            MetricChip(
                                icon = Icons.Rounded.Speed,
                                label = stringResource(R.string.auto_mode_server_speed, speed / 1_000_000),
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        if (hasPing) {
                            MetricChip(
                                icon = Icons.Rounded.NetworkCheck,
                                label = stringResource(R.string.auto_mode_server_ping, ping),
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        MetricChip(
                            icon = Icons.Rounded.Speed,
                            label = stringResource(R.string.auto_mode_server_speed, speed / 1_000_000),
                            modifier = Modifier.weight(1f),
                        )
                        MetricChip(
                            icon = Icons.Rounded.NetworkCheck,
                            label = stringResource(R.string.auto_mode_server_ping, ping),
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }

            // Progress bar if attempting
            if (attempt != null && total != null) {
                Column(modifier = Modifier.padding(top = 2.dp)) {
                    LinearProgressIndicator(
                        progress = { attempt.toFloat() / total.coerceAtLeast(1) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .clip(RoundedCornerShape(3.dp)),
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        stringResource(R.string.auto_mode_attempt_progress, attempt, total),
                        style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun MetricChip(
    icon: ImageVector,
    label: String,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = BorderStroke(0.5.dp, ExtendedTheme.cardBorder),
        modifier = modifier,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
        ) {
            Icon(
                icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(16.dp),
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
