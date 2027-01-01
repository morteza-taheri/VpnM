package vn.unlimit.vpngate.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.NetworkCheck
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.outlined.StarBorder
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.VpnKey
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import vn.unlimit.vpngate.R
import vn.unlimit.vpngate.models.VPNGateConnection
import vn.unlimit.vpngate.network.ReachabilityResult
import vn.unlimit.vpngate.repository.OpenVpnProfileManager
import vn.unlimit.vpngate.repository.OpenVpnProfileStatus
import vn.unlimit.vpngate.ui.theme.ExtendedTheme
import vn.unlimit.vpngate.ui.theme.MonospaceStyle
import vn.unlimit.vpngate.ui.theme.rememberWindowMetrics
import vn.unlimit.vpngate.utils.DataUtil

/** Highlight of the server the app is currently connecting to / connected to. */
enum class ServerCardHighlight { CONNECTING, CONNECTED }

/**
 * Modern server card styled to match AutoModeScreen's atmospheric card design:
 * - State-tinted header gradient when active/connecting
 * - Flag + Country + ISO code + Hostname + Pinned/Status pills
 * - Monospace IP + Score + Logging policy + Operator / Total Users metadata
 * - 4-metric labeled strip (Speed, Ping, Sessions, Uptime with proper units)
 * - Unambiguous protocol badges (`OpenVPN TCP :port`, `OpenVPN UDP :port`,
 *   `SoftEther TCP :port`, `SoftEther UDP`, `SSTP :port`, `L2TP`) + OVPN profile state
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ServerCard(
    connection: VPNGateConnection,
    dataUtil: DataUtil?,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    modifier: Modifier = Modifier,
    reachability: ReachabilityResult? = null,
    highlight: ServerCardHighlight? = null,
    pinned: Boolean = false,
    favourite: Boolean = false,
    onToggleFavourite: (() -> Unit)? = null,
    onDownloadOpenVpn: (() -> Unit)? = null,
    profileDownloadStatus: OpenVpnProfileStatus = OpenVpnProfileStatus.IDLE,
) {
    val baseUrl = dataUtil?.baseUrl ?: "https://www.vpngate.net"
    val extended = ExtendedTheme
    val activeAccent = when (highlight) {
        ServerCardHighlight.CONNECTED -> extended.autoConnected
        ServerCardHighlight.CONNECTING -> extended.autoConnecting
        null -> null
    }
    val reachabilityColor = if (reachability?.isReachable == true) {
        extended.autoConnected
    } else {
        MaterialTheme.colorScheme.error
    }

    val cardColor = MaterialTheme.colorScheme.surfaceContainer
    val headerWash = when {
        highlight == ServerCardHighlight.CONNECTED -> extended.autoConnected.copy(alpha = 0.12f)
        highlight == ServerCardHighlight.CONNECTING -> extended.autoConnecting.copy(alpha = 0.12f)
        pinned -> MaterialTheme.colorScheme.primary.copy(alpha = 0.06f)
        else -> Color.Transparent
    }
    val cardBorder = when {
        activeAccent != null -> BorderStroke(1.5.dp, activeAccent.copy(alpha = 0.72f))
        pinned -> BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f))
        else -> BorderStroke(0.75.dp, extended.cardBorder)
    }

    val metrics = rememberWindowMetrics()
    val flagSize = if (metrics.isCompactWidth) 38.dp else 42.dp
    val hPad = if (metrics.isCompactWidth) 12.dp else 14.dp
    val vPad = if (metrics.isCompactWidth) 11.dp else 13.dp

    val protocolBadges = remember(connection) { ProtocolBadges.forConnection(connection) }
    val supportsOpenVpn = remember(connection) { supportsOpenVpnProtocol(connection) }
    val openVpnReady = remember(connection.openVpnConfigData, profileDownloadStatus) {
        hasEmbeddedOpenVpnProfile(connection, profileDownloadStatus)
    }
    val openVpnDownloadable = remember(connection, openVpnReady) {
        !openVpnReady && OpenVpnProfileManager.canDownloadOnDemand(connection)
    }
    val uptimeShort = remember(connection.uptime) { formatUpTimeShort(connection.uptime) }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick,
            )
            .testTag("server_card"),
        shape = RoundedCornerShape(20.dp),
        color = cardColor,
        border = cardBorder,
        shadowElevation = if (highlight != null) 2.dp else 0.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(
                    Brush.verticalGradient(
                        colors = listOf(headerWash, Color.Transparent),
                    ),
                )
                .padding(horizontal = hPad, vertical = vPad),
        ) {
            // ── Header Row: Flag + Country/ISO/Pin + Host + 48dp Actions ──
            Row(verticalAlignment = Alignment.CenterVertically) {
                FlagImage(
                    url = "$baseUrl/images/flags/${connection.countryShort?.uppercase() ?: ""}.png",
                    countryCode = connection.countryShort,
                    modifier = Modifier.size(flagSize),
                    corner = if (metrics.isCompactWidth) 9.dp else 11.dp,
                )
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .padding(start = 11.dp, end = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            connection.countryLong?.takeIf { it.isNotBlank() }
                                ?: connection.countryShort?.uppercase()
                                ?: "",
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        connection.countryShort?.trim()?.uppercase()?.takeIf { it.length == 2 }?.let { iso ->
                            Surface(
                                shape = RoundedCornerShape(5.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerHighest,
                            ) {
                                Text(
                                    text = iso,
                                    style = MaterialTheme.typography.labelSmall.copy(
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Bold,
                                    ),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                                )
                            }
                        }
                        if (pinned) {
                            Surface(
                                shape = RoundedCornerShape(6.dp),
                                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.88f),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.5.dp),
                                ) {
                                    Icon(
                                        Icons.Filled.PushPin,
                                        contentDescription = null,
                                        modifier = Modifier.size(10.dp),
                                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                    )
                                    Text(
                                        text = stringResource(R.string.server_pinned_badge),
                                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                                        maxLines = 1,
                                    )
                                }
                            }
                        }
                    }
                    Text(
                        connection.calculateHostName,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                // Trailing quick actions (strictly 48.dp interactive touch targets)
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(0.dp),
                ) {
                    if (onDownloadOpenVpn != null) {
                        IconButton(
                            onClick = onDownloadOpenVpn,
                            enabled = profileDownloadStatus != OpenVpnProfileStatus.DOWNLOADING,
                            modifier = Modifier
                                .size(48.dp)
                                .testTag("server_card_download_ovpn_button"),
                        ) {
                            when (profileDownloadStatus) {
                                OpenVpnProfileStatus.DOWNLOADING -> CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    strokeWidth = 2.dp,
                                )
                                OpenVpnProfileStatus.DOWNLOADED -> Icon(
                                    imageVector = Icons.Filled.CheckCircle,
                                    contentDescription = stringResource(R.string.openvpn_profile_downloaded),
                                    tint = extended.autoConnected,
                                    modifier = Modifier.size(20.dp),
                                )
                                OpenVpnProfileStatus.FAILED -> Icon(
                                    imageVector = Icons.Filled.Refresh,
                                    contentDescription = stringResource(R.string.openvpn_profile_download_failed),
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(20.dp),
                                )
                                else -> Icon(
                                    imageVector = Icons.Filled.CloudDownload,
                                    contentDescription = stringResource(R.string.openvpn_profile_download),
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                        }
                    }
                    if (onToggleFavourite != null) {
                        IconToggleButton(
                            checked = favourite,
                            onCheckedChange = { onToggleFavourite() },
                            modifier = Modifier
                                .size(48.dp)
                                .testTag("server_card_favourite_button"),
                        ) {
                            Icon(
                                imageVector = if (favourite) {
                                    Icons.Filled.Star
                                } else {
                                    Icons.Outlined.StarBorder
                                },
                                contentDescription = stringResource(
                                    if (favourite) {
                                        R.string.server_favourite_remove
                                    } else {
                                        R.string.server_favourite_add
                                    },
                                ),
                                tint = if (favourite) {
                                    extended.starGold
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f)
                                },
                                modifier = Modifier.size(22.dp),
                            )
                        }
                    }
                }
            }

            // ── Secondary identity & provenance row ──
            Spacer(modifier = Modifier.height(6.dp))
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                highlight?.let {
                    ActiveServerBadge(it)
                }
                if (!connection.ip.isNullOrBlank()) {
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    ) {
                        Text(
                            connection.ip.orEmpty(),
                            style = MonospaceStyle.copy(
                                fontSize = if (metrics.isCompactWidth) 10.5.sp else 11.5.sp,
                                fontFeatureSettings = "tnum",
                            ),
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                }
                Text(
                    stringResource(R.string.score_short) + " " + connection.scoreAsString,
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontFeatureSettings = "tnum",
                        fontWeight = FontWeight.Medium,
                    ),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
                connection.logType?.trim()?.takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }?.let { policy ->
                    Text(
                        "·",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.outline,
                    )
                    Text(
                        text = stringResource(R.string.server_log_policy_label, policy),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (connection.totalUser > 0) {
                    Text(
                        "·",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.outline,
                    )
                    Text(
                        text = stringResource(R.string.server_total_users_short, connection.totalUser),
                        style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
                if (reachability != null) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Icon(
                            imageVector = if (reachability.isReachable) {
                                Icons.Filled.CheckCircle
                            } else {
                                Icons.Filled.ErrorOutline
                            },
                            contentDescription = null,
                            modifier = Modifier.size(12.dp),
                            tint = reachabilityColor,
                        )
                        Text(
                            text = if (reachability.isReachable) {
                                stringResource(R.string.reachability_reachable, reachability.rttMs)
                            } else {
                                stringResource(R.string.reachability_unreachable)
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = reachabilityColor,
                            maxLines = 1,
                        )
                    }
                }
            }

            // ── Structured Metrics Strip (labeled speed, ping, sessions, uptime) ──
            Spacer(modifier = Modifier.height(10.dp))
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                border = BorderStroke(0.5.dp, extended.cardBorder.copy(alpha = 0.7f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (metrics.isVeryCompactWidth || metrics.isLargeFontScale) {
                    Column(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            ServerMetricItem(
                                icon = Icons.Filled.Speed,
                                label = stringResource(R.string.server_metric_speed_label),
                                value = "${connection.calculateSpeed} ${stringResource(R.string.speed_unit)}",
                                iconTint = extended.autoConnected,
                                modifier = Modifier.weight(1f),
                            )
                            ServerMetricItem(
                                icon = Icons.Filled.NetworkCheck,
                                label = stringResource(R.string.server_metric_ping_label),
                                value = "${connection.pingAsString} ${stringResource(R.string.ping_unit)}",
                                iconTint = MaterialTheme.colorScheme.tertiary,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            ServerMetricItem(
                                icon = Icons.Filled.Storage,
                                label = stringResource(R.string.server_metric_sessions_label),
                                value = connection.numVpnSessionAsString,
                                iconTint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.weight(1f),
                            )
                            ServerMetricItem(
                                icon = Icons.Filled.Bolt,
                                label = stringResource(R.string.server_metric_uptime_label),
                                value = uptimeShort,
                                iconTint = extended.autoConnecting,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                } else {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        ServerMetricItem(
                            icon = Icons.Filled.Speed,
                            label = stringResource(R.string.server_metric_speed_label),
                            value = "${connection.calculateSpeed} ${stringResource(R.string.speed_unit)}",
                            iconTint = extended.autoConnected,
                            modifier = Modifier.weight(1.25f),
                        )
                        ServerMetricItem(
                            icon = Icons.Filled.NetworkCheck,
                            label = stringResource(R.string.server_metric_ping_label),
                            value = "${connection.pingAsString} ${stringResource(R.string.ping_unit)}",
                            iconTint = MaterialTheme.colorScheme.tertiary,
                            modifier = Modifier.weight(0.9f),
                        )
                        ServerMetricItem(
                            icon = Icons.Filled.Storage,
                            label = stringResource(R.string.server_metric_sessions_label),
                            value = connection.numVpnSessionAsString,
                            iconTint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.weight(0.8f),
                        )
                        ServerMetricItem(
                            icon = Icons.Filled.Bolt,
                            label = stringResource(R.string.server_metric_uptime_label),
                            value = uptimeShort,
                            iconTint = extended.autoConnecting,
                            modifier = Modifier.weight(0.75f),
                        )
                    }
                }
            }

            // ── Operator subtitle if present ──
            connection.operator?.trim()?.takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }?.let { op ->
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = op,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            // ── Unambiguous Protocol Badges + OpenVPN Profile State ──
            if (protocolBadges.isNotEmpty() || supportsOpenVpn) {
                HorizontalDivider(
                    modifier = Modifier.padding(top = 8.dp, bottom = 7.dp),
                    thickness = 0.5.dp,
                    color = extended.cardBorder.copy(alpha = 0.6f),
                )
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    protocolBadges.forEach { badge ->
                        val isOpenVpn = badge.startsWith("OpenVPN", ignoreCase = true)
                        ProtocolBadge(
                            text = badge,
                            leadingIcon = if (isOpenVpn) Icons.Rounded.VpnKey else null,
                        )
                    }
                    if (supportsOpenVpn && (openVpnReady || openVpnDownloadable)) {
                        OpenVpnProfileStatusPill(
                            ready = openVpnReady,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ServerMetricItem(
    icon: ImageVector,
    label: String,
    value: String,
    iconTint: Color,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(1.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(12.dp),
                tint = iconTint,
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            text = value,
            style = MaterialTheme.typography.labelMedium.copy(
                fontWeight = FontWeight.SemiBold,
                fontFeatureSettings = "tnum",
            ),
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun OpenVpnProfileStatusPill(ready: Boolean) {
    val accent = if (ready) ExtendedTheme.autoConnected else MaterialTheme.colorScheme.primary
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = accent.copy(alpha = 0.10f),
        border = BorderStroke(0.5.dp, accent.copy(alpha = 0.30f)),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Icon(
                imageVector = if (ready) Icons.Rounded.CheckCircle else Icons.Rounded.CloudDownload,
                contentDescription = null,
                modifier = Modifier.size(11.dp),
                tint = accent,
            )
            Text(
                text = stringResource(
                    if (ready) R.string.server_openvpn_ready_badge else R.string.server_openvpn_downloadable_badge,
                ),
                style = MaterialTheme.typography.labelSmall.copy(
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Medium,
                ),
                color = accent,
                maxLines = 1,
            )
        }
    }
}

/** "Connected" / "Connecting…" status badge with live colored indicator dot. */
@Composable
private fun ActiveServerBadge(highlight: ServerCardHighlight) {
    val accent = when (highlight) {
        ServerCardHighlight.CONNECTED -> ExtendedTheme.autoConnected
        ServerCardHighlight.CONNECTING -> ExtendedTheme.autoConnecting
    }
    Surface(
        shape = RoundedCornerShape(50),
        color = accent.copy(alpha = 0.16f),
        border = BorderStroke(0.5.dp, accent.copy(alpha = 0.45f)),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(accent),
            )
            Text(
                text = when (highlight) {
                    ServerCardHighlight.CONNECTED -> stringResource(R.string.server_active_connected)
                    ServerCardHighlight.CONNECTING -> stringResource(R.string.server_active_connecting)
                },
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                color = accent,
                maxLines = 1,
            )
        }
    }
}

