package vn.unlimit.vpngate.ui.screens.settings

import android.content.Intent
import android.os.Build
import android.util.Patterns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Route
import androidx.compose.material.icons.outlined.Router
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material.icons.outlined.Timer
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material.icons.outlined.VpnKey
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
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
import androidx.compose.runtime.mutableStateListOf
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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kittoku.osc.preference.SstpSettings
import kittoku.osc.preference.SstpSettingsState
import vn.unlimit.routing.IpCidr
import vn.unlimit.vpngate.R

private data class SstpNetworkPreset(
    val id: String,
    val labelRes: Int,
    val mtu: Int,
    val mru: Int,
    val tcpNoDelay: Boolean,
    val connectTimeoutSec: Int,
    val echoIntervalSec: Int,
    val reconnectionEnabled: Boolean,
    val reconnectionCount: Int,
    val reconnectionIntervalSec: Int,
)

private val SSTP_PRESETS = listOf(
    SstpNetworkPreset(
        id = "wifi",
        labelRes = R.string.setting_sstp_preset_wifi,
        mtu = 1500,
        mru = 1500,
        tcpNoDelay = true,
        connectTimeoutSec = 10,
        echoIntervalSec = 20,
        reconnectionEnabled = false,
        reconnectionCount = 3,
        reconnectionIntervalSec = 10,
    ),
    SstpNetworkPreset(
        id = "mobile",
        labelRes = R.string.setting_sstp_preset_mobile,
        mtu = 1360,
        mru = 1360,
        tcpNoDelay = true,
        connectTimeoutSec = 15,
        echoIntervalSec = 15,
        reconnectionEnabled = true,
        reconnectionCount = 3,
        reconnectionIntervalSec = 10,
    ),
    SstpNetworkPreset(
        id = "restricted",
        labelRes = R.string.setting_sstp_preset_restricted,
        mtu = 1280,
        mru = 1280,
        tcpNoDelay = true,
        connectTimeoutSec = 20,
        echoIntervalSec = 15,
        reconnectionEnabled = true,
        reconnectionCount = 5,
        reconnectionIntervalSec = 10,
    ),
)

@Composable
private fun SstpGroupHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 4.dp, top = 12.dp, bottom = 4.dp),
    )
}

@Composable
private fun SstpOptionDescription(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 4.dp, end = 4.dp, bottom = 6.dp),
    )
}

