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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Compress
import androidx.compose.material.icons.outlined.EditNote
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Route
import androidx.compose.material.icons.outlined.Router
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material.icons.outlined.Timer
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material.icons.outlined.VpnKey
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import vn.unlimit.vpngate.R
import vn.unlimit.vpngate.utils.DataUtil
import vn.unlimit.vpngate.utils.OpenVpnSettings
import vn.unlimit.vpngate.utils.OpenVpnSettingsState

private data class OpenVpnNetworkPreset(
    val id: String,
    val labelRes: Int,
    val tunMtu: Int,
    val mssFix: Int,
    val udpFragment: Int,
    val socketBufferPreset: String,
    val tcpNoDelay: Boolean,
    val fastIo: Boolean,
    val useFloat: Boolean,
    val persistTunMode: String,
    val connectTimeoutSec: Int,
)

private val OPENVPN_PRESETS = listOf(
    OpenVpnNetworkPreset(
        id = "wifi",
        labelRes = R.string.setting_openvpn_preset_wifi,
        tunMtu = 1500,
        mssFix = 0,
        udpFragment = 0,
        socketBufferPreset = OpenVpnSettings.SOCKET_BUFFER_512KB,
        tcpNoDelay = true,
        fastIo = true,
        useFloat = false,
        persistTunMode = OpenVpnSettings.TRI_STATE_PROFILE,
        connectTimeoutSec = 15,
    ),
    OpenVpnNetworkPreset(
        id = "mobile",
        labelRes = R.string.setting_openvpn_preset_mobile,
        tunMtu = 1360,
        mssFix = 1280,
        udpFragment = 0,
        socketBufferPreset = OpenVpnSettings.SOCKET_BUFFER_256KB,
        tcpNoDelay = true,
        fastIo = true,
        useFloat = true,
        persistTunMode = OpenVpnSettings.TRI_STATE_ON,
        connectTimeoutSec = 30,
    ),
    OpenVpnNetworkPreset(
        id = "restricted",
        labelRes = R.string.setting_openvpn_preset_restricted,
        tunMtu = 1280,
        mssFix = 1200,
        udpFragment = 1200,
        socketBufferPreset = OpenVpnSettings.SOCKET_BUFFER_256KB,
        tcpNoDelay = true,
        fastIo = false,
        useFloat = true,
        persistTunMode = OpenVpnSettings.TRI_STATE_ON,
        connectTimeoutSec = 45,
    ),
)

@Composable
private fun OpenVpnGroupHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 4.dp, top = 12.dp, bottom = 4.dp),
    )
}

@Composable
private fun OpenVpnOptionDescription(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 4.dp, end = 4.dp, bottom = 6.dp),
    )
}

