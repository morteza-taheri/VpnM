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
import androidx.compose.foundation.layout.width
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
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.ui.layout.ContentScale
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
import vn.unlimit.vpngate.repository.OpenVpnProfileStatus
import vn.unlimit.vpngate.ui.theme.ExtendedTheme
import vn.unlimit.vpngate.ui.theme.MonospaceStyle
import vn.unlimit.vpngate.ui.theme.rememberWindowMetrics
import vn.unlimit.vpngate.utils.DataUtil

/** Highlight of the server the app is currently connecting to / connected to. */
enum class ServerCardHighlight { CONNECTING, CONNECTED }

/**
 * Modern server card with crisp hairline borders, state-aware accent ring,
 * bordered flag emblem, aligned tabular metrics, and protocol-tinted badges.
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

    val cardColor = when {
        highlight == ServerCardHighlight.CONNECTED -> extended.autoConnected.copy(alpha = 0.08f)
        highlight == ServerCardHighlight.CONNECTING -> extended.autoConnecting.copy(alpha = 0.08f)
        else -> MaterialTheme.colorScheme.surfaceContainer
    }
    val cardBorder = when {
        activeAccent != null -> BorderStroke(1.5.dp, activeAccent.copy(alpha = 0.72f))
        pinned -> BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f))
        else -> BorderStroke(0.75.dp, extended.cardBorder)
    }

    val metrics = rememberWindowMetrics()
    val flagSize = if (metrics.isCompactWidth) 34.dp else 40.dp
    val hPad = if (metrics.isCompactWidth) 11.dp else 14.dp
    val vPad = if (metrics.isCompactWidth) 10.dp else 13.dp

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.large)
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick,
            ),
        shape = MaterialTheme.shapes.large,
        color = cardColor,
        border = cardBorder,
        shadowElevation = if (highlight != null) 2.dp else 0.dp,
    ) {
        Column(modifier = Modifier.padding(horizontal = hPad, vertical = vPad)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                FlagImage(
                    url = "$baseUrl/images/flags/${connection.countryShort?.uppercase() ?: ""}.png",
                    countryCode = connection.countryShort,
                    modifier = Modifier.size(flagSize),
                    corner = if (metrics.isCompactWidth) 8.dp else 10.dp,
                )
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .padding(start = 12.dp, end = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            connection.countryLong ?: "",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (pinned) {
                            Surface(
                                shape = RoundedCornerShape(6.dp),
                                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.85f),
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

                // Trailing quick actions (download .ovpn + favourite star)
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(0.dp),
                ) {
                    if (onDownloadOpenVpn != null) {
                        IconButton(
                            onClick = onDownloadOpenVpn,
                            enabled = profileDownloadStatus != OpenVpnProfileStatus.DOWNLOADING,
                            modifier = Modifier.size(34.dp),
                        ) {
                            when (profileDownloadStatus) {
                                OpenVpnProfileStatus.DOWNLOADING -> CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                )
                                OpenVpnProfileStatus.DOWNLOADED -> Icon(
                                    imageVector = Icons.Filled.CheckCircle,
                                    contentDescription = stringResource(R.string.openvpn_profile_downloaded),
                                    tint = extended.autoConnected,
                                    modifier = Modifier.size(19.dp),
                                )
                                OpenVpnProfileStatus.FAILED -> Icon(
                                    imageVector = Icons.Filled.Refresh,
                                    contentDescription = stringResource(R.string.openvpn_profile_download_failed),
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(19.dp),
                                )
                                else -> Icon(
                                    imageVector = Icons.Filled.CloudDownload,
                                    contentDescription = stringResource(R.string.openvpn_profile_download),
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(19.dp),
                                )
                            }
                        }
                    }
                    if (onToggleFavourite != null) {
                        IconToggleButton(
                            checked = favourite,
                            onCheckedChange = { onToggleFavourite() },
                            modifier = Modifier.size(36.dp),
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
                                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                                },
                                modifier = Modifier.size(21.dp),
                            )
                        }
                    }
                }
            }

            // Secondary identity row: monospace IP, quality score, active/reachability badges
            Spacer(modifier = Modifier.height(7.dp))
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    connection.ip ?: "",
                    style = MonospaceStyle.copy(fontSize = if (metrics.isCompactWidth) 10.5.sp else 11.5.sp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    "·",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.outline,
                )
                Text(
                    stringResource(R.string.score_short) + " " + connection.scoreAsString,
                    style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
                highlight?.let {
                    ActiveServerBadge(it)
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

            // Metrics strip (wraps gracefully on narrow screens or Persian/RTL)
            FlowRow(
                modifier = Modifier.padding(top = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                MetricChip(
                    icon = Icons.Filled.Speed,
                    text = connection.calculateSpeed + " " + stringResource(R.string.speed_unit),
                    iconTint = extended.autoConnected,
                )
                MetricChip(
                    icon = Icons.Filled.NetworkCheck,
                    text = connection.pingAsString + " " + stringResource(R.string.ping_unit),
                    iconTint = MaterialTheme.colorScheme.tertiary,
                )
                MetricChip(
                    icon = Icons.Filled.Storage,
                    text = connection.numVpnSessionAsString,
                    iconTint = MaterialTheme.colorScheme.primary,
                )
                MetricChip(
                    icon = Icons.Filled.Bolt,
                    text = connection.getUpTimeShort(),
                    iconTint = extended.autoConnecting,
                )
            }

            // Protocol badges row
            val badges = buildList {
                if (connection.tcpPort > 0) add(ProtocolBadges.TCP)
                if (connection.udpPort > 0) add(ProtocolBadges.UDP)
                if (connection.seTcpPort > 0 || connection.seUdpPort > 0 || connection.seUdpSupported) {
                    add(ProtocolBadges.SOFTETHER)
                }
                if (connection.isSSTPSupport()) add(ProtocolBadges.SSTP)
                if (connection.isL2TPSupport()) add(ProtocolBadges.L2TP)
            }
            if (badges.isNotEmpty()) {
                FlowRow(
                    modifier = Modifier.padding(top = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    badges.forEach { ProtocolBadge(it) }
                }
            }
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
    var imageFailed by remember(url) { mutableStateOf(false) }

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
                onError = { imageFailed = true },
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

private fun VPNGateConnection.getUpTimeShort(): String {
    val seconds = uptime / 1000
    return when {
        seconds < 60 -> uptime.toString()
        seconds < 3600 -> (seconds / 60).toString() + "m"
        seconds < 86400 -> (seconds / 3600).toString() + "h"
        else -> (seconds / 86400).toString() + "d"
    }
}