/**
 * Converts a 2-letter ISO country code (e.g. "JP", "US", "DE") into Unicode country flag emoji.
 */
fun countryCodeToEmoji(countryCode: String?): String {
    if (countryCode.isNullOrBlank() || countryCode.length != 2) return "🌐"
    val firstChar = countryCode[0].uppercaseChar()
    val secondChar = countryCode[1].uppercaseChar()
    if (firstChar !in 'A'..'Z' || secondChar !in 'A'..'Z') return "🌐"
    val firstCodePoint = 0x1F1E6 + (firstChar - 'A')
    val secondCodePoint = 0x1F1E6 + (secondChar - 'A')
    return String(Character.toChars(firstCodePoint)) + String(Character.toChars(secondCodePoint))
}

private val failedFlagUrls = java.util.Collections.synchronizedSet(HashSet<String>())

/** Flag loaded with Coil, with subtle border and instantaneous native emoji fallback. */
@Composable
fun FlagImage(
    url: String? = null,
    countryCode: String? = null,
    modifier: Modifier = Modifier,
    corner: Dp = 10.dp,
) {
    val derivedCode = countryCode ?: url?.substringAfterLast('/')?.substringBefore('.')?.takeIf { it.length == 2 }
    val emoji = remember(derivedCode) { countryCodeToEmoji(derivedCode) }
    var imageFailed by remember(url) {
        mutableStateOf(!url.isNullOrBlank() && url in failedFlagUrls)
    }

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(corner))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .border(0.75.dp, ExtendedTheme.cardBorder, RoundedCornerShape(corner)),
        contentAlignment = Alignment.Center,
    ) {
        if (!url.isNullOrBlank() && !imageFailed) {
            coil3.compose.AsyncImage(
                model = url,
                contentDescription = derivedCode,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
                onError = {
                    if (failedFlagUrls.size > 512) {
                        failedFlagUrls.clear()
                    }
                    failedFlagUrls.add(url)
                    imageFailed = true
                },
            )
        }
        if (url.isNullOrBlank() || imageFailed) {
            Text(
                text = emoji,
                fontSize = 20.sp,
                textAlign = TextAlign.Center,
            )
        }
    }
}