/**
 * Full OpenVPN specialized settings panel embedded under Settings -> Connection & Protocols.
 * Every control persists directly to [OpenVpnSettings] via [DataUtil] and applies across
 * manual connect, status reconnect, and Auto Mode.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun OpenVpnSettingsSection(
    dataUtil: DataUtil,
    onFeedback: (String) -> Unit,
) {
    val context = LocalContext.current

    var expanded by remember { mutableStateOf(false) }
    var state by remember { mutableStateOf(OpenVpnSettings.load(dataUtil)) }

    fun refreshState() {
        state = OpenVpnSettings.load(dataUtil)
    }

    var showTunMtuPicker by remember { mutableStateOf(false) }
    var showMssFixPicker by remember { mutableStateOf(false) }
    var showUdpFragmentPicker by remember { mutableStateOf(false) }
    var showSocketBufferPicker by remember { mutableStateOf(false) }
    var showNobindPicker by remember { mutableStateOf(false) }
    var showLzoPicker by remember { mutableStateOf(false) }
    var showIpv6Picker by remember { mutableStateOf(false) }
    var showAllowLanPicker by remember { mutableStateOf(false) }
    var showPersistTunPicker by remember { mutableStateOf(false) }
    var showConnectRetryPicker by remember { mutableStateOf(false) }
    var showConnectRetryMaxPicker by remember { mutableStateOf(false) }
    var showConnectRetryMaxTimePicker by remember { mutableStateOf(false) }
    var showConnectTimeoutPicker by remember { mutableStateOf(false) }
    var showAuthRetryPicker by remember { mutableStateOf(false) }
    var showCompatModePicker by remember { mutableStateOf(false) }
    var showDataCiphersPicker by remember { mutableStateOf(false) }
    var showTlsCertProfilePicker by remember { mutableStateOf(false) }
    var showServerCertVerifyPicker by remember { mutableStateOf(false) }
    var showCustomDirectivesDialog by remember { mutableStateOf(false) }

    fun applyPreset(preset: OpenVpnNetworkPreset) {
        OpenVpnSettings.setTunMtu(dataUtil, preset.tunMtu)
        OpenVpnSettings.setMssFix(dataUtil, preset.mssFix)
        OpenVpnSettings.setUdpFragment(dataUtil, preset.udpFragment)
        OpenVpnSettings.setSocketBufferPreset(dataUtil, preset.socketBufferPreset)
        OpenVpnSettings.setTcpNoDelay(dataUtil, preset.tcpNoDelay)
        OpenVpnSettings.setFastIo(dataUtil, preset.fastIo)
        OpenVpnSettings.setUseFloat(dataUtil, preset.useFloat)
        OpenVpnSettings.setPersistTunMode(dataUtil, preset.persistTunMode)
        OpenVpnSettings.setConnectTimeoutSec(dataUtil, preset.connectTimeoutSec)
        refreshState()
        val presetName = context.getString(preset.labelRes)
        onFeedback(context.getString(R.string.setting_openvpn_preset_applied, presetName))
    }

    fun isPresetActive(preset: OpenVpnNetworkPreset): Boolean =
        state.tunMtu == preset.tunMtu &&
            state.mssFix == preset.mssFix &&
            state.udpFragment == preset.udpFragment &&
            state.socketBufferPreset == preset.socketBufferPreset &&
            state.tcpNoDelay == preset.tcpNoDelay &&
            state.fastIo == preset.fastIo &&
            state.useFloat == preset.useFloat &&
            state.persistTunMode == preset.persistTunMode &&
            state.connectTimeoutSec == preset.connectTimeoutSec

    fun resetDefaults() {
        state = OpenVpnSettings.resetDefaults(dataUtil)
        onFeedback(context.getString(R.string.setting_openvpn_reset_done))
    }

    fun triStateLabel(mode: String): String = when (mode) {
        OpenVpnSettings.TRI_STATE_ON -> context.getString(R.string.setting_openvpn_tristate_on)
        OpenVpnSettings.TRI_STATE_OFF -> context.getString(R.string.setting_openvpn_tristate_off)
        else -> context.getString(R.string.setting_openvpn_profile_default)
    }

    fun socketBufferLabel(preset: String): String = when (preset) {
        OpenVpnSettings.SOCKET_BUFFER_256KB -> context.getString(R.string.setting_openvpn_socket_buffer_256kb)
        OpenVpnSettings.SOCKET_BUFFER_512KB -> context.getString(R.string.setting_openvpn_socket_buffer_512kb)
        OpenVpnSettings.SOCKET_BUFFER_1MB -> context.getString(R.string.setting_openvpn_socket_buffer_1mb)
        else -> context.getString(R.string.setting_openvpn_profile_default)
    }

    fun ipv6Label(mode: String): String = when (mode) {
        OpenVpnSettings.IPV6_ENABLE -> context.getString(R.string.setting_openvpn_ipv6_enable)
        OpenVpnSettings.IPV6_DISABLE -> context.getString(R.string.setting_openvpn_ipv6_disable)
        else -> context.getString(R.string.setting_openvpn_profile_default)
    }

    fun allowLanLabel(mode: String): String = when (mode) {
        OpenVpnSettings.LOCAL_LAN_ALLOW -> context.getString(R.string.setting_openvpn_allow_lan_allow)
        OpenVpnSettings.LOCAL_LAN_BLOCK -> context.getString(R.string.setting_openvpn_allow_lan_block)
        else -> context.getString(R.string.setting_openvpn_profile_default)
    }

    fun authRetryLabel(mode: String): String = when (mode) {
        OpenVpnSettings.AUTH_RETRY_FORGET -> context.getString(R.string.setting_openvpn_auth_forget)
        OpenVpnSettings.AUTH_RETRY_NOINTERACT -> context.getString(R.string.setting_openvpn_auth_nointeract)
        else -> context.getString(R.string.setting_openvpn_profile_default)
    }

    fun compatLabel(mode: String): String = when (mode) {
        OpenVpnSettings.COMPAT_24X -> context.getString(R.string.setting_openvpn_compat_24)
        OpenVpnSettings.COMPAT_25X -> context.getString(R.string.setting_openvpn_compat_25)
        OpenVpnSettings.COMPAT_26X -> context.getString(R.string.setting_openvpn_compat_26)
        else -> context.getString(R.string.setting_openvpn_compat_latest)
    }

    fun ciphersLabel(preset: String): String = when (preset) {
        OpenVpnSettings.DATA_CIPHERS_MODERN -> context.getString(R.string.setting_openvpn_ciphers_modern)
        OpenVpnSettings.DATA_CIPHERS_CHACHA_FIRST -> context.getString(R.string.setting_openvpn_ciphers_chacha)
        OpenVpnSettings.DATA_CIPHERS_BALANCED -> context.getString(R.string.setting_openvpn_ciphers_balanced)
        OpenVpnSettings.DATA_CIPHERS_LEGACY_CBC -> context.getString(R.string.setting_openvpn_ciphers_legacy)
        else -> context.getString(R.string.setting_openvpn_profile_default)
    }

    fun tlsCertProfileLabel(profile: String): String = when (profile) {
        "preferred" -> context.getString(R.string.setting_openvpn_tls_profile_preferred)
        "legacy" -> context.getString(R.string.setting_openvpn_tls_profile_legacy)
        "insecure" -> context.getString(R.string.setting_openvpn_tls_profile_insecure)
        "suiteb" -> context.getString(R.string.setting_openvpn_tls_profile_suiteb)
        else -> context.getString(R.string.setting_openvpn_profile_default)
    }

    fun serverCertVerifyLabel(mode: String): String = when (mode) {
        OpenVpnSettings.SERVER_CERT_VERIFY_REQUIRE -> context.getString(R.string.setting_openvpn_server_cert_require)
        OpenVpnSettings.SERVER_CERT_VERIFY_DISABLE -> context.getString(R.string.setting_openvpn_server_cert_disable)
        else -> context.getString(R.string.setting_openvpn_profile_default)
    }

    // Expandable panel header
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 60.dp)
            .testTag("openvpn_tuning_expand_row")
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
                        imageVector = Icons.Outlined.Tune,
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
                text = stringResource(R.string.setting_openvpn_title),
                style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = stringResource(R.string.setting_openvpn_subtitle),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(modifier = Modifier.width(8.dp))
        Icon(
            imageVector = if (expanded) Icons.Outlined.KeyboardArrowUp else Icons.Outlined.KeyboardArrowDown,
            contentDescription = stringResource(R.string.setting_openvpn_title),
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
            Text(
                text = stringResource(R.string.setting_openvpn_next_connect_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
            )

            // Quick network presets
            OpenVpnGroupHeader(stringResource(R.string.setting_openvpn_presets_label))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp, vertical = 4.dp),
            ) {
                OPENVPN_PRESETS.forEach { preset ->
                    FilterChip(
                        selected = isPresetActive(preset),
                        onClick = { applyPreset(preset) },
                        label = { Text(stringResource(preset.labelRes)) },
                        modifier = Modifier.testTag("openvpn_preset_${preset.id}"),
                    )
                }
            }

            // ---- Group 1: Transport, MTU & Buffers ----
            OpenVpnGroupHeader(stringResource(R.string.setting_openvpn_group_transport))

            SettingValueRow(
                title = stringResource(R.string.setting_openvpn_tun_mtu_label),
                value = if (state.tunMtu == OpenVpnSettings.DEFAULT_TUN_MTU) {
                    stringResource(R.string.setting_openvpn_profile_default)
                } else {
                    stringResource(R.string.setting_softether_mtu_value, state.tunMtu)
                },
                icon = Icons.Outlined.Speed,
                onClick = { showTunMtuPicker = true },
                modifier = Modifier.testTag("openvpn_tun_mtu_row"),
            )
            OpenVpnOptionDescription(stringResource(R.string.setting_openvpn_tun_mtu_desc))
            SettingDivider()

            SettingValueRow(
                title = stringResource(R.string.setting_openvpn_mssfix_label),
                value = when (state.mssFix) {
                    OpenVpnSettings.DEFAULT_MSS_FIX -> stringResource(R.string.setting_openvpn_profile_default)
                    0 -> stringResource(R.string.setting_openvpn_mssfix_off)
                    else -> stringResource(R.string.setting_softether_mtu_value, state.mssFix)
                },
                icon = Icons.Outlined.Speed,
                onClick = { showMssFixPicker = true },
                modifier = Modifier.testTag("openvpn_mssfix_row"),
            )
            OpenVpnOptionDescription(stringResource(R.string.setting_openvpn_mssfix_desc))
            SettingDivider()

            SettingValueRow(
                title = stringResource(R.string.setting_openvpn_udp_fragment_label),
                value = if (state.udpFragment == OpenVpnSettings.DEFAULT_UDP_FRAGMENT) {
                    stringResource(R.string.setting_openvpn_udp_fragment_off)
                } else {
                    stringResource(R.string.setting_softether_mtu_value, state.udpFragment)
                },
                icon = Icons.Outlined.Hub,
                onClick = { showUdpFragmentPicker = true },
                modifier = Modifier.testTag("openvpn_udp_fragment_row"),
            )
            OpenVpnOptionDescription(stringResource(R.string.setting_openvpn_udp_fragment_desc))
            SettingDivider()

            SettingValueRow(
                title = stringResource(R.string.setting_openvpn_socket_buffer_label),
                value = socketBufferLabel(state.socketBufferPreset),
                icon = Icons.Outlined.Memory,
                onClick = { showSocketBufferPicker = true },
                modifier = Modifier.testTag("openvpn_socket_buffer_row"),
            )
            OpenVpnOptionDescription(stringResource(R.string.setting_openvpn_socket_buffer_desc))
            SettingDivider()

            SettingSwitchRow(
                title = stringResource(R.string.setting_openvpn_tcp_nodelay_label),
                subtitle = stringResource(R.string.setting_openvpn_tcp_nodelay_desc),
                icon = Icons.Outlined.Speed,
                checked = state.tcpNoDelay,
                onChecked = {
                    OpenVpnSettings.setTcpNoDelay(dataUtil, it)
                    refreshState()
                },
                modifier = Modifier.testTag("openvpn_tcp_nodelay_switch"),
            )
            SettingDivider()

            SettingSwitchRow(
                title = stringResource(R.string.setting_openvpn_fast_io_label),
                subtitle = stringResource(R.string.setting_openvpn_fast_io_desc),
                icon = Icons.Outlined.Speed,
                checked = state.fastIo,
                onChecked = {
                    OpenVpnSettings.setFastIo(dataUtil, it)
                    refreshState()
                },
                modifier = Modifier.testTag("openvpn_fast_io_switch"),
            )
            SettingDivider()

            SettingSwitchRow(
                title = stringResource(R.string.setting_openvpn_float_label),
                subtitle = stringResource(R.string.setting_openvpn_float_desc),
                icon = Icons.Outlined.Router,
                checked = state.useFloat,
                onChecked = {
                    OpenVpnSettings.setUseFloat(dataUtil, it)
                    refreshState()
                },
                modifier = Modifier.testTag("openvpn_float_switch"),
            )
            SettingDivider()

            SettingValueRow(
                title = stringResource(R.string.setting_openvpn_nobind_label),
                value = triStateLabel(state.nobindMode),
                subtitle = stringResource(R.string.setting_openvpn_nobind_desc),
                icon = Icons.Outlined.Hub,
                onClick = { showNobindPicker = true },
            )
            SettingDivider()

            SettingValueRow(
                title = stringResource(R.string.setting_openvpn_lzo_label),
                value = triStateLabel(state.lzoMode),
                subtitle = stringResource(R.string.setting_openvpn_lzo_desc),
                icon = Icons.Outlined.Compress,
                onClick = { showLzoPicker = true },
            )

            // ---- Group 2: Routing & Addressing ----
            OpenVpnGroupHeader(stringResource(R.string.setting_openvpn_group_routing))

            SettingValueRow(
                title = stringResource(R.string.setting_openvpn_ipv6_label),
                value = ipv6Label(state.ipv6Mode),
                subtitle = stringResource(R.string.setting_openvpn_ipv6_desc),
                icon = Icons.Outlined.Public,
                onClick = { showIpv6Picker = true },
            )
            SettingDivider()

            SettingSwitchRow(
                title = stringResource(R.string.setting_openvpn_block_unused_af_label),
                subtitle = stringResource(R.string.setting_openvpn_block_unused_af_desc),
                icon = Icons.Outlined.Shield,
                checked = state.blockUnusedAf,
                onChecked = {
                    OpenVpnSettings.setBlockUnusedAf(dataUtil, it)
                    refreshState()
                },
            )
            SettingDivider()

            SettingValueRow(
                title = stringResource(R.string.setting_openvpn_allow_lan_label),
                value = allowLanLabel(state.allowLocalLanMode),
                subtitle = stringResource(R.string.setting_openvpn_allow_lan_desc),
                icon = Icons.Outlined.Route,
                onClick = { showAllowLanPicker = true },
            )
            SettingDivider()

            SettingSwitchRow(
                title = stringResource(R.string.setting_openvpn_push_peer_info_label),
                subtitle = stringResource(R.string.setting_openvpn_push_peer_info_desc),
                icon = Icons.Outlined.Hub,
                checked = state.pushPeerInfo,
                onChecked = {
                    OpenVpnSettings.setPushPeerInfo(dataUtil, it)
                    refreshState()
                },
            )

            // ---- Group 3: Connection, Retry & Reconnect ----
            OpenVpnGroupHeader(stringResource(R.string.setting_openvpn_group_timing))

            SettingValueRow(
                title = stringResource(R.string.setting_openvpn_persist_tun_label),
                value = triStateLabel(state.persistTunMode),
                subtitle = stringResource(R.string.setting_openvpn_persist_tun_desc),
                icon = Icons.Outlined.Router,
                onClick = { showPersistTunPicker = true },
            )
            SettingDivider()

            SettingValueRow(
                title = stringResource(R.string.setting_openvpn_connect_retry_label),
                value = if (state.connectRetrySec == OpenVpnSettings.DEFAULT_CONNECT_RETRY_SEC) {
                    stringResource(R.string.setting_openvpn_profile_default)
                } else {
                    stringResource(R.string.setting_softether_seconds_value, state.connectRetrySec)
                },
                subtitle = stringResource(R.string.setting_openvpn_connect_retry_desc),
                icon = Icons.Outlined.Schedule,
                onClick = { showConnectRetryPicker = true },
            )
            SettingDivider()

            SettingValueRow(
                title = stringResource(R.string.setting_openvpn_connect_retry_max_label),
                value = when (state.connectRetryMax) {
                    OpenVpnSettings.DEFAULT_CONNECT_RETRY_MAX -> stringResource(R.string.setting_openvpn_profile_default)
                    -1 -> stringResource(R.string.setting_openvpn_connect_retry_unlimited)
                    else -> stringResource(R.string.setting_openvpn_connect_retry_count, state.connectRetryMax)
                },
                subtitle = stringResource(R.string.setting_openvpn_connect_retry_max_desc),
                icon = Icons.Outlined.Refresh,
                onClick = { showConnectRetryMaxPicker = true },
            )
            SettingDivider()

            SettingValueRow(
                title = stringResource(R.string.setting_openvpn_connect_retry_max_time_label),
                value = if (state.connectRetryMaxTimeSec == OpenVpnSettings.DEFAULT_CONNECT_RETRY_MAX_TIME_SEC) {
                    stringResource(R.string.setting_openvpn_profile_default)
                } else {
                    stringResource(R.string.setting_softether_seconds_value, state.connectRetryMaxTimeSec)
                },
                subtitle = stringResource(R.string.setting_openvpn_connect_retry_max_time_desc),
                icon = Icons.Outlined.Schedule,
                onClick = { showConnectRetryMaxTimePicker = true },
            )
            SettingDivider()

            SettingValueRow(
                title = stringResource(R.string.setting_openvpn_connect_timeout_label),
                value = if (state.connectTimeoutSec == OpenVpnSettings.DEFAULT_CONNECT_TIMEOUT_SEC) {
                    stringResource(R.string.setting_openvpn_profile_default)
                } else {
                    stringResource(R.string.setting_softether_seconds_value, state.connectTimeoutSec)
                },
                subtitle = stringResource(R.string.setting_openvpn_connect_timeout_desc),
                icon = Icons.Outlined.Timer,
                onClick = { showConnectTimeoutPicker = true },
                modifier = Modifier.testTag("openvpn_connect_timeout_row"),
            )
            SettingDivider()

            SettingValueRow(
                title = stringResource(R.string.setting_openvpn_auth_retry_label),
                value = authRetryLabel(state.authRetryMode),
                subtitle = stringResource(R.string.setting_openvpn_auth_retry_desc),
                icon = Icons.Outlined.VpnKey,
                onClick = { showAuthRetryPicker = true },
            )

            // ---- Group 4: Cryptography, TLS & Compatibility ----
            OpenVpnGroupHeader(stringResource(R.string.setting_openvpn_group_crypto))

            SettingValueRow(
                title = stringResource(R.string.setting_openvpn_compat_mode_label),
                value = compatLabel(state.compatMode),
                subtitle = stringResource(R.string.setting_openvpn_compat_desc),
                icon = Icons.Outlined.Tune,
                onClick = { showCompatModePicker = true },
            )
            SettingDivider()

            SettingValueRow(
                title = stringResource(R.string.setting_openvpn_ciphers_label),
                value = ciphersLabel(state.dataCiphersPreset),
                subtitle = stringResource(R.string.setting_openvpn_ciphers_desc),
                icon = Icons.Outlined.Lock,
                onClick = { showDataCiphersPicker = true },
                modifier = Modifier.testTag("openvpn_ciphers_row"),
            )
            SettingDivider()

            SettingSwitchRow(
                title = stringResource(R.string.setting_openvpn_legacy_provider_label),
                subtitle = stringResource(R.string.setting_openvpn_legacy_provider_desc),
                icon = Icons.Outlined.VpnKey,
                checked = state.useLegacyProvider,
                onChecked = {
                    OpenVpnSettings.setUseLegacyProvider(dataUtil, it)
                    refreshState()
                },
                modifier = Modifier.testTag("openvpn_legacy_provider_switch"),
            )
            SettingDivider()

            SettingValueRow(
                title = stringResource(R.string.setting_openvpn_tls_cert_profile_label),
                value = tlsCertProfileLabel(state.tlsCertProfile),
                subtitle = stringResource(R.string.setting_openvpn_tls_cert_profile_desc),
                icon = Icons.Outlined.Security,
                onClick = { showTlsCertProfilePicker = true },
            )
            SettingDivider()

            SettingValueRow(
                title = stringResource(R.string.setting_openvpn_server_cert_verify_label),
                value = serverCertVerifyLabel(state.serverCertVerifyMode),
                subtitle = stringResource(R.string.setting_openvpn_server_cert_verify_desc),
                icon = Icons.Outlined.VerifiedUser,
                onClick = { showServerCertVerifyPicker = true },
                modifier = Modifier.testTag("openvpn_server_cert_verify_row"),
            )
            SettingDivider()

            SettingValueRow(
                title = stringResource(R.string.setting_openvpn_custom_directives_label),
                value = if (state.customDirectives.isBlank()) {
                    stringResource(R.string.setting_openvpn_custom_directives_off)
                } else {
                    val count = state.customDirectives.lineSequence().count { it.isNotBlank() }
                    stringResource(R.string.setting_openvpn_custom_directives_count, count)
                },
                subtitle = stringResource(R.string.setting_openvpn_custom_directives_desc),
                icon = Icons.Outlined.EditNote,
                onClick = { showCustomDirectivesDialog = true },
                modifier = Modifier.testTag("openvpn_custom_directives_row"),
            )

            // Quick guide card
            Spacer(modifier = Modifier.height(8.dp))
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text(
                        text = stringResource(R.string.setting_openvpn_guide_title),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = stringResource(R.string.setting_openvpn_guide_body),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // Reset button
            Spacer(modifier = Modifier.height(10.dp))
            OutlinedButton(
                onClick = { resetDefaults() },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .testTag("openvpn_reset_defaults_button"),
            ) {
                Icon(
                    imageVector = Icons.Outlined.Refresh,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(stringResource(R.string.setting_openvpn_reset_defaults))
            }
            Spacer(modifier = Modifier.height(8.dp))
        }
    }

    // ---- Dialogs & Pickers ----
    if (showTunMtuPicker) {
        val values = OpenVpnSettings.TUN_MTU_OPTIONS
        SingleChoiceDialog(
            title = stringResource(R.string.setting_openvpn_tun_mtu_label),
            options = values.map { v ->
                if (v == OpenVpnSettings.DEFAULT_TUN_MTU) {
                    context.getString(R.string.setting_openvpn_profile_default)
                } else {
                    context.getString(R.string.setting_softether_mtu_value, v)
                }
            },
            selectedIndex = values.indexOf(state.tunMtu).coerceAtLeast(0),
            onSelect = { index ->
                OpenVpnSettings.setTunMtu(dataUtil, values[index])
                refreshState()
            },
            onDismiss = { showTunMtuPicker = false },
        )
    }

    if (showMssFixPicker) {
        val values = OpenVpnSettings.MSS_FIX_OPTIONS
        SingleChoiceDialog(
            title = stringResource(R.string.setting_openvpn_mssfix_label),
            options = values.map { v ->
                when (v) {
                    OpenVpnSettings.DEFAULT_MSS_FIX -> context.getString(R.string.setting_openvpn_profile_default)
                    0 -> context.getString(R.string.setting_openvpn_mssfix_off)
                    else -> context.getString(R.string.setting_softether_mtu_value, v)
                }
            },
            selectedIndex = values.indexOf(state.mssFix).coerceAtLeast(0),
            onSelect = { index ->
                OpenVpnSettings.setMssFix(dataUtil, values[index])
                refreshState()
            },
            onDismiss = { showMssFixPicker = false },
        )
    }

    if (showUdpFragmentPicker) {
        val values = OpenVpnSettings.UDP_FRAGMENT_OPTIONS
        SingleChoiceDialog(
            title = stringResource(R.string.setting_openvpn_udp_fragment_label),
            options = values.map { v ->
                if (v == OpenVpnSettings.DEFAULT_UDP_FRAGMENT) {
                    context.getString(R.string.setting_openvpn_udp_fragment_off)
                } else {
                    context.getString(R.string.setting_softether_mtu_value, v)
                }
            },
            selectedIndex = values.indexOf(state.udpFragment).coerceAtLeast(0),
            onSelect = { index ->
                OpenVpnSettings.setUdpFragment(dataUtil, values[index])
                refreshState()
            },
            onDismiss = { showUdpFragmentPicker = false },
        )
    }

    if (showSocketBufferPicker) {
        val values = OpenVpnSettings.SOCKET_BUFFER_OPTIONS
        SingleChoiceDialog(
            title = stringResource(R.string.setting_openvpn_socket_buffer_label),
            options = values.map { socketBufferLabel(it) },
            selectedIndex = values.indexOf(state.socketBufferPreset).coerceAtLeast(0),
            onSelect = { index ->
                OpenVpnSettings.setSocketBufferPreset(dataUtil, values[index])
                refreshState()
            },
            onDismiss = { showSocketBufferPicker = false },
        )
    }

    if (showNobindPicker) {
        val values = OpenVpnSettings.TRI_STATE_OPTIONS
        SingleChoiceDialog(
            title = stringResource(R.string.setting_openvpn_nobind_label),
            options = values.map { triStateLabel(it) },
            selectedIndex = values.indexOf(state.nobindMode).coerceAtLeast(0),
            onSelect = { index ->
                OpenVpnSettings.setNobindMode(dataUtil, values[index])
                refreshState()
            },
            onDismiss = { showNobindPicker = false },
        )
    }

    if (showLzoPicker) {
        val values = OpenVpnSettings.LZO_MODE_OPTIONS
        SingleChoiceDialog(
            title = stringResource(R.string.setting_openvpn_lzo_label),
            options = values.map { triStateLabel(it) },
            selectedIndex = values.indexOf(state.lzoMode).coerceAtLeast(0),
            onSelect = { index ->
                OpenVpnSettings.setLzoMode(dataUtil, values[index])
                refreshState()
            },
            onDismiss = { showLzoPicker = false },
        )
    }

    if (showIpv6Picker) {
        val values = OpenVpnSettings.IPV6_MODE_OPTIONS
        SingleChoiceDialog(
            title = stringResource(R.string.setting_openvpn_ipv6_label),
            options = values.map { ipv6Label(it) },
            selectedIndex = values.indexOf(state.ipv6Mode).coerceAtLeast(0),
            onSelect = { index ->
                OpenVpnSettings.setIpv6Mode(dataUtil, values[index])
                refreshState()
            },
            onDismiss = { showIpv6Picker = false },
        )
    }

    if (showAllowLanPicker) {
        val values = OpenVpnSettings.LOCAL_LAN_OPTIONS
        SingleChoiceDialog(
            title = stringResource(R.string.setting_openvpn_allow_lan_label),
            options = values.map { allowLanLabel(it) },
            selectedIndex = values.indexOf(state.allowLocalLanMode).coerceAtLeast(0),
            onSelect = { index ->
                OpenVpnSettings.setAllowLocalLanMode(dataUtil, values[index])
                refreshState()
            },
            onDismiss = { showAllowLanPicker = false },
        )
    }

    if (showPersistTunPicker) {
        val values = OpenVpnSettings.TRI_STATE_OPTIONS
        SingleChoiceDialog(
            title = stringResource(R.string.setting_openvpn_persist_tun_label),
            options = values.map { triStateLabel(it) },
            selectedIndex = values.indexOf(state.persistTunMode).coerceAtLeast(0),
            onSelect = { index ->
                OpenVpnSettings.setPersistTunMode(dataUtil, values[index])
                refreshState()
            },
            onDismiss = { showPersistTunPicker = false },
        )
    }

    if (showConnectRetryPicker) {
        val values = OpenVpnSettings.CONNECT_RETRY_OPTIONS
        SingleChoiceDialog(
            title = stringResource(R.string.setting_openvpn_connect_retry_label),
            options = values.map { v ->
                if (v == OpenVpnSettings.DEFAULT_CONNECT_RETRY_SEC) {
                    context.getString(R.string.setting_openvpn_profile_default)
                } else {
                    context.getString(R.string.setting_softether_seconds_value, v)
                }
            },
            selectedIndex = values.indexOf(state.connectRetrySec).coerceAtLeast(0),
            onSelect = { index ->
                OpenVpnSettings.setConnectRetrySec(dataUtil, values[index])
                refreshState()
            },
            onDismiss = { showConnectRetryPicker = false },
        )
    }

    if (showConnectRetryMaxPicker) {
        val values = OpenVpnSettings.CONNECT_RETRY_MAX_OPTIONS
        SingleChoiceDialog(
            title = stringResource(R.string.setting_openvpn_connect_retry_max_label),
            options = values.map { v ->
                when (v) {
                    OpenVpnSettings.DEFAULT_CONNECT_RETRY_MAX -> context.getString(R.string.setting_openvpn_profile_default)
                    -1 -> context.getString(R.string.setting_openvpn_connect_retry_unlimited)
                    else -> context.getString(R.string.setting_openvpn_connect_retry_count, v)
                }
            },
            selectedIndex = values.indexOf(state.connectRetryMax).coerceAtLeast(0),
            onSelect = { index ->
                OpenVpnSettings.setConnectRetryMax(dataUtil, values[index])
                refreshState()
            },
            onDismiss = { showConnectRetryMaxPicker = false },
        )
    }

    if (showConnectRetryMaxTimePicker) {
        val values = OpenVpnSettings.CONNECT_RETRY_MAX_TIME_OPTIONS
        SingleChoiceDialog(
            title = stringResource(R.string.setting_openvpn_connect_retry_max_time_label),
            options = values.map { v ->
                if (v == OpenVpnSettings.DEFAULT_CONNECT_RETRY_MAX_TIME_SEC) {
                    context.getString(R.string.setting_openvpn_profile_default)
                } else {
                    context.getString(R.string.setting_softether_seconds_value, v)
                }
            },
            selectedIndex = values.indexOf(state.connectRetryMaxTimeSec).coerceAtLeast(0),
            onSelect = { index ->
                OpenVpnSettings.setConnectRetryMaxTimeSec(dataUtil, values[index])
                refreshState()
            },
            onDismiss = { showConnectRetryMaxTimePicker = false },
        )
    }

    if (showConnectTimeoutPicker) {
        val values = OpenVpnSettings.CONNECT_TIMEOUT_OPTIONS
        SingleChoiceDialog(
            title = stringResource(R.string.setting_openvpn_connect_timeout_label),
            options = values.map { v ->
                if (v == OpenVpnSettings.DEFAULT_CONNECT_TIMEOUT_SEC) {
                    context.getString(R.string.setting_openvpn_profile_default)
                } else {
                    context.getString(R.string.setting_softether_seconds_value, v)
                }
            },
            selectedIndex = values.indexOf(state.connectTimeoutSec).coerceAtLeast(0),
            onSelect = { index ->
                OpenVpnSettings.setConnectTimeoutSec(dataUtil, values[index])
                refreshState()
            },
            onDismiss = { showConnectTimeoutPicker = false },
        )
    }

    if (showAuthRetryPicker) {
        val values = OpenVpnSettings.AUTH_RETRY_OPTIONS
        SingleChoiceDialog(
            title = stringResource(R.string.setting_openvpn_auth_retry_label),
            options = values.map { authRetryLabel(it) },
            selectedIndex = values.indexOf(state.authRetryMode).coerceAtLeast(0),
            onSelect = { index ->
                OpenVpnSettings.setAuthRetryMode(dataUtil, values[index])
                refreshState()
            },
            onDismiss = { showAuthRetryPicker = false },
        )
    }

    if (showCompatModePicker) {
        val values = OpenVpnSettings.COMPAT_MODE_OPTIONS
        SingleChoiceDialog(
            title = stringResource(R.string.setting_openvpn_compat_mode_label),
            options = values.map { compatLabel(it) },
            selectedIndex = values.indexOf(state.compatMode).coerceAtLeast(0),
            onSelect = { index ->
                OpenVpnSettings.setCompatMode(dataUtil, values[index])
                refreshState()
            },
            onDismiss = { showCompatModePicker = false },
        )
    }

    if (showDataCiphersPicker) {
        val values = OpenVpnSettings.DATA_CIPHERS_OPTIONS
        SingleChoiceDialog(
            title = stringResource(R.string.setting_openvpn_ciphers_label),
            options = values.map { ciphersLabel(it) },
            selectedIndex = values.indexOf(state.dataCiphersPreset).coerceAtLeast(0),
            onSelect = { index ->
                OpenVpnSettings.setDataCiphersPreset(dataUtil, values[index])
                refreshState()
            },
            onDismiss = { showDataCiphersPicker = false },
        )
    }

    if (showTlsCertProfilePicker) {
        val values = OpenVpnSettings.TLS_CERT_PROFILE_OPTIONS
        SingleChoiceDialog(
            title = stringResource(R.string.setting_openvpn_tls_cert_profile_label),
            options = values.map { tlsCertProfileLabel(it) },
            selectedIndex = values.indexOf(state.tlsCertProfile).coerceAtLeast(0),
            onSelect = { index ->
                OpenVpnSettings.setTlsCertProfile(dataUtil, values[index])
                refreshState()
            },
            onDismiss = { showTlsCertProfilePicker = false },
        )
    }

    if (showServerCertVerifyPicker) {
        val values = OpenVpnSettings.SERVER_CERT_VERIFY_OPTIONS
        SingleChoiceDialog(
            title = stringResource(R.string.setting_openvpn_server_cert_verify_label),
            options = values.map { serverCertVerifyLabel(it) },
            selectedIndex = values.indexOf(state.serverCertVerifyMode).coerceAtLeast(0),
            onSelect = { index ->
                OpenVpnSettings.setServerCertVerifyMode(dataUtil, values[index])
                refreshState()
            },
            onDismiss = { showServerCertVerifyPicker = false },
        )
    }

    if (showCustomDirectivesDialog) {
        OpenVpnCustomDirectivesDialog(
            state = state,
            onSave = { directives ->
                OpenVpnSettings.setCustomDirectives(dataUtil, directives)
                refreshState()
                showCustomDirectivesDialog = false
            },
            onDismiss = { showCustomDirectivesDialog = false },
        )
    }
}

@Composable
private fun OpenVpnCustomDirectivesDialog(
    state: OpenVpnSettingsState,
    onSave: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var input by remember { mutableStateOf(state.customDirectives) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.setting_openvpn_custom_directives_label)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(R.string.setting_openvpn_custom_directives_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    minLines = 3,
                    maxLines = 8,
                    label = { Text(stringResource(R.string.setting_openvpn_custom_directives_hint)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            Button(onClick = { onSave(input) }) {
                Text(stringResource(R.string.save))
            }
        },
        dismissButton = {
            Row {
                if (state.customDirectives.isNotBlank()) {
                    TextButton(onClick = { onSave("") }) {
                        Text(stringResource(R.string.setting_sstp_clear_disable))
                    }
                }
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.cancel))
                }
            }
        },
    )
}
