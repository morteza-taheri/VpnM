package vn.unlimit.vpngate.ui.screens.detail

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.NetworkCheck
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.livedata.observeAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import vn.unlimit.vpngate.App
import vn.unlimit.vpngate.R
import vn.unlimit.vpngate.activities.DetailActivity
import vn.unlimit.vpngate.ui.components.FlagImage
import vn.unlimit.vpngate.ui.components.ProtocolBadge
import vn.unlimit.vpngate.ui.theme.ExtendedTheme
import vn.unlimit.vpngate.ui.theme.MonospaceStyle
import vn.unlimit.vpngate.ui.theme.rememberWindowMetrics

/**
 * Detail screen: modern server profile hero, quick metric tiles, protocol badges,
 * hairline facts card, and high-emphasis connection control card.
 * All VPN logic stays in DetailActivity untouched.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun DetailScreen(activity: DetailActivity) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val app = context.applicationContext as App
    val dataUtil = remember { app.dataUtil!! }
    val conn = activity.connection
    val state by activity.uiState.observeAsState(DetailUiState())
    var operatorMessageShown by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        operatorMessageShown = null
    }

    if (conn == null) {
        Scaffold(containerColor = MaterialTheme.colorScheme.background) { padding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(stringResource(R.string.error_load_profile))
            }
        }
        return
    }

    val statusAccent = when {
        state.connected -> ExtendedTheme.autoConnected
        state.connecting -> ExtendedTheme.autoConnecting
        else -> MaterialTheme.colorScheme.primary
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            Column {
                TopAppBar(
                    title = {
                        Text(
                            conn.countryLong ?: stringResource(R.string.app_name),
                            style = MaterialTheme.typography.titleLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    navigationIcon = {
                        IconButton(onClick = { activity.onBackClicked() }) {
                            Icon(
                                Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = stringResource(R.string.go_back),
                            )
                        }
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
            // Hero server identity card
            item {
                Surface(
                    shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    border = BorderStroke(
                        width = if (state.connected || state.connecting) 1.25.dp else 0.75.dp,
                        color = if (state.connected || state.connecting) {
                            statusAccent.copy(alpha = 0.6f)
                        } else {
                            ExtendedTheme.cardBorder
                        },
                    ),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier
                            .background(
                                Brush.verticalGradient(
                                    colors = listOf(
                                        statusAccent.copy(alpha = 0.12f),
                                        Color.Transparent,
                                    ),
                                ),
                            )
                            .padding(metrics.cardPadding),
                        verticalArrangement = Arrangement.spacedBy(if (metrics.isCompactWidth) 10.dp else 14.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            FlagImage(
                                url = dataUtil.baseUrl + "/images/flags/" + (conn.countryShort?.uppercase() ?: "") + ".png",
                                countryCode = conn.countryShort,
                                modifier = Modifier.size(if (metrics.isCompactWidth) 44.dp else 52.dp),
                                corner = if (metrics.isCompactWidth) 11.dp else 14.dp,
                            )
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(start = if (metrics.isCompactWidth) 11.dp else 14.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    conn.countryLong ?: "",
                                    style = if (metrics.isCompactWidth) MaterialTheme.typography.titleLarge else MaterialTheme.typography.headlineSmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    conn.calculateHostName,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    conn.ip ?: "",
                                    style = MonospaceStyle.copy(fontSize = if (metrics.isCompactWidth) 11.sp else 12.sp),
                                    color = MaterialTheme.colorScheme.primary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        if (state.showTcpPort || state.showUdpPort || state.showSstpBadge || state.showL2tpButton) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                if (state.showTcpPort) ProtocolBadge("TCP ${conn.tcpPort}")
                                if (state.showUdpPort) ProtocolBadge("UDP ${conn.udpPort}")
                                if (state.showSstpBadge) ProtocolBadge("SSTP")
                                if (state.showL2tpButton) ProtocolBadge("L2TP")
                            }
                        }
                        // Quick metric highlights (reflow nicely on narrow phones or large fonts)
                        if (metrics.isVeryCompactWidth || metrics.isLargeFontScale) {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                QuickStatTile(
                                    icon = Icons.Rounded.Speed,
                                    label = stringResource(R.string.speed),
                                    value = conn.calculateSpeed,
                                    tint = ExtendedTheme.autoConnected,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    QuickStatTile(
                                        icon = Icons.Rounded.NetworkCheck,
                                        label = stringResource(R.string.ping),
                                        value = conn.pingAsString,
                                        tint = MaterialTheme.colorScheme.tertiary,
                                        modifier = Modifier.weight(1f),
                                    )
                                    QuickStatTile(
                                        icon = Icons.Rounded.Storage,
                                        label = stringResource(R.string.session),
                                        value = conn.numVpnSessionAsString,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            }
                        } else {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                QuickStatTile(
                                    icon = Icons.Rounded.Speed,
                                    label = stringResource(R.string.speed),
                                    value = conn.calculateSpeed,
                                    tint = ExtendedTheme.autoConnected,
                                    modifier = Modifier.weight(1f),
                                )
                                QuickStatTile(
                                    icon = Icons.Rounded.NetworkCheck,
                                    label = stringResource(R.string.ping),
                                    value = conn.pingAsString,
                                    tint = MaterialTheme.colorScheme.tertiary,
                                    modifier = Modifier.weight(1f),
                                )
                                QuickStatTile(
                                    icon = Icons.Rounded.Storage,
                                    label = stringResource(R.string.session),
                                    value = conn.numVpnSessionAsString,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                }
            }

            // Connection action card
            item {
                Surface(
                    shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    border = BorderStroke(0.75.dp, ExtendedTheme.cardBorder),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        if (state.statusText.isNotEmpty()) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(8.dp)
                                        .clip(CircleShape)
                                        .background(statusAccent),
                                )
                                Text(
                                    state.statusText,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                            }
                        }
                        if (state.showNetStats) {
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                border = BorderStroke(0.5.dp, ExtendedTheme.cardBorder),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    state.netStats,
                                    style = MonospaceStyle.copy(fontSize = 11.5.sp),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                )
                            }
                        }
                        if (state.isImportToOpenVPN) {
                            Button(
                                onClick = {
                                    if (dataUtil.hasOpenVPNInstalled()) {
                                        activity.onSaveConfigFileClicked()
                                    } else {
                                        activity.onInstallOpenVpnClicked()
                                    }
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(52.dp),
                                shape = RoundedCornerShape(16.dp),
                            ) {
                                Icon(
                                    Icons.Rounded.Download,
                                    contentDescription = null,
                                    modifier = Modifier.size(20.dp),
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    stringResource(
                                        if (dataUtil.hasOpenVPNInstalled()) R.string.save_config_file
                                        else R.string.install_openvpn,
                                    ),
                                    style = MaterialTheme.typography.titleMedium,
                                )
                            }
                        } else {
                            Button(
                                onClick = { activity.onConnectClicked() },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(54.dp),
                                shape = RoundedCornerShape(16.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = when {
                                        state.connected -> MaterialTheme.colorScheme.error
                                        state.connecting -> ExtendedTheme.autoConnecting
                                        else -> MaterialTheme.colorScheme.primary
                                    },
                                    contentColor = if (state.connecting) Color(0xFF1F1600) else Color.White,
                                ),
                            ) {
                                Icon(
                                    if (state.connected || state.connecting) Icons.Rounded.Close
                                    else Icons.Rounded.PowerSettingsNew,
                                    contentDescription = null,
                                    modifier = Modifier.size(20.dp),
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    state.connectText.ifEmpty {
                                        stringResource(R.string.connect_to_this_server)
                                    },
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                            if (state.showCheckIp) {
                                OutlinedButton(
                                    onClick = { activity.onCheckIpClicked() },
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(14.dp),
                                    border = BorderStroke(0.75.dp, ExtendedTheme.cardBorder),
                                ) {
                                    Icon(
                                        Icons.Rounded.Public,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp),
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(stringResource(R.string.check_ip))
                                }
                            }
                        }
                        if (state.showL2tpButton) {
                            OutlinedButton(
                                onClick = { activity.onL2tpConnectClicked() },
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(14.dp),
                                border = BorderStroke(0.75.dp, ExtendedTheme.cardBorder),
                            ) {
                                Icon(
                                    Icons.Rounded.Bolt,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(stringResource(R.string.l2tp_connect))
                            }
                        }
                    }
                }
            }

            // Server specifications card
            item {
                Surface(
                    shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    border = BorderStroke(0.75.dp, ExtendedTheme.cardBorder),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                        DetailRow(stringResource(R.string.score), conn.scoreAsString)
                        DetailRow(stringResource(R.string.speed), conn.calculateSpeed)
                        DetailRow(stringResource(R.string.ping), conn.pingAsString)
                        DetailRow(stringResource(R.string.session), conn.numVpnSessionAsString)
                        DetailRow(stringResource(R.string.uptime), conn.getCalculateUpTime(context))
                        DetailRow(stringResource(R.string.owner), conn.operator ?: "")
                        DetailRow(stringResource(R.string.total_user), conn.totalUser.toString())
                        DetailRow(stringResource(R.string.total_traffic), conn.calculateTotalTraffic)
                        DetailRow(stringResource(R.string.log_type), conn.logType ?: "", showDivider = false)
                    }
                }
            }
        }
    }

    if (state.showProtocolDialog) {
        ProtocolSelectionDialog(
            options = activity.protocolOptions(),
            onSelect = { protocol ->
                activity.showProtocolDialog = false
                activity.onProtocolSelected(protocol)
            },
            onDismiss = { activity.showProtocolDialog = false },
        )
    }

    if (state.showUseProtocolDialog) {
        UseProtocolDialog(
            onUseUdp = { useUdp -> activity.onUseProtocolChoice(useUdp) },
            onDismiss = { activity.onUseProtocolChoice(false) },
        )
    }

    state.operatorMessage?.let { message ->
        if (operatorMessageShown != message) {
            AlertDialog(
                onDismissRequest = { operatorMessageShown = null },
                shape = RoundedCornerShape(24.dp),
                title = { Text(stringResource(R.string.operator_message_title)) },
                text = { Text(message, style = MaterialTheme.typography.bodyMedium) },
                confirmButton = {
                    TextButton(onClick = { operatorMessageShown = null }) {
                        Text(stringResource(R.string.close))
                    }
                },
            )
        }
    }
}

@Composable
private fun QuickStatTile(
    icon: ImageVector,
    label: String,
    value: String,
    tint: Color,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = BorderStroke(0.5.dp, ExtendedTheme.cardBorder),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(16.dp))
            Text(
                text = value,
                style = MaterialTheme.typography.titleSmall.copy(
                    fontWeight = FontWeight.Bold,
                    fontFeatureSettings = "tnum",
                ),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun DetailRow(label: String, value: String, showDivider: Boolean = true) {
    val metrics = rememberWindowMetrics()
    if (metrics.isVeryCompactWidth || metrics.isLargeFontScale) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 9.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                label,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                value,
                style = MaterialTheme.typography.bodyMedium.copy(
                    fontWeight = FontWeight.Medium,
                    fontFeatureSettings = "tnum",
                ),
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
    } else {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                label,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(0.44f),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(modifier = Modifier.width(10.dp))
            Text(
                value,
                style = MaterialTheme.typography.bodyMedium.copy(
                    fontWeight = FontWeight.Medium,
                    fontFeatureSettings = "tnum",
                ),
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(0.56f),
                textAlign = TextAlign.End,
            )
        }
    }
    if (showDivider) {
        HorizontalDivider(
            thickness = 0.65.dp,
            color = ExtendedTheme.cardBorder.copy(alpha = 0.7f),
        )
    }
}

/** Modern protocol picker dialog with rounded selectable cards. */
@Composable
fun ProtocolSelectionDialog(
    options: List<ProtocolOption>,
    onSelect: (VpnProtocol) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(26.dp),
        title = {
            Text(
                stringResource(R.string.vpn_protocol_selection_title),
                style = MaterialTheme.typography.headlineSmall,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                options.forEach { option ->
                    val labelRes = when (option.protocol) {
                        VpnProtocol.OPENVPN_TCP -> R.string.openvpn_over_tcp
                        VpnProtocol.OPENVPN_UDP -> R.string.openvpn_over_udp
                        VpnProtocol.SOFTETHER_TCP -> R.string.softether_over_tcp
                        VpnProtocol.SOFTETHER_UDP -> R.string.softether_over_udp
                        VpnProtocol.MS_SSTP -> R.string.connect_use_ms_sstp
                    }
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        border = BorderStroke(0.5.dp, ExtendedTheme.cardBorder),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .clickable { onSelect(option.protocol) },
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        ) {
                            RadioButton(selected = false, onClick = { onSelect(option.protocol) })
                            Column(modifier = Modifier.padding(start = 4.dp)) {
                                Text(
                                    stringResource(labelRes),
                                    style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                                )
                                option.detail?.let {
                                    Text(
                                        it,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}

/** Modern TCP-or-UDP choice dialog for .ovpn export. */
@Composable
fun UseProtocolDialog(
    onUseUdp: (Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(26.dp),
        title = {
            Text(
                stringResource(R.string.connect_use),
                style = MaterialTheme.typography.headlineSmall,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(false to R.string.connect_use_tcp, true to R.string.connect_use_udp).forEach { (useUdp, labelRes) ->
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        border = BorderStroke(0.5.dp, ExtendedTheme.cardBorder),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .clickable { onUseUdp(useUdp) },
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        ) {
                            RadioButton(selected = false, onClick = { onUseUdp(useUdp) })
                            Text(
                                stringResource(labelRes),
                                style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                                modifier = Modifier.padding(start = 4.dp),
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}