/**
 * Full MS-SSTP advanced settings panel embedded under Settings -> Connection & Protocols.
 * Every control persists directly to `sstpClient`'s [SstpSettings] / `OscPrefKey` store.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SstpSettingsSection(
    onFeedback: (String) -> Unit,
) {
    val context = LocalContext.current

    var expanded by remember { mutableStateOf(false) }
    var state by remember { mutableStateOf(SstpSettings.load(context)) }

    fun refreshState() {
        state = SstpSettings.load(context)
    }

    var showMtuPicker by remember { mutableStateOf(false) }
    var showMruPicker by remember { mutableStateOf(false) }
    var showStaticIpv4Dialog by remember { mutableStateOf(false) }
    var showSslVersionPicker by remember { mutableStateOf(false) }
    var showCustomSniDialog by remember { mutableStateOf(false) }
    var showCipherSuitesDialog by remember { mutableStateOf(false) }
    var showCustomCertDialog by remember { mutableStateOf(false) }
    var showAuthProtocolsDialog by remember { mutableStateOf(false) }
    var showAuthTimeoutPicker by remember { mutableStateOf(false) }
    var showProxyDialog by remember { mutableStateOf(false) }
    var showConnectTimeoutPicker by remember { mutableStateOf(false) }
    var showEchoIntervalPicker by remember { mutableStateOf(false) }
    var showReconnectCountPicker by remember { mutableStateOf(false) }
    var showReconnectIntervalPicker by remember { mutableStateOf(false) }
    var showCustomRoutesDialog by remember { mutableStateOf(false) }
    var showLogDirDialog by remember { mutableStateOf(false) }

    val certDirLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
            SstpSettings.setCertDirectory(context, true, uri)
            refreshState()
        }
    }

    val logDirLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            }
            SstpSettings.setSaveLog(context, true, uri)
            refreshState()
        }
    }

    fun applyPreset(preset: SstpNetworkPreset) {
        SstpSettings.setMtu(context, preset.mtu)
        SstpSettings.setMru(context, preset.mru)
        SstpSettings.setTcpNoDelay(context, preset.tcpNoDelay)
        SstpSettings.setConnectTimeoutSec(context, preset.connectTimeoutSec)
        SstpSettings.setEchoIntervalSec(context, preset.echoIntervalSec)
        SstpSettings.setReconnectionEnabled(context, preset.reconnectionEnabled)
        SstpSettings.setReconnectionCount(context, preset.reconnectionCount)
        SstpSettings.setReconnectionIntervalSec(context, preset.reconnectionIntervalSec)
        refreshState()
        val presetName = context.getString(preset.labelRes)
        onFeedback(context.getString(R.string.setting_sstp_preset_applied, presetName))
    }

    fun isPresetActive(preset: SstpNetworkPreset): Boolean =
        state.mtu == preset.mtu &&
            state.mru == preset.mru &&
            state.tcpNoDelay == preset.tcpNoDelay &&
            state.connectTimeoutSec == preset.connectTimeoutSec &&
            state.echoIntervalSec == preset.echoIntervalSec &&
            state.reconnectionEnabled == preset.reconnectionEnabled &&
            (!preset.reconnectionEnabled ||
                (state.reconnectionCount == preset.reconnectionCount &&
                    state.reconnectionIntervalSec == preset.reconnectionIntervalSec))

    fun resetDefaults() {
        state = SstpSettings.resetDefaults(context)
        onFeedback(context.getString(R.string.setting_sstp_reset_done))
    }

    // Expandable panel header
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 60.dp)
            .testTag("sstp_tuning_expand_row")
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
                text = stringResource(R.string.setting_sstp_title),
                style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = stringResource(R.string.setting_sstp_subtitle),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(modifier = Modifier.width(8.dp))
        Icon(
            imageVector = if (expanded) Icons.Outlined.KeyboardArrowUp else Icons.Outlined.KeyboardArrowDown,
            contentDescription = stringResource(R.string.setting_sstp_title),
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
                text = stringResource(R.string.setting_sstp_next_connect_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
            )

            // Quick network presets
            SstpGroupHeader(stringResource(R.string.setting_sstp_presets_label))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp, vertical = 4.dp),
            ) {
                SSTP_PRESETS.forEach { preset ->
                    FilterChip(
                        selected = isPresetActive(preset),
                        onClick = { applyPreset(preset) },
                        label = { Text(stringResource(preset.labelRes)) },
                        modifier = Modifier.testTag("sstp_preset_${preset.id}"),
                    )
                }
            }

            // ---- Group 1: Transport & Framing ----
            SstpGroupHeader(stringResource(R.string.setting_sstp_group_transport))

            SettingValueRow(
                title = stringResource(R.string.setting_sstp_mtu_label),
                value = if (state.mtu == SstpSettings.DEFAULT_MTU_VALUE) {
                    stringResource(R.string.setting_sstp_bytes_recommended, state.mtu)
                } else {
                    stringResource(R.string.setting_sstp_bytes_value, state.mtu)
                },
                icon = Icons.Outlined.Speed,
                onClick = { showMtuPicker = true },
            )
            SstpOptionDescription(stringResource(R.string.setting_sstp_mtu_desc))
            SettingDivider()

            SettingValueRow(
                title = stringResource(R.string.setting_sstp_mru_label),
                value = if (state.mru == SstpSettings.DEFAULT_MRU_VALUE) {
                    stringResource(R.string.setting_sstp_bytes_recommended, state.mru)
                } else {
                    stringResource(R.string.setting_sstp_bytes_value, state.mru)
                },
                icon = Icons.Outlined.Speed,
                onClick = { showMruPicker = true },
            )
            SstpOptionDescription(stringResource(R.string.setting_sstp_mru_desc))
            SettingDivider()

            SettingSwitchRow(
                title = stringResource(R.string.setting_sstp_tcp_nodelay_label),
                subtitle = stringResource(R.string.setting_sstp_tcp_nodelay_desc),
                icon = Icons.Outlined.Speed,
                checked = state.tcpNoDelay,
                onChecked = {
                    SstpSettings.setTcpNoDelay(context, it)
                    refreshState()
                },
                modifier = Modifier.testTag("sstp_tcp_nodelay_switch"),
            )
            SettingDivider()

            SettingSwitchRow(
                title = stringResource(R.string.setting_sstp_ipv4_label),
                subtitle = stringResource(R.string.setting_sstp_ipv4_desc),
                icon = Icons.Outlined.Public,
                checked = state.ipv4Enabled,
                onChecked = {
                    SstpSettings.setIpv4Enabled(context, it)
                    refreshState()
                },
            )
            SettingDivider()

            SettingSwitchRow(
                title = stringResource(R.string.setting_sstp_ipv6_label),
                subtitle = stringResource(R.string.setting_sstp_ipv6_desc),
                icon = Icons.Outlined.Public,
                checked = state.ipv6Enabled,
                onChecked = {
                    SstpSettings.setIpv6Enabled(context, it)
                    refreshState()
                },
            )
            SettingDivider()

            SettingValueRow(
                title = stringResource(R.string.setting_sstp_static_ipv4_label),
                value = if (state.requestStaticIpv4 && state.staticIpv4Address.isNotBlank()) {
                    state.staticIpv4Address
                } else {
                    stringResource(R.string.setting_sstp_custom_routes_off)
                },
                subtitle = stringResource(R.string.setting_sstp_static_ipv4_desc),
                icon = Icons.Outlined.Router,
                onClick = { showStaticIpv4Dialog = true },
            )
            SettingDivider()

            SettingSwitchRow(
                title = stringResource(R.string.setting_sstp_request_dns_label),
                subtitle = stringResource(R.string.setting_sstp_request_dns_desc),
                icon = Icons.Outlined.Dns,
                checked = state.requestDnsFromServer,
                onChecked = {
                    SstpSettings.setRequestDnsFromServer(context, it)
                    refreshState()
                },
            )

            // ---- Group 2: TLS & Security ----
            SstpGroupHeader(stringResource(R.string.setting_sstp_group_tls))

            SettingSwitchRow(
                title = stringResource(R.string.setting_sstp_ssl_verify_label),
                subtitle = stringResource(R.string.setting_sstp_ssl_verify_desc),
                icon = Icons.Outlined.VerifiedUser,
                checked = state.sslVerify,
                onChecked = {
                    SstpSettings.setSslVerify(context, it)
                    refreshState()
                },
                modifier = Modifier.testTag("sstp_ssl_verify_switch"),
            )
            SettingDivider()

            SettingValueRow(
                title = stringResource(R.string.setting_sstp_ssl_version_label),
                value = if (state.sslVersion == "DEFAULT") {
                    stringResource(R.string.setting_sstp_ssl_version_default)
                } else {
                    state.sslVersion
                },
                subtitle = stringResource(R.string.setting_sstp_ssl_version_desc),
                icon = Icons.Outlined.Security,
                onClick = { showSslVersionPicker = true },
            )
            SettingDivider()

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                SettingValueRow(
                    title = stringResource(R.string.setting_sstp_custom_sni_label),
                    value = if (state.useCustomSni && state.customSni.isNotBlank()) {
                        state.customSni
                    } else {
                        stringResource(R.string.setting_sstp_custom_routes_off)
                    },
                    subtitle = stringResource(R.string.setting_sstp_custom_sni_desc),
                    icon = Icons.Outlined.Lock,
                    onClick = { showCustomSniDialog = true },
                )
                SettingDivider()
            }

            SettingValueRow(
                title = stringResource(R.string.setting_sstp_cipher_suites_label),
                value = if (state.selectSuites && state.selectedSuites.isNotEmpty()) {
                    stringResource(
                        R.string.setting_sstp_cipher_suites_selected,
                        state.selectedSuites.size,
                    )
                } else {
                    stringResource(R.string.setting_sstp_cipher_suites_default)
                },
                subtitle = stringResource(R.string.setting_sstp_cipher_suites_desc),
                icon = Icons.Outlined.VpnKey,
                onClick = { showCipherSuitesDialog = true },
            )
            SettingDivider()

            SettingValueRow(
                title = stringResource(R.string.setting_sstp_custom_cert_label),
                value = if (state.specifyCertDir && state.certDirUri != null) {
                    stringResource(R.string.setting_sstp_custom_cert_configured)
                } else {
                    stringResource(R.string.setting_sstp_custom_cert_default)
                },
                subtitle = stringResource(R.string.setting_sstp_custom_cert_desc),
                icon = Icons.Outlined.FolderOpen,
                onClick = { showCustomCertDialog = true },
            )

            // ---- Group 3: PPP Authentication & Proxy ----
            SstpGroupHeader(stringResource(R.string.setting_sstp_group_ppp_proxy))

            SettingValueRow(
                title = stringResource(R.string.setting_sstp_auth_protocols_label),
                value = state.authProtocols.sorted().joinToString(", "),
                subtitle = stringResource(R.string.setting_sstp_auth_protocols_desc),
                icon = Icons.Outlined.VpnKey,
                onClick = { showAuthProtocolsDialog = true },
            )
            SettingDivider()

            SettingValueRow(
                title = stringResource(R.string.setting_sstp_auth_timeout_label),
                value = if (state.authTimeoutSec == SstpSettings.DEFAULT_AUTH_TIMEOUT_SEC) {
                    stringResource(R.string.setting_softether_seconds_recommended, state.authTimeoutSec)
                } else {
                    stringResource(R.string.setting_softether_seconds_value, state.authTimeoutSec)
                },
                subtitle = stringResource(R.string.setting_sstp_auth_timeout_desc),
                icon = Icons.Outlined.Timer,
                onClick = { showAuthTimeoutPicker = true },
            )
            SettingDivider()

            SettingValueRow(
                title = stringResource(R.string.setting_sstp_proxy_label),
                value = if (state.useProxy && state.proxyHostname.isNotBlank()) {
                    "${state.proxyHostname}:${state.proxyPort}"
                } else {
                    stringResource(R.string.setting_sstp_proxy_off)
                },
                subtitle = stringResource(R.string.setting_sstp_proxy_desc),
                icon = Icons.Outlined.Hub,
                onClick = { showProxyDialog = true },
            )

            // ---- Group 4: Timing, Reconnection, Routing & Logs ----
            SstpGroupHeader(stringResource(R.string.setting_sstp_group_timing_routing))

            SettingValueRow(
                title = stringResource(R.string.setting_sstp_connect_timeout_label),
                value = if (state.connectTimeoutSec == SstpSettings.DEFAULT_CONNECT_TIMEOUT_SEC) {
                    stringResource(R.string.setting_softether_seconds_recommended, state.connectTimeoutSec)
                } else {
                    stringResource(R.string.setting_softether_seconds_value, state.connectTimeoutSec)
                },
                subtitle = stringResource(R.string.setting_sstp_connect_timeout_desc),
                icon = Icons.Outlined.Timer,
                onClick = { showConnectTimeoutPicker = true },
            )
            SettingDivider()

            SettingValueRow(
                title = stringResource(R.string.setting_sstp_echo_interval_label),
                value = if (state.echoIntervalSec == SstpSettings.DEFAULT_ECHO_INTERVAL_SEC) {
                    stringResource(R.string.setting_softether_seconds_recommended, state.echoIntervalSec)
                } else {
                    stringResource(R.string.setting_softether_seconds_value, state.echoIntervalSec)
                },
                subtitle = stringResource(R.string.setting_sstp_echo_interval_desc),
                icon = Icons.Outlined.Schedule,
                onClick = { showEchoIntervalPicker = true },
            )
            SettingDivider()

            SettingSwitchRow(
                title = stringResource(R.string.setting_sstp_reconnect_label),
                subtitle = stringResource(R.string.setting_sstp_reconnect_desc),
                icon = Icons.Outlined.Refresh,
                checked = state.reconnectionEnabled,
                onChecked = {
                    SstpSettings.setReconnectionEnabled(context, it)
                    refreshState()
                },
            )

            if (state.reconnectionEnabled) {
                SettingDivider()
                SettingValueRow(
                    title = stringResource(R.string.setting_sstp_reconnect_count_label),
                    value = stringResource(
                        R.string.setting_sstp_reconnect_count_value,
                        state.reconnectionCount,
                    ),
                    icon = Icons.Outlined.Refresh,
                    onClick = { showReconnectCountPicker = true },
                )
                SettingDivider()
                SettingValueRow(
                    title = stringResource(R.string.setting_sstp_reconnect_interval_label),
                    value = stringResource(
                        R.string.setting_softether_seconds_value,
                        state.reconnectionIntervalSec,
                    ),
                    icon = Icons.Outlined.Schedule,
                    onClick = { showReconnectIntervalPicker = true },
                )
            }
            SettingDivider()

            SettingSwitchRow(
                title = stringResource(R.string.setting_sstp_default_route_label),
                subtitle = stringResource(R.string.setting_sstp_default_route_desc),
                icon = Icons.Outlined.Route,
                checked = state.addDefaultRoute,
                onChecked = {
                    SstpSettings.setAddDefaultRoute(context, it)
                    refreshState()
                },
            )
            SettingDivider()

            SettingSwitchRow(
                title = stringResource(R.string.setting_sstp_private_route_label),
                subtitle = stringResource(R.string.setting_sstp_private_route_desc),
                icon = Icons.Outlined.Router,
                checked = state.routePrivateAddresses,
                onChecked = {
                    SstpSettings.setRoutePrivateAddresses(context, it)
                    refreshState()
                },
            )
            SettingDivider()

            SettingValueRow(
                title = stringResource(R.string.setting_sstp_custom_routes_label),
                value = if (state.addCustomRoutes && state.customRoutes.isNotBlank()) {
                    val count = state.customRoutes.lineSequence().count { it.isNotBlank() }
                    stringResource(R.string.setting_sstp_custom_routes_count, count)
                } else {
                    stringResource(R.string.setting_sstp_custom_routes_off)
                },
                subtitle = stringResource(R.string.setting_sstp_custom_routes_desc),
                icon = Icons.Outlined.Route,
                onClick = { showCustomRoutesDialog = true },
            )
            SettingDivider()

            SettingValueRow(
                title = stringResource(R.string.setting_sstp_save_log_label),
                value = if (state.saveLog && state.logDirUri != null) {
                    stringResource(R.string.setting_sstp_save_log_on)
                } else {
                    stringResource(R.string.setting_sstp_save_log_off)
                },
                subtitle = stringResource(R.string.setting_sstp_save_log_desc),
                icon = Icons.Outlined.Description,
                onClick = { showLogDirDialog = true },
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
                        text = stringResource(R.string.setting_sstp_guide_title),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = stringResource(R.string.setting_sstp_guide_body),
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
                    .testTag("sstp_reset_defaults_button"),
            ) {
                Icon(
                    imageVector = Icons.Outlined.Refresh,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(stringResource(R.string.setting_sstp_reset_defaults))
            }
            Spacer(modifier = Modifier.height(8.dp))
        }
    }

    // ---- Dialogs & Pickers ----
    if (showMtuPicker) {
        val values = SstpSettings.MTU_OPTIONS
        SingleChoiceDialog(
            title = stringResource(R.string.setting_sstp_mtu_label),
            options = values.map { v ->
                if (v == SstpSettings.DEFAULT_MTU_VALUE) {
                    context.getString(R.string.setting_sstp_bytes_recommended, v)
                } else {
                    context.getString(R.string.setting_sstp_bytes_value, v)
                }
            },
            selectedIndex = values.indexOf(state.mtu).let {
                if (it < 0) values.indexOf(SstpSettings.DEFAULT_MTU_VALUE) else it
            },
            onSelect = { index ->
                SstpSettings.setMtu(context, values[index])
                refreshState()
            },
            onDismiss = { showMtuPicker = false },
        )
    }

    if (showMruPicker) {
        val values = SstpSettings.MRU_OPTIONS
        SingleChoiceDialog(
            title = stringResource(R.string.setting_sstp_mru_label),
            options = values.map { v ->
                if (v == SstpSettings.DEFAULT_MRU_VALUE) {
                    context.getString(R.string.setting_sstp_bytes_recommended, v)
                } else {
                    context.getString(R.string.setting_sstp_bytes_value, v)
                }
            },
            selectedIndex = values.indexOf(state.mru).let {
                if (it < 0) values.indexOf(SstpSettings.DEFAULT_MRU_VALUE) else it
            },
            onSelect = { index ->
                SstpSettings.setMru(context, values[index])
                refreshState()
            },
            onDismiss = { showMruPicker = false },
        )
    }

    if (showStaticIpv4Dialog) {
        SstpStaticIpv4Dialog(
            state = state,
            onSave = { enabled, addr ->
                SstpSettings.setStaticIpv4(context, enabled, addr)
                refreshState()
                showStaticIpv4Dialog = false
            },
            onDismiss = { showStaticIpv4Dialog = false },
        )
    }

    if (showSslVersionPicker) {
        val versions = remember { SstpSettings.getSupportedSslVersions() }
        SingleChoiceDialog(
            title = stringResource(R.string.setting_sstp_ssl_version_label),
            options = versions.map { v ->
                if (v == "DEFAULT") context.getString(R.string.setting_sstp_ssl_version_default) else v
            },
            selectedIndex = versions.indexOf(state.sslVersion).coerceAtLeast(0),
            onSelect = { index ->
                SstpSettings.setSslVersion(context, versions[index])
                refreshState()
            },
            onDismiss = { showSslVersionPicker = false },
        )
    }

    if (showCustomSniDialog) {
        SstpCustomSniDialog(
            state = state,
            onSave = { enabled, host ->
                SstpSettings.setCustomSni(context, enabled, host)
                refreshState()
                showCustomSniDialog = false
            },
            onDismiss = { showCustomSniDialog = false },
        )
    }

    if (showCipherSuitesDialog) {
        SstpCipherSuitesDialog(
            state = state,
            onSave = { enabled, suites ->
                SstpSettings.setCipherSuites(context, enabled, suites)
                refreshState()
                showCipherSuitesDialog = false
            },
            onDismiss = { showCipherSuitesDialog = false },
        )
    }

    if (showCustomCertDialog) {
        SstpFolderDialog(
            title = stringResource(R.string.setting_sstp_custom_cert_label),
            body = stringResource(R.string.setting_sstp_custom_cert_desc),
            currentUriLabel = state.certDirUri?.lastPathSegment ?: state.certDirUri?.toString(),
            onPickFolder = {
                showCustomCertDialog = false
                certDirLauncher.launch(state.certDirUri)
            },
            onClear = {
                SstpSettings.setCertDirectory(context, false, null)
                refreshState()
                showCustomCertDialog = false
            },
            onDismiss = { showCustomCertDialog = false },
        )
    }

    if (showAuthProtocolsDialog) {
        SstpAuthProtocolsDialog(
            selected = state.authProtocols,
            onSave = { chosen ->
                SstpSettings.setAuthProtocols(context, chosen)
                refreshState()
                showAuthProtocolsDialog = false
            },
            onDismiss = { showAuthProtocolsDialog = false },
        )
    }

    if (showAuthTimeoutPicker) {
        val values = SstpSettings.AUTH_TIMEOUT_OPTIONS
        SingleChoiceDialog(
            title = stringResource(R.string.setting_sstp_auth_timeout_label),
            options = values.map { v ->
                if (v == SstpSettings.DEFAULT_AUTH_TIMEOUT_SEC) {
                    context.getString(R.string.setting_softether_seconds_recommended, v)
                } else {
                    context.getString(R.string.setting_softether_seconds_value, v)
                }
            },
            selectedIndex = values.indexOf(state.authTimeoutSec).coerceAtLeast(0),
            onSelect = { index ->
                SstpSettings.setAuthTimeoutSec(context, values[index])
                refreshState()
            },
            onDismiss = { showAuthTimeoutPicker = false },
        )
    }

    if (showProxyDialog) {
        SstpProxyDialog(
            state = state,
            onSave = { enabled, host, port, user, pass ->
                SstpSettings.setProxyConfig(context, enabled, host, port, user, pass)
                refreshState()
                showProxyDialog = false
            },
            onDismiss = { showProxyDialog = false },
        )
    }

    if (showConnectTimeoutPicker) {
        val values = SstpSettings.CONNECT_TIMEOUT_OPTIONS
        SingleChoiceDialog(
            title = stringResource(R.string.setting_sstp_connect_timeout_label),
            options = values.map { v ->
                if (v == SstpSettings.DEFAULT_CONNECT_TIMEOUT_SEC) {
                    context.getString(R.string.setting_softether_seconds_recommended, v)
                } else {
                    context.getString(R.string.setting_softether_seconds_value, v)
                }
            },
            selectedIndex = values.indexOf(state.connectTimeoutSec).let {
                if (it < 0) values.indexOf(SstpSettings.DEFAULT_CONNECT_TIMEOUT_SEC) else it
            },
            onSelect = { index ->
                SstpSettings.setConnectTimeoutSec(context, values[index])
                refreshState()
            },
            onDismiss = { showConnectTimeoutPicker = false },
        )
    }

    if (showEchoIntervalPicker) {
        val values = SstpSettings.ECHO_INTERVAL_OPTIONS
        SingleChoiceDialog(
            title = stringResource(R.string.setting_sstp_echo_interval_label),
            options = values.map { v ->
                if (v == SstpSettings.DEFAULT_ECHO_INTERVAL_SEC) {
                    context.getString(R.string.setting_softether_seconds_recommended, v)
                } else {
                    context.getString(R.string.setting_softether_seconds_value, v)
                }
            },
            selectedIndex = values.indexOf(state.echoIntervalSec).let {
                if (it < 0) values.indexOf(SstpSettings.DEFAULT_ECHO_INTERVAL_SEC) else it
            },
            onSelect = { index ->
                SstpSettings.setEchoIntervalSec(context, values[index])
                refreshState()
            },
            onDismiss = { showEchoIntervalPicker = false },
        )
    }

    if (showReconnectCountPicker) {
        val values = SstpSettings.RECONNECT_COUNT_OPTIONS
        SingleChoiceDialog(
            title = stringResource(R.string.setting_sstp_reconnect_count_label),
            options = values.map { context.getString(R.string.setting_sstp_reconnect_count_value, it) },
            selectedIndex = values.indexOf(state.reconnectionCount).coerceAtLeast(0),
            onSelect = { index ->
                SstpSettings.setReconnectionCount(context, values[index])
                refreshState()
            },
            onDismiss = { showReconnectCountPicker = false },
        )
    }

    if (showReconnectIntervalPicker) {
        val values = SstpSettings.RECONNECT_INTERVAL_OPTIONS
        SingleChoiceDialog(
            title = stringResource(R.string.setting_sstp_reconnect_interval_label),
            options = values.map { context.getString(R.string.setting_softether_seconds_value, it) },
            selectedIndex = values.indexOf(state.reconnectionIntervalSec).coerceAtLeast(0),
            onSelect = { index ->
                SstpSettings.setReconnectionIntervalSec(context, values[index])
                refreshState()
            },
            onDismiss = { showReconnectIntervalPicker = false },
        )
    }

    if (showCustomRoutesDialog) {
        SstpCustomRoutesDialog(
            state = state,
            onSave = { enabled, routes ->
                SstpSettings.setCustomRoutes(context, enabled, routes)
                refreshState()
                showCustomRoutesDialog = false
            },
            onDismiss = { showCustomRoutesDialog = false },
        )
    }

    if (showLogDirDialog) {
        SstpFolderDialog(
            title = stringResource(R.string.setting_sstp_save_log_label),
            body = stringResource(R.string.setting_sstp_save_log_desc),
            currentUriLabel = state.logDirUri?.lastPathSegment ?: state.logDirUri?.toString(),
            onPickFolder = {
                showLogDirDialog = false
                logDirLauncher.launch(state.logDirUri)
            },
            onClear = {
                SstpSettings.setSaveLog(context, false, null)
                refreshState()
                showLogDirDialog = false
            },
            onDismiss = { showLogDirDialog = false },
        )
    }
}

@Composable
private fun SstpStaticIpv4Dialog(
    state: SstpSettingsState,
    onSave: (Boolean, String) -> Unit,
    onDismiss: () -> Unit,
) {
    var input by remember { mutableStateOf(state.staticIpv4Address) }
    var errorText by remember { mutableStateOf<String?>(null) }
    val invalidMsg = stringResource(R.string.setting_sstp_static_ipv4_invalid)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.setting_sstp_static_ipv4_label)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(R.string.setting_sstp_static_ipv4_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = input,
                    onValueChange = {
                        input = it
                        errorText = null
                    },
                    singleLine = true,
                    label = { Text(stringResource(R.string.setting_sstp_static_ipv4_hint)) },
                    isError = errorText != null,
                    supportingText = errorText?.let { msg -> { Text(msg) } },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val trimmed = input.trim()
                    if (trimmed.isEmpty()) {
                        onSave(false, "")
                    } else if (Patterns.IP_ADDRESS.matcher(trimmed).matches() && ':' !in trimmed) {
                        onSave(true, trimmed)
                    } else {
                        errorText = invalidMsg
                    }
                },
            ) {
                Text(stringResource(R.string.save))
            }
        },
        dismissButton = {
            Row {
                if (state.requestStaticIpv4) {
                    TextButton(onClick = { onSave(false, "") }) {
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

@Composable
private fun SstpCustomSniDialog(
    state: SstpSettingsState,
    onSave: (Boolean, String) -> Unit,
    onDismiss: () -> Unit,
) {
    var input by remember { mutableStateOf(state.customSni) }
    var errorText by remember { mutableStateOf<String?>(null) }
    val invalidMsg = stringResource(R.string.setting_sstp_proxy_invalid)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.setting_sstp_custom_sni_label)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(R.string.setting_sstp_custom_sni_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = input,
                    onValueChange = {
                        input = it
                        errorText = null
                    },
                    singleLine = true,
                    label = { Text(stringResource(R.string.setting_sstp_custom_sni_hint)) },
                    isError = errorText != null,
                    supportingText = errorText?.let { msg -> { Text(msg) } },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val trimmed = input.trim()
                    if (trimmed.isEmpty()) {
                        onSave(false, "")
                    } else if (SstpSettings.isValidProxyHost(trimmed)) {
                        onSave(true, trimmed)
                    } else {
                        errorText = invalidMsg
                    }
                },
            ) {
                Text(stringResource(R.string.save))
            }
        },
        dismissButton = {
            Row {
                if (state.useCustomSni) {
                    TextButton(onClick = { onSave(false, "") }) {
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

@Composable
private fun SstpCipherSuitesDialog(
    state: SstpSettingsState,
    onSave: (Boolean, Set<String>) -> Unit,
    onDismiss: () -> Unit,
) {
    val allSuites = remember { SstpSettings.getSupportedCipherSuites() }
    val selected = remember { mutableStateListOf<String>().apply { addAll(state.selectedSuites) } }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.setting_sstp_cipher_suites_label)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 360.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                allSuites.forEach { suite ->
                    val checked = suite in selected
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .clickable {
                                if (checked) selected.remove(suite) else selected.add(suite)
                            }
                            .padding(vertical = 4.dp),
                    ) {
                        Checkbox(checked = checked, onCheckedChange = null)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = suite,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val set = selected.toSet()
                    onSave(set.isNotEmpty(), set)
                },
            ) {
                Text(stringResource(R.string.save))
            }
        },
        dismissButton = {
            Row {
                if (state.selectSuites || selected.isNotEmpty()) {
                    TextButton(onClick = { onSave(false, emptySet()) }) {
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

@Composable
private fun SstpAuthProtocolsDialog(
    selected: Set<String>,
    onSave: (Set<String>) -> Unit,
    onDismiss: () -> Unit,
) {
    val chosen = remember { mutableStateListOf<String>().apply { addAll(selected) } }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.setting_sstp_auth_protocols_label)) },
        text = {
            Column {
                SstpSettings.AUTH_PROTOCOL_OPTIONS.forEach { proto ->
                    val isChecked = proto in chosen
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .clickable {
                                if (isChecked) {
                                    if (chosen.size > 1) chosen.remove(proto)
                                } else {
                                    chosen.add(proto)
                                }
                            }
                            .padding(vertical = 4.dp),
                    ) {
                        Checkbox(checked = isChecked, onCheckedChange = null)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = proto,
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = chosen.isNotEmpty(),
                onClick = { onSave(chosen.toSet()) },
            ) {
                Text(stringResource(R.string.save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}

@Composable
private fun SstpProxyDialog(
    state: SstpSettingsState,
    onSave: (Boolean, String, Int, String, String) -> Unit,
    onDismiss: () -> Unit,
) {
    var host by remember { mutableStateOf(state.proxyHostname) }
    var portText by remember { mutableStateOf(state.proxyPort.toString()) }
    var username by remember { mutableStateOf(state.proxyUsername) }
    var password by remember { mutableStateOf(state.proxyPassword) }
    var errorText by remember { mutableStateOf<String?>(null) }
    val invalidMsg = stringResource(R.string.setting_sstp_proxy_invalid)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.setting_sstp_proxy_label)) },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.verticalScroll(rememberScrollState()),
            ) {
                OutlinedTextField(
                    value = host,
                    onValueChange = {
                        host = it
                        errorText = null
                    },
                    singleLine = true,
                    label = { Text(stringResource(R.string.setting_sstp_proxy_host)) },
                    isError = errorText != null,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = portText,
                    onValueChange = {
                        portText = it.filter { ch -> ch.isDigit() }
                        errorText = null
                    },
                    singleLine = true,
                    label = { Text(stringResource(R.string.setting_sstp_proxy_port)) },
                    isError = errorText != null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = username,
                    onValueChange = { username = it },
                    singleLine = true,
                    label = { Text(stringResource(R.string.setting_sstp_proxy_user)) },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    singleLine = true,
                    label = { Text(stringResource(R.string.setting_sstp_proxy_pass)) },
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (errorText != null) {
                    Text(
                        text = errorText!!,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val trimmedHost = host.trim()
                    val parsedPort = portText.toIntOrNull()
                    if (trimmedHost.isEmpty()) {
                        onSave(false, "", 8080, "", "")
                    } else if (SstpSettings.isValidProxyHost(trimmedHost) && parsedPort != null && parsedPort in 1..65535) {
                        onSave(true, trimmedHost, parsedPort, username.trim(), password)
                    } else {
                        errorText = invalidMsg
                    }
                },
            ) {
                Text(stringResource(R.string.save))
            }
        },
        dismissButton = {
            Row {
                if (state.useProxy) {
                    TextButton(onClick = { onSave(false, "", 8080, "", "") }) {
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

@Composable
private fun SstpCustomRoutesDialog(
    state: SstpSettingsState,
    onSave: (Boolean, String) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    var input by remember { mutableStateOf(state.customRoutes) }
    var errorText by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.setting_sstp_custom_routes_label)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(R.string.setting_sstp_custom_routes_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = input,
                    onValueChange = {
                        input = it
                        errorText = null
                    },
                    minLines = 3,
                    maxLines = 6,
                    label = { Text(stringResource(R.string.setting_sstp_custom_routes_hint)) },
                    isError = errorText != null,
                    supportingText = errorText?.let { msg -> { Text(msg) } },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val lines = input.lineSequence()
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                        .toList()
                    if (lines.isEmpty()) {
                        onSave(false, "")
                        return@Button
                    }
                    val bad = lines.firstOrNull { IpCidr.parse(it) == null }
                    if (bad != null) {
                        errorText = context.getString(R.string.setting_sstp_custom_routes_invalid, bad)
                    } else {
                        onSave(true, lines.joinToString("\n"))
                    }
                },
            ) {
                Text(stringResource(R.string.save))
            }
        },
        dismissButton = {
            Row {
                if (state.addCustomRoutes) {
                    TextButton(onClick = { onSave(false, "") }) {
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

@Composable
private fun SstpFolderDialog(
    title: String,
    body: String,
    currentUriLabel: String?,
    onPickFolder: () -> Unit,
    onClear: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = body,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (!currentUriLabel.isNullOrBlank()) {
                    Text(
                        text = currentUriLabel,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        },
        confirmButton = {
            Button(onClick = onPickFolder) {
                Text(stringResource(R.string.setting_sstp_choose_folder))
            }
        },
        dismissButton = {
            Row {
                if (!currentUriLabel.isNullOrBlank()) {
                    TextButton(onClick = onClear) {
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
