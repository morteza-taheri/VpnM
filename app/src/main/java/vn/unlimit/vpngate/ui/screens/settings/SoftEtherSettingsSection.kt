package vn.unlimit.vpngate.ui.screens.settings

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Compress
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Route
import androidx.compose.material.icons.outlined.Router
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material.icons.outlined.Timer
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material.icons.outlined.Wifi
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import vn.unlimit.softether.model.DuplexPolicy
import vn.unlimit.softether.model.UdpAccelerationPolicy
import vn.unlimit.vpngate.R
import vn.unlimit.vpngate.utils.DataUtil

private data class SoftEtherPreset(
    val id: String,
    val labelRes: Int,
    val maxConnections: Int,
    val connIntervalSec: Int,
    val udpPolicy: UdpAccelerationPolicy,
    val duplexPolicy: DuplexPolicy,
    val mtu: Int,
    val useCompression: Boolean,
    val disableNatTraversal: Boolean,
    val noRoutingTracking: Boolean,
    val randomMacPerConnect: Boolean,
    val keepAliveSec: Int,
    val connectTimeoutSec: Int,
)

private val SOFTETHER_PRESETS = listOf(
    SoftEtherPreset(
        id = "wifi",
        labelRes = R.string.setting_softether_preset_wifi,
        maxConnections = 16,
        connIntervalSec = 1,
        udpPolicy = UdpAccelerationPolicy.AUTO,
        duplexPolicy = DuplexPolicy.AUTO_FULL,
        mtu = 1400,
        useCompression = false,
        disableNatTraversal = false,
        noRoutingTracking = true,
        randomMacPerConnect = false,
        keepAliveSec = 60,
        connectTimeoutSec = 30,
    ),
    SoftEtherPreset(
        id = "mobile",
        labelRes = R.string.setting_softether_preset_mobile,
        maxConnections = 12,
        connIntervalSec = 2,
        udpPolicy = UdpAccelerationPolicy.AUTO,
        duplexPolicy = DuplexPolicy.AUTO_FULL,
        mtu = 1360,
        useCompression = false,
        disableNatTraversal = false,
        noRoutingTracking = true,
        randomMacPerConnect = false,
        keepAliveSec = 30,
        connectTimeoutSec = 30,
    ),
    SoftEtherPreset(
        id = "restricted",
        labelRes = R.string.setting_softether_preset_restricted,
        maxConnections = 6,
        connIntervalSec = 3,
        udpPolicy = UdpAccelerationPolicy.OFF,
        duplexPolicy = DuplexPolicy.HALF,
        mtu = 1280,
        useCompression = false,
        disableNatTraversal = false,
        noRoutingTracking = true,
        randomMacPerConnect = false,
        keepAliveSec = 20,
        connectTimeoutSec = 45,
    ),
)

@Composable
private fun SoftEtherGroupHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 4.dp, top = 12.dp, bottom = 4.dp),
    )
}

@Composable
private fun SoftEtherOptionDescription(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 4.dp, end = 4.dp, bottom = 6.dp),
    )
}

