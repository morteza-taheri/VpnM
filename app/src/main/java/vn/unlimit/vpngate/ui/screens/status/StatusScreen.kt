package vn.unlimit.vpngate.ui.screens.status

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.livedata.observeAsState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import vn.unlimit.vpngate.R
import vn.unlimit.vpngate.state.GlobalVpnTracker
import vn.unlimit.vpngate.ui.components.FlagImage
import vn.unlimit.vpngate.ui.theme.ExtendedTheme
import vn.unlimit.vpngate.ui.theme.MonospaceStyle
import vn.unlimit.vpngate.ui.theme.rememberWindowMetrics
import vn.unlimit.vpngate.utils.AppConfig
import vn.unlimit.vpngate.utils.ExcludeAppsManager

/**
 * Modern Status report screen: connection identity card with live indicator,
 * twin speedometer throughput cards, structured volume cards, and destructive
 * clear-statistics action.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StatusScreen(
    onOpenSettings: () -> Unit,
) {
    val context = LocalContext.current
    val viewModel: StatusViewModel = viewModel()
    val state by viewModel.state.observeAsState(StatusUiState())
    val lifecycleOwner = LocalLifecycleOwner.current

    val vpnPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        viewModel.vpnPermissionResult(result.resultCode == android.app.Activity.RESULT_OK)
    }
    val sstpPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        viewModel.sstpPermissionResult(result.resultCode == android.app.Activity.RESULT_OK)
    }
    LaunchedEffect(Unit) {
        viewModel.notifyPermissionRequest = { intent -> vpnPermissionLauncher.launch(intent) }
        viewModel.onSstpPermissionRequest = { intent -> sstpPermissionLauncher.launch(intent) }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            when (event) {
                androidx.lifecycle.Lifecycle.Event.ON_RESUME -> viewModel.onResumeActivity()
                androidx.lifecycle.Lifecycle.Event.ON_PAUSE -> viewModel.onPauseActivity()
                else -> {}
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val excludeAppsManager = remember { ExcludeAppsManager(context.applicationContext) }
    LaunchedEffect(Unit) { viewModel.start(excludeAppsManager) }

    val tracker by GlobalVpnTracker.vpnState.collectAsStateWithLifecycle()
    val lastServer = remember(tracker.serverIp, tracker.serverHost, state.statusText) {
        viewModel.dataUtil.lastVPNConnection
    }
    val softEtherTelemetry by vn.unlimit.softether.SoftEtherVpnService.runtimeTelemetry.collectAsStateWithLifecycle()
    val isUp = tracker.status == vn.unlimit.vpngate.state.VpnConnectionStatus.CONNECTED
    val isSoftEther = (tracker.protocol ?: viewModel.currentProtocolLabel())
        .contains("softether", ignoreCase = true)

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            Column {
                TopAppBar(
                    title = {
                        Text(
                            stringResource(R.string.status),
                            style = MaterialTheme.typography.titleLarge,
                        )
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.background,
                    ),
                )
                HorizontalDivider(
                    thickness = 0.75.dp,
                    color = ExtendedTheme.cardBorder.copy(alpha = 0.65f),
                )
            }
        },
    ) { padding ->
        val metrics = rememberWindowMetrics()
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(
                horizontal = metrics.screenPaddingHorizontal,
                vertical = if (metrics.isCompactHeight) 10.dp else 14.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(metrics.sectionSpacing),
        ) {
            item {
                ConnectionCard(
                    isUp = isUp,
                    connecting = state.connecting,
                    statusText = state.statusText,
                    country = lastServer?.countryLong ?: "",
                    countryCode = lastServer?.countryShort ?: "",
                    host = lastServer?.hostName ?: "",
                    ip = tracker.serverIp ?: lastServer?.ip ?: "",
                    protocol = tracker.protocol ?: viewModel.currentProtocolLabel(),
                    assignedIp = tracker.assignedIp ?: "",
                    softEtherTelemetry = if (isUp && isSoftEther) softEtherTelemetry else null,
                    showCheckIp = state.showCheckIp,
                    onCheckIp = {
                        try {
                            context.startActivity(
                                Intent(
                                    Intent.ACTION_VIEW,
                                    AppConfig.getString("vpn_check_ip_url").toUri(),
                                ),
                            )
                        } catch (e: Exception) {
                            e.printStackTrace()
                        }
                    },
                )
            }
            item {
                SectionCard(title = stringResource(R.string.status_now)) {
                    BigMetricRow(
                        down = state.downloadSpeed,
                        up = state.uploadSpeed,
                        downLabel = stringResource(R.string.status_download),
                        upLabel = stringResource(R.string.status_upload),
                    )
                }
            }
            item {
                SectionCard(title = stringResource(R.string.status_session)) {
                    MetricRow(
                        down = state.downloadSession,
                        up = state.uploadSession,
                        downLabel = stringResource(R.string.downloaded_data),
                        upLabel = stringResource(R.string.uploaded_data),
                    )
                }
            }
            item {
                SectionCard(title = stringResource(R.string.status_today)) {
                    MetricRow(
                        down = state.todayDownload,
                        up = state.todayUpload,
                        downLabel = stringResource(R.string.downloaded_data),
                        upLabel = stringResource(R.string.uploaded_data),
                    )
                }
            }
            item {
                SectionCard(title = stringResource(R.string.status_all_time)) {
                    MetricRow(
                        down = state.totalDownload,
                        up = state.totalUpload,
                        downLabel = stringResource(R.string.downloaded_data),
                        upLabel = stringResource(R.string.uploaded_data),
                    )
                }
            }
            item {
                OutlinedButton(
                    onClick = { viewModel.clearStatistics() },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = MaterialTheme.colorScheme.error,
                    ),
                    border = BorderStroke(0.75.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.4f)),
                ) {
                    Icon(
                        Icons.Rounded.DeleteOutline,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(stringResource(R.string.clear_statistics))
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ConnectionCard(
    isUp: Boolean,
    connecting: Boolean,
    statusText: String,
    country: String,
    countryCode: String,
    host: String,
    ip: String,
    protocol: String,
    assignedIp: String,
    softEtherTelemetry: vn.unlimit.softether.SoftEtherRuntimeTelemetry?,
    showCheckIp: Boolean,
    onCheckIp: () -> Unit,
) {
    val metrics = rememberWindowMetrics()
    val accent = when {
        isUp -> ExtendedTheme.autoConnected
        connecting -> ExtendedTheme.autoConnecting
        else -> MaterialTheme.colorScheme.outline
    }
    Surface(
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(
            width = if (isUp || connecting) 1.25.dp else 0.75.dp,
            color = if (isUp || connecting) accent.copy(alpha = 0.55f) else ExtendedTheme.cardBorder,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .background(
                    Brush.verticalGradient(
                        colors = listOf(
                            accent.copy(alpha = if (isUp || connecting) 0.14f else 0.04f),
                            Color.Transparent,
                        ),
                    ),
                )
                .padding(metrics.cardPadding),
        ) {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalArrangement = Arrangement.spacedBy(6.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                Surface(
                    shape = RoundedCornerShape(50),
                    color = accent.copy(alpha = 0.16f),
                    border = BorderStroke(0.5.dp, accent.copy(alpha = 0.4f)),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(accent),
                        )
                        Spacer(modifier = Modifier.size(6.dp))
                        Text(
                            text = stringResource(
                                when {
                                    isUp -> R.string.status_state_connected
                                    connecting -> R.string.status_state_connecting
                                    else -> R.string.status_state_disconnected
                                },
                            ),
                            style = MaterialTheme.typography.labelLarge,
                            color = accent,
                            maxLines = 1,
                        )
                    }
                }
                if (protocol.isNotEmpty()) {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.8f),
                    ) {
                        Text(
                            text = protocol,
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            maxLines = 1,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            Row(verticalAlignment = Alignment.CenterVertically) {
                if (countryCode.isNotEmpty()) {
                    FlagImage(
                        url = viewModel_baseUrl() + "/images/flags/" +
                            countryCode.uppercase() + ".png",
                        countryCode = countryCode,
                        modifier = Modifier.size(42.dp),
                        corner = 10.dp,
                    )
                    Spacer(modifier = Modifier.size(12.dp))
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = country.ifEmpty { host.ifEmpty { "—" } },
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (host.isNotEmpty() || ip.isNotEmpty()) {
                        Text(
                            text = listOf(host, ip).filter { it.isNotEmpty() }.joinToString("  ·  "),
                            style = MonospaceStyle.copy(fontSize = 11.5.sp),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            if (assignedIp.isNotEmpty()) {
                Spacer(modifier = Modifier.height(12.dp))
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    border = BorderStroke(0.5.dp, ExtendedTheme.cardBorder),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(R.string.status_assigned_ip),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Spacer(modifier = Modifier.weight(1f))
                        Text(
                            text = assignedIp,
                            style = MonospaceStyle.copy(
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                            ),
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            if (softEtherTelemetry != null) {
                Spacer(modifier = Modifier.height(10.dp))
                val udpText = when {
                    softEtherTelemetry.udpAccelActive == true ->
                        stringResource(R.string.status_softether_udp_active)
                    softEtherTelemetry.udpAccelActive == false ->
                        stringResource(R.string.status_softether_udp_inactive)
                    softEtherTelemetry.udpAccelPolicyName == vn.unlimit.softether.model.UdpAccelerationPolicy.OFF.name ->
                        stringResource(R.string.status_softether_udp_disabled)
                    else ->
                        stringResource(R.string.status_softether_udp_unreported)
                }
                val udpTint = when {
                    softEtherTelemetry.udpAccelActive == true -> ExtendedTheme.autoConnected
                    softEtherTelemetry.udpAccelPolicyName == vn.unlimit.softether.model.UdpAccelerationPolicy.OFF.name ->
                        MaterialTheme.colorScheme.outline
                    else -> MaterialTheme.colorScheme.secondary
                }
                val connText = if (softEtherTelemetry.activeConnections != null) {
                    stringResource(
                        R.string.status_softether_connections_live,
                        softEtherTelemetry.activeConnections!!,
                        softEtherTelemetry.requestedConnections,
                    )
                } else {
                    stringResource(
                        R.string.status_softether_connections_requested,
                        softEtherTelemetry.requestedConnections,
                    )
                }
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    border = BorderStroke(0.5.dp, ExtendedTheme.cardBorder),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp)) {
                        Text(
                            text = stringResource(R.string.status_softether_telemetry_title),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            TelemetryBadge(
                                label = "${stringResource(R.string.status_softether_udp_accel)}: $udpText",
                                tint = udpTint,
                            )
                            TelemetryBadge(
                                label = "${stringResource(R.string.status_softether_connections)}: $connText",
                                tint = MaterialTheme.colorScheme.primary,
                            )
                            softEtherTelemetry.fullDuplexApplied?.let { full ->
                                TelemetryBadge(
                                    label = stringResource(
                                        if (full) R.string.status_softether_mode_full
                                        else R.string.status_softether_mode_half,
                                    ),
                                    tint = MaterialTheme.colorScheme.tertiary,
                                )
                            }
                            if (softEtherTelemetry.effectiveMtu > 0) {
                                TelemetryBadge(
                                    label = stringResource(
                                        R.string.status_softether_mtu,
                                        softEtherTelemetry.effectiveMtu,
                                    ),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }

            if (statusText.isNotEmpty()) {
                Spacer(modifier = Modifier.height(10.dp))
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (showCheckIp) {
                TextButton(
                    onClick = onCheckIp,
                    modifier = Modifier.padding(top = 6.dp),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                ) {
                    Icon(
                        Icons.Filled.Public,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.size(6.dp))
                    Text(stringResource(R.string.check_ip))
                }
            }
        }
    }
}

@Composable
private fun SectionCard(title: String, content: @Composable () -> Unit) {
    val metrics = rememberWindowMetrics()
    Surface(
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(0.75.dp, ExtendedTheme.cardBorder),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(metrics.cardPadding)) {
            Text(
                title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(modifier = Modifier.height(if (metrics.isCompactWidth) 10.dp else 12.dp))
            content()
        }
    }
}

@Composable
private fun BigMetricRow(down: String, up: String, downLabel: String, upLabel: String) {
    val metrics = rememberWindowMetrics()
    if (metrics.isVeryCompactWidth || metrics.isLargeFontScale) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            BigMetric(
                value = down,
                label = downLabel,
                tint = MaterialTheme.colorScheme.primary,
                icon = {
                    Icon(
                        Icons.Filled.ArrowDownward,
                        null,
                        Modifier.size(15.dp),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                },
                modifier = Modifier.fillMaxWidth(),
            )
            BigMetric(
                value = up,
                label = upLabel,
                tint = MaterialTheme.colorScheme.secondary,
                icon = {
                    Icon(
                        Icons.Filled.ArrowUpward,
                        null,
                        Modifier.size(15.dp),
                        tint = MaterialTheme.colorScheme.secondary,
                    )
                },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    } else {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(if (metrics.isCompactWidth) 8.dp else 10.dp)) {
            BigMetric(
                value = down,
                label = downLabel,
                tint = MaterialTheme.colorScheme.primary,
                icon = {
                    Icon(
                        Icons.Filled.ArrowDownward,
                        null,
                        Modifier.size(15.dp),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                },
                modifier = Modifier.weight(1f),
            )
            BigMetric(
                value = up,
                label = upLabel,
                tint = MaterialTheme.colorScheme.secondary,
                icon = {
                    Icon(
                        Icons.Filled.ArrowUpward,
                        null,
                        Modifier.size(15.dp),
                        tint = MaterialTheme.colorScheme.secondary,
                    )
                },
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun BigMetric(
    value: String,
    label: String,
    tint: Color,
    icon: @Composable () -> Unit,
    modifier: Modifier = Modifier,
) {
    val metrics = rememberWindowMetrics()
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = BorderStroke(0.5.dp, tint.copy(alpha = 0.25f)),
        modifier = modifier,
    ) {
        Column(modifier = Modifier.padding(if (metrics.isCompactWidth) 11.dp else 14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(26.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(tint.copy(alpha = 0.14f)),
                    contentAlignment = Alignment.Center,
                ) {
                    icon()
                }
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    label,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(modifier = Modifier.height(if (metrics.isCompactWidth) 8.dp else 10.dp))
            Text(
                text = value,
                style = (if (metrics.isCompactWidth) MaterialTheme.typography.titleMedium else MaterialTheme.typography.titleLarge).copy(
                    fontWeight = FontWeight.Bold,
                    fontFeatureSettings = "tnum",
                ),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun MetricRow(down: String, up: String, downLabel: String, upLabel: String) {
    Column {
        InfoLine(label = downLabel, value = down, tint = MaterialTheme.colorScheme.primary) {
            Icon(
                Icons.Filled.ArrowDownward,
                null,
                Modifier.size(14.dp),
                tint = MaterialTheme.colorScheme.primary,
            )
        }
        HorizontalDivider(
            modifier = Modifier.padding(vertical = 10.dp),
            thickness = 0.65.dp,
            color = ExtendedTheme.cardBorder.copy(alpha = 0.7f),
        )
        InfoLine(label = upLabel, value = up, tint = MaterialTheme.colorScheme.secondary) {
            Icon(
                Icons.Filled.ArrowUpward,
                null,
                Modifier.size(14.dp),
                tint = MaterialTheme.colorScheme.secondary,
            )
        }
    }
}

@Composable
private fun InfoLine(
    label: String,
    value: String,
    tint: Color = MaterialTheme.colorScheme.primary,
    icon: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Box(
                modifier = Modifier
                    .size(26.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(tint.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center,
            ) {
                icon()
            }
            Spacer(modifier = Modifier.width(10.dp))
        }
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(modifier = Modifier.width(10.dp))
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium.copy(
                fontWeight = FontWeight.SemiBold,
                fontFeatureSettings = "tnum",
            ),
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.End,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun TelemetryBadge(
    label: String,
    tint: Color,
) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = tint.copy(alpha = 0.14f),
        border = BorderStroke(0.5.dp, tint.copy(alpha = 0.35f)),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
            color = tint,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
        )
    }
}

private fun viewModel_baseUrl(): String =
    vn.unlimit.vpngate.App.instance?.dataUtil?.baseUrl ?: "https://www.vpngate.net"