/** Gradient hero surface used at the top of connection screens. */
@Composable
fun HeroGradient(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .background(
                Brush.verticalGradient(
                    listOf(
                        MaterialTheme.colorScheme.primary.copy(alpha = 0.2f),
                        Color.Transparent,
                    ),
                ),
            ),
    ) { content() }
}

/** Crisp selectable chip button used by the collector debug sheet. */
@Composable
fun FilterBadgeButton(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(10.dp),
        color = if (selected) {
            MaterialTheme.colorScheme.primary
        } else {
            MaterialTheme.colorScheme.surfaceContainerHigh
        },
        border = if (selected) {
            null
        } else {
            BorderStroke(0.5.dp, ExtendedTheme.cardBorder)
        },
        modifier = modifier,
    ) {
        Text(
            label,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
            style = MaterialTheme.typography.labelLarge,
            color = if (selected) {
                MaterialTheme.colorScheme.onPrimary
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
        )
    }
}

internal fun supportsOpenVpnProtocol(connection: VPNGateConnection): Boolean =
    connection.tcpPort > 0 || connection.udpPort > 0 || !connection.openVpnConfigData.isNullOrBlank()

internal fun hasEmbeddedOpenVpnProfile(
    connection: VPNGateConnection,
    status: OpenVpnProfileStatus,
): Boolean = !connection.openVpnConfigData.isNullOrBlank() || status == OpenVpnProfileStatus.DOWNLOADED

internal fun formatUpTimeShort(uptimeMs: Int): String {
    val totalSeconds = (uptimeMs / 1000L).coerceAtLeast(0L)
    return when {
        totalSeconds < 60L -> "${totalSeconds}s"
        totalSeconds < 3600L -> "${totalSeconds / 60L}m"
        totalSeconds < 86400L -> "${totalSeconds / 3600L}h"
        else -> "${totalSeconds / 86400L}d"
    }
}