/**
 * Complete SoftEther VPN tuning panel embedded inside Settings -> Connection.
 *
 * Every option here maps directly to a real persisted [DataUtil] setting wired into
 * `ConnectionConfig` / `SeConfig` (`OfficialSoftEtherEngine.applyTuningOptions`) and
 * `KeepAliveManager` — zero placeholder or cosmetic controls.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SoftEtherSettingsSection(
    dataUtil: DataUtil,
    onFeedback: (String) -> Unit,
) {
    val context = LocalContext.current

    var expanded by remember { mutableStateOf(false) }
    var maxConnections by remember { mutableStateOf(dataUtil.getSoftEtherMaxConnections()) }
    var connIntervalSec by remember { mutableStateOf(dataUtil.getSoftEtherAdditionalConnectionIntervalSec()) }
    var udpPolicy by remember { mutableStateOf(dataUtil.getSoftEtherUdpAccelerationPolicy()) }
    var duplexPolicy by remember { mutableStateOf(dataUtil.getSoftEtherDuplexPolicy()) }
    var mtu by remember { mutableStateOf(dataUtil.getSoftEtherMtu()) }
    var useCompression by remember { mutableStateOf(dataUtil.getSoftEtherUseCompression()) }
    var disableNatTraversal by remember { mutableStateOf(dataUtil.getSoftEtherDisableNatTraversal()) }
    var noRoutingTracking by remember { mutableStateOf(dataUtil.getSoftEtherNoRoutingTracking()) }
    var randomMacPerConnect by remember { mutableStateOf(dataUtil.getSoftEtherRandomMacPerConnect()) }
    var keepAliveSec by remember { mutableStateOf(dataUtil.getSoftEtherKeepAliveIntervalSec()) }
    var connectTimeoutSec by remember { mutableStateOf(dataUtil.getSoftEtherConnectTimeoutSec()) }
    var checkServerCert by remember { mutableStateOf(dataUtil.getSoftEtherCheckServerCert()) }

    var showConnectionsPicker by remember { mutableStateOf(false) }
    var showConnIntervalPicker by remember { mutableStateOf(false) }
    var showUdpPicker by remember { mutableStateOf(false) }
    var showDuplexPicker by remember { mutableStateOf(false) }
    var showMtuPicker by remember { mutableStateOf(false) }
    var showKeepAlivePicker by remember { mutableStateOf(false) }
    var showConnectTimeoutPicker by remember { mutableStateOf(false) }

    fun applyPreset(preset: SoftEtherPreset) {
        maxConnections = preset.maxConnections
        connIntervalSec = preset.connIntervalSec
        udpPolicy = preset.udpPolicy
        duplexPolicy = preset.duplexPolicy
        mtu = preset.mtu
        useCompression = preset.useCompression
        disableNatTraversal = preset.disableNatTraversal
        noRoutingTracking = preset.noRoutingTracking
        randomMacPerConnect = preset.randomMacPerConnect
        keepAliveSec = preset.keepAliveSec
        connectTimeoutSec = preset.connectTimeoutSec

        dataUtil.setSoftEtherMaxConnections(preset.maxConnections)
        dataUtil.setSoftEtherAdditionalConnectionIntervalSec(preset.connIntervalSec)
        dataUtil.setSoftEtherUdpAccelerationPolicy(preset.udpPolicy)
        dataUtil.setSoftEtherDuplexPolicy(preset.duplexPolicy)
        dataUtil.setSoftEtherMtu(preset.mtu)
        dataUtil.setSoftEtherUseCompression(preset.useCompression)
        dataUtil.setSoftEtherDisableNatTraversal(preset.disableNatTraversal)
        dataUtil.setSoftEtherNoRoutingTracking(preset.noRoutingTracking)
        dataUtil.setSoftEtherRandomMacPerConnect(preset.randomMacPerConnect)
        dataUtil.setSoftEtherKeepAliveIntervalSec(preset.keepAliveSec)
        dataUtil.setSoftEtherConnectTimeoutSec(preset.connectTimeoutSec)

        val presetName = context.getString(preset.labelRes)
        onFeedback(context.getString(R.string.setting_softether_preset_applied, presetName))
    }

    fun isPresetActive(preset: SoftEtherPreset): Boolean =
        maxConnections == preset.maxConnections &&
            connIntervalSec == preset.connIntervalSec &&
            udpPolicy == preset.udpPolicy &&
            duplexPolicy == preset.duplexPolicy &&
            mtu == preset.mtu &&
            useCompression == preset.useCompression &&
            disableNatTraversal == preset.disableNatTraversal &&
            noRoutingTracking == preset.noRoutingTracking &&
            randomMacPerConnect == preset.randomMacPerConnect &&
            keepAliveSec == preset.keepAliveSec &&
            connectTimeoutSec == preset.connectTimeoutSec

    fun resetDefaults() {
        dataUtil.resetSoftEtherDefaults()
        maxConnections = dataUtil.getSoftEtherMaxConnections()
        connIntervalSec = dataUtil.getSoftEtherAdditionalConnectionIntervalSec()
        udpPolicy = dataUtil.getSoftEtherUdpAccelerationPolicy()
        duplexPolicy = dataUtil.getSoftEtherDuplexPolicy()
        mtu = dataUtil.getSoftEtherMtu()
        useCompression = dataUtil.getSoftEtherUseCompression()
        disableNatTraversal = dataUtil.getSoftEtherDisableNatTraversal()
        noRoutingTracking = dataUtil.getSoftEtherNoRoutingTracking()
        randomMacPerConnect = dataUtil.getSoftEtherRandomMacPerConnect()
        keepAliveSec = dataUtil.getSoftEtherKeepAliveIntervalSec()
        connectTimeoutSec = dataUtil.getSoftEtherConnectTimeoutSec()
        checkServerCert = dataUtil.getSoftEtherCheckServerCert()
        onFeedback(context.getString(R.string.setting_softether_reset_done))
    }

    // Top-level quick readout row for Max Connections
    SettingValueRow(
        title = stringResource(R.string.setting_softether_max_connections_label),
        value = stringResource(R.string.setting_softether_max_connections_value, maxConnections),
        icon = Icons.Outlined.Hub,
        onClick = { showConnectionsPicker = true },
    )
    SettingDivider()

    // Expandable full tuning panel header with animated chevron
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 60.dp)
            .testTag("softether_tuning_expand_row")
            .clickable { expanded = !expanded }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier.size(40.dp),
            contentAlignment = Alignment.Center,
        ) {
            Surface(
                shape = RoundedCornerShape(13.dp),
                color = MaterialTheme.colorScheme.secondaryContainer,
                modifier = Modifier.size(40.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Outlined.Speed,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }
        Spacer(modifier = Modifier.width(14.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(R.string.setting_softether_speed_title),
                style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = stringResource(R.string.setting_softether_speed_subtitle),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(modifier = Modifier.width(8.dp))
        Icon(
            imageVector = if (expanded) Icons.Outlined.KeyboardArrowUp else Icons.Outlined.KeyboardArrowDown,
            contentDescription = stringResource(R.string.setting_softether_speed_title),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }

    AnimatedVisibility(
        visible = expanded,
        enter = expandVertically() + fadeIn(),
        exit = shrinkVertically() + fadeOut(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 4.dp),
        ) {
            // Next-connect notice
            Text(
                text = stringResource(R.string.setting_softether_next_connect_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
            )

            // One-tap network presets
            SoftEtherGroupHeader(stringResource(R.string.setting_softether_presets_label))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp, vertical = 4.dp),
            ) {
                SOFTETHER_PRESETS.forEach { preset ->
                    FilterChip(
                        selected = isPresetActive(preset),
                        onClick = { applyPreset(preset) },
                        label = { Text(stringResource(preset.labelRes)) },
                        modifier = Modifier.testTag("softether_preset_${preset.id}"),
                    )
                }
            }

            // Group 1: Transport & Connections
            SoftEtherGroupHeader(stringResource(R.string.setting_softether_group_transport))

            SettingValueRow(
                title = stringResource(R.string.setting_softether_max_connections_label),
                value = stringResource(R.string.setting_softether_max_connections_value, maxConnections),
                icon = Icons.Outlined.Hub,
                onClick = { showConnectionsPicker = true },
            )
            SoftEtherOptionDescription(stringResource(R.string.setting_softether_max_connections_hint))
            SettingDivider()

            SettingValueRow(
                title = stringResource(R.string.setting_softether_conn_interval_label),
                value = if (connIntervalSec == DataUtil.DEFAULT_SOFTETHER_CONN_INTERVAL_SEC) {
                    stringResource(R.string.setting_softether_seconds_recommended, connIntervalSec)
                } else {
                    stringResource(R.string.setting_softether_seconds_value, connIntervalSec)
                },
                icon = Icons.Outlined.Timer,
                onClick = { showConnIntervalPicker = true },
            )
            SoftEtherOptionDescription(stringResource(R.string.setting_softether_conn_interval_desc))
            SettingDivider()

            SettingValueRow(
                title = stringResource(R.string.setting_softether_udp_accel_label),
                value = when (udpPolicy) {
                    UdpAccelerationPolicy.AUTO -> stringResource(R.string.setting_softether_udp_accel_auto)
                    UdpAccelerationPolicy.ONLY_ADVERTISED_UDP ->
                        stringResource(R.string.setting_softether_udp_accel_hint_only)
                    UdpAccelerationPolicy.OFF -> stringResource(R.string.setting_softether_udp_accel_off)
                },
                icon = Icons.Outlined.Wifi,
                onClick = { showUdpPicker = true },
            )
            SoftEtherOptionDescription(
                when (udpPolicy) {
                    UdpAccelerationPolicy.AUTO -> stringResource(R.string.setting_softether_udp_accel_auto_desc)
                    UdpAccelerationPolicy.ONLY_ADVERTISED_UDP ->
                        stringResource(R.string.setting_softether_udp_accel_hint_only_desc)
                    UdpAccelerationPolicy.OFF -> stringResource(R.string.setting_softether_udp_accel_off_desc)
                },
            )
            SettingDivider()

            SettingValueRow(
                title = stringResource(R.string.setting_softether_duplex_label),
                value = when (duplexPolicy) {
                    DuplexPolicy.AUTO_FULL -> stringResource(R.string.setting_softether_duplex_auto_full)
                    DuplexPolicy.FULL -> stringResource(R.string.setting_softether_duplex_full)
                    DuplexPolicy.HALF -> stringResource(R.string.setting_softether_duplex_half)
                },
                icon = Icons.Outlined.Hub,
                onClick = { showDuplexPicker = true },
            )
            SoftEtherOptionDescription(stringResource(R.string.setting_softether_duplex_desc))
            SettingDivider()

            SettingValueRow(
                title = stringResource(R.string.setting_softether_mtu_label),
                value = if (mtu == DataUtil.DEFAULT_SOFTETHER_MTU) {
                    stringResource(R.string.setting_softether_mtu_recommended, mtu)
                } else {
                    stringResource(R.string.setting_softether_mtu_value, mtu)
                },
                icon = Icons.Outlined.Speed,
                onClick = { showMtuPicker = true },
            )
            SoftEtherOptionDescription(stringResource(R.string.setting_softether_mtu_desc))

            // Group 2: Protocol Behavior
            SoftEtherGroupHeader(stringResource(R.string.setting_softether_group_protocol))

            SettingSwitchRow(
                title = stringResource(R.string.setting_softether_compression_label),
                subtitle = stringResource(R.string.setting_softether_compression_desc),
                icon = Icons.Outlined.Compress,
                checked = useCompression,
                onChecked = {
                    useCompression = it
                    dataUtil.setSoftEtherUseCompression(it)
                },
            )
            SettingDivider()

            SettingSwitchRow(
                title = stringResource(R.string.setting_softether_nat_t_label),
                subtitle = stringResource(R.string.setting_softether_nat_t_desc),
                icon = Icons.Outlined.Router,
                checked = !disableNatTraversal,
                onChecked = { enabled ->
                    disableNatTraversal = !enabled
                    dataUtil.setSoftEtherDisableNatTraversal(!enabled)
                },
            )
            SettingDivider()

            SettingSwitchRow(
                title = stringResource(R.string.setting_softether_routing_tracking_label),
                subtitle = stringResource(R.string.setting_softether_routing_tracking_desc),
                icon = Icons.Outlined.Route,
                checked = !noRoutingTracking,
                onChecked = { track ->
                    noRoutingTracking = !track
                    dataUtil.setSoftEtherNoRoutingTracking(!track)
                },
            )
            SettingDivider()

            SettingSwitchRow(
                title = stringResource(R.string.setting_softether_random_mac_label),
                subtitle = stringResource(R.string.setting_softether_random_mac_desc),
                icon = Icons.Outlined.Memory,
                checked = randomMacPerConnect,
                onChecked = {
                    randomMacPerConnect = it
                    dataUtil.setSoftEtherRandomMacPerConnect(it)
                },
            )
            SettingDivider()

            SettingSwitchRow(
                title = stringResource(R.string.setting_softether_check_cert_label),
                subtitle = stringResource(R.string.setting_softether_check_cert_desc),
                icon = Icons.Outlined.VerifiedUser,
                checked = checkServerCert,
                onChecked = {
                    checkServerCert = it
                    dataUtil.setSoftEtherCheckServerCert(it)
                },
                modifier = Modifier.testTag("softether_check_server_cert_switch"),
            )

            // Group 3: Timing & Stability
            SoftEtherGroupHeader(stringResource(R.string.setting_softether_group_timing))

            SettingValueRow(
                title = stringResource(R.string.setting_softether_keep_alive_label),
                value = if (keepAliveSec == DataUtil.DEFAULT_SOFTETHER_KEEP_ALIVE_SEC) {
                    stringResource(R.string.setting_softether_seconds_recommended, keepAliveSec)
                } else {
                    stringResource(R.string.setting_softether_seconds_value, keepAliveSec)
                },
                icon = Icons.Outlined.Schedule,
                onClick = { showKeepAlivePicker = true },
            )
            SoftEtherOptionDescription(stringResource(R.string.setting_softether_keep_alive_desc))
            SettingDivider()

            SettingValueRow(
                title = stringResource(R.string.setting_softether_connect_timeout_label),
                value = if (connectTimeoutSec == DataUtil.DEFAULT_SOFTETHER_CONNECT_TIMEOUT_SEC) {
                    stringResource(R.string.setting_softether_seconds_recommended, connectTimeoutSec)
                } else {
                    stringResource(R.string.setting_softether_seconds_value, connectTimeoutSec)
                },
                icon = Icons.Outlined.Timer,
                onClick = { showConnectTimeoutPicker = true },
            )
            SoftEtherOptionDescription(stringResource(R.string.setting_softether_connect_timeout_desc))

            // Quick tuning guide card
            Spacer(modifier = Modifier.height(8.dp))
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text(
                        text = stringResource(R.string.setting_softether_guide_title),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = stringResource(R.string.setting_softether_guide_body),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // Reset defaults button
            Spacer(modifier = Modifier.height(10.dp))
            OutlinedButton(
                onClick = { resetDefaults() },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .testTag("softether_reset_defaults_button"),
            ) {
                Icon(
                    imageVector = Icons.Outlined.Refresh,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(stringResource(R.string.setting_softether_reset_defaults))
            }
            Spacer(modifier = Modifier.height(8.dp))
        }
    }

    // ---- Pickers ----
    if (showConnectionsPicker) {
        val values = DataUtil.SOFTETHER_MAX_CONNECTIONS_OPTIONS
        SingleChoiceDialog(
            title = stringResource(R.string.setting_softether_max_connections_label),
            options = values.map { context.getString(R.string.setting_softether_max_connections_value, it) },
            selectedIndex = values.indexOf(maxConnections).let {
                if (it < 0) values.indexOf(DataUtil.DEFAULT_SOFTETHER_MAX_CONNECTIONS) else it
            },
            onSelect = { index ->
                maxConnections = values[index]
                dataUtil.setSoftEtherMaxConnections(values[index])
            },
            onDismiss = { showConnectionsPicker = false },
        )
    }

    if (showConnIntervalPicker) {
        val values = DataUtil.SOFTETHER_CONN_INTERVAL_OPTIONS
        SingleChoiceDialog(
            title = stringResource(R.string.setting_softether_conn_interval_label),
            options = values.map { value ->
                if (value == DataUtil.DEFAULT_SOFTETHER_CONN_INTERVAL_SEC) {
                    context.getString(R.string.setting_softether_seconds_recommended, value)
                } else {
                    context.getString(R.string.setting_softether_seconds_value, value)
                }
            },
            selectedIndex = values.indexOf(connIntervalSec).let {
                if (it < 0) values.indexOf(DataUtil.DEFAULT_SOFTETHER_CONN_INTERVAL_SEC) else it
            },
            onSelect = { index ->
                connIntervalSec = values[index]
                dataUtil.setSoftEtherAdditionalConnectionIntervalSec(values[index])
            },
            onDismiss = { showConnIntervalPicker = false },
        )
    }

    if (showUdpPicker) {
        val policies = UdpAccelerationPolicy.entries
        SingleChoiceDialog(
            title = stringResource(R.string.setting_softether_udp_accel_label),
            options = policies.map {
                when (it) {
                    UdpAccelerationPolicy.AUTO -> context.getString(R.string.setting_softether_udp_accel_auto)
                    UdpAccelerationPolicy.ONLY_ADVERTISED_UDP ->
                        context.getString(R.string.setting_softether_udp_accel_hint_only)
                    UdpAccelerationPolicy.OFF -> context.getString(R.string.setting_softether_udp_accel_off)
                }
            },
            selectedIndex = policies.indexOf(udpPolicy).coerceAtLeast(0),
            onSelect = { index ->
                udpPolicy = policies[index]
                dataUtil.setSoftEtherUdpAccelerationPolicy(policies[index])
            },
            onDismiss = { showUdpPicker = false },
        )
    }

    if (showDuplexPicker) {
        val policies = DuplexPolicy.entries
        SingleChoiceDialog(
            title = stringResource(R.string.setting_softether_duplex_label),
            options = policies.map {
                when (it) {
                    DuplexPolicy.AUTO_FULL -> context.getString(R.string.setting_softether_duplex_auto_full)
                    DuplexPolicy.FULL -> context.getString(R.string.setting_softether_duplex_full)
                    DuplexPolicy.HALF -> context.getString(R.string.setting_softether_duplex_half)
                }
            },
            selectedIndex = policies.indexOf(duplexPolicy).coerceAtLeast(0),
            onSelect = { index ->
                duplexPolicy = policies[index]
                dataUtil.setSoftEtherDuplexPolicy(policies[index])
            },
            onDismiss = { showDuplexPicker = false },
        )
    }

    if (showMtuPicker) {
        val mtuOptions = DataUtil.SOFTETHER_MTU_OPTIONS
        SingleChoiceDialog(
            title = stringResource(R.string.setting_softether_mtu_label),
            options = mtuOptions.map { value ->
                if (value == DataUtil.DEFAULT_SOFTETHER_MTU) {
                    context.getString(R.string.setting_softether_mtu_recommended, value)
                } else {
                    context.getString(R.string.setting_softether_mtu_value, value)
                }
            },
            selectedIndex = mtuOptions.indexOf(mtu).let {
                if (it < 0) mtuOptions.indexOf(DataUtil.DEFAULT_SOFTETHER_MTU) else it
            },
            onSelect = { index ->
                mtu = mtuOptions[index]
                dataUtil.setSoftEtherMtu(mtuOptions[index])
            },
            onDismiss = { showMtuPicker = false },
        )
    }

    if (showKeepAlivePicker) {
        val values = DataUtil.SOFTETHER_KEEP_ALIVE_OPTIONS
        SingleChoiceDialog(
            title = stringResource(R.string.setting_softether_keep_alive_label),
            options = values.map { value ->
                if (value == DataUtil.DEFAULT_SOFTETHER_KEEP_ALIVE_SEC) {
                    context.getString(R.string.setting_softether_seconds_recommended, value)
                } else {
                    context.getString(R.string.setting_softether_seconds_value, value)
                }
            },
            selectedIndex = values.indexOf(keepAliveSec).let {
                if (it < 0) values.indexOf(DataUtil.DEFAULT_SOFTETHER_KEEP_ALIVE_SEC) else it
            },
            onSelect = { index ->
                keepAliveSec = values[index]
                dataUtil.setSoftEtherKeepAliveIntervalSec(values[index])
            },
            onDismiss = { showKeepAlivePicker = false },
        )
    }

    if (showConnectTimeoutPicker) {
        val values = DataUtil.SOFTETHER_CONNECT_TIMEOUT_OPTIONS
        SingleChoiceDialog(
            title = stringResource(R.string.setting_softether_connect_timeout_label),
            options = values.map { value ->
                if (value == DataUtil.DEFAULT_SOFTETHER_CONNECT_TIMEOUT_SEC) {
                    context.getString(R.string.setting_softether_seconds_recommended, value)
                } else {
                    context.getString(R.string.setting_softether_seconds_value, value)
                }
            },
            selectedIndex = values.indexOf(connectTimeoutSec).let {
                if (it < 0) values.indexOf(DataUtil.DEFAULT_SOFTETHER_CONNECT_TIMEOUT_SEC) else it
            },
            onSelect = { index ->
                connectTimeoutSec = values[index]
                dataUtil.setSoftEtherConnectTimeoutSec(values[index])
            },
            onDismiss = { showConnectTimeoutPicker = false },
        )
    }
}
