package vn.unlimit.vpngate.ui.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.StarBorder
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.NetworkCheck
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Storage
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
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import vn.unlimit.vpngate.R
import vn.unlimit.vpngate.models.VPNGateConnection
import vn.unlimit.vpngate.network.ReachabilityResult
import vn.unlimit.vpngate.repository.OpenVpnProfileStatus
import vn.unlimit.vpngate.utils.DataUtil

/** Highlight of the server the app is currently connecting to / connected to. */
enum class ServerCardHighlight { CONNECTING, CONNECTED }

/**
 * Redesigned server card: leading flag, country + hostname, metric chips
 * (speed / ping / sessions / score) and protocol badges. Mirrors the info
 * shown by the old item_vpn.xml list row.
 *
 * @param reachability result of the quick reachability test (null = untested)
 * @param highlight set when the app is connecting to / connected to this server
 * @param pinned set for the row frozen at the top of the list (the server the
 *   app is connected to, connecting to, or currently testing). The card shows
 *   a badge so the user can find it immediately; it does not change the
 *   Auto Connect ordering, which is display-independent.
 */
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
    /** BLOCK v1.0.81: starred by the user; a starred row is never pruned. */
    favourite: Boolean = false,
    onToggleFavourite: (() -> Unit)? = null,
    onDownloadOpenVpn: (() -> Unit)? = null,
    profileDownloadStatus: OpenVpnProfileStatus = OpenVpnProfileStatus.IDLE,
) {
    val baseUrl = dataUtil?.baseUrl ?: "https://www.vpngate.net"
    val reachabilityColor = if (reachability?.isReachable == true) {
        vn.unlimit.vpngate.ui.theme.ExtendedTheme.autoConnected
    } else {
        MaterialTheme.colorScheme.error
    }
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick,
            ),
        shape = MaterialTheme.shapes.large,
        color = if (highlight != null) {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
        } else {
            MaterialTheme.colorScheme.surface
        },
        border = if (highlight != null) {
            BorderStroke(2.dp, MaterialTheme.colorScheme.primary)
        } else {
            null
        },
        tonalElevation = 2.dp,
        shadowElevation = if (highlight != null) 4.dp else 0.dp,
    ) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                FlagImage(
                    url = "$baseUrl/images/flags/${connection.countryShort?.uppercase() ?: ""}.png",
                    countryCode = connection.countryShort,
                    modifier = Modifier.size(36.dp),
                )
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .padding(start = 12.dp),
                ) {
                    Text(
                        connection.countryLong ?: "",
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                    )
                    Text(
                        connection.calculateHostName,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
                Column(horizontalAlignment = Alignment.End) {
                    // v1.0.54 (§1.6.48) PART 3: the frozen row marker. It is
                    // deliberately separate from [ActiveServerBadge] so a
                    // pinned-but-not-yet-dialled candidate still reads as
                    // pinned, and a connecting row reads as both.
                    if (pinned) {
                        Text(
                            text = stringResource(R.string.server_pinned_badge),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(MaterialTheme.colorScheme.primaryContainer)
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                    }
                    highlight?.let {
                        ActiveServerBadge(it)
                        Spacer(modifier = Modifier.height(4.dp))
                    }
                    Text(
                        connection.ip ?: "",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        stringResource(R.string.score_short) + ": " + connection.scoreAsString,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (reachability != null) {
                        Spacer(modifier = Modifier.height(2.dp))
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
                            )
                        }
                    }
                }
                // Download the missing OpenVPN profile without opening the detail screen.
                // The small action is only supplied for servers with a valid download descriptor.
                if (onDownloadOpenVpn != null) {
                    IconButton(
                        onClick = onDownloadOpenVpn,
                        enabled = profileDownloadStatus != OpenVpnProfileStatus.DOWNLOADING,
                        modifier = Modifier.size(36.dp),
                    ) {
                        when (profileDownloadStatus) {
                            OpenVpnProfileStatus.DOWNLOADING -> CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                            )
                            OpenVpnProfileStatus.DOWNLOADED -> Icon(
                                imageVector = Icons.Filled.CheckCircle,
                                contentDescription = stringResource(R.string.openvpn_profile_downloaded),
                                tint = MaterialTheme.colorScheme.primary,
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
                // BLOCK v1.0.81: the favourite star. Tapping it flips the flag;
                // the row itself stays clickable (the button consumes the tap).
                if (onToggleFavourite != null) {
                    IconToggleButton(
                        checked = favourite,
                        onCheckedChange = { onToggleFavourite() },
                        modifier = Modifier.size(40.dp),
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
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                    }
                }
            }
            Row(
                modifier = Modifier.padding(top = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                MetricChip(
                    icon = Icons.Filled.Speed,
                    text = connection.calculateSpeed + " " + stringResource(R.string.speed_unit),
                )
                MetricChip(
                    icon = Icons.Filled.NetworkCheck,
                    text = connection.pingAsString + " " + stringResource(R.string.ping_unit),
                )
                MetricChip(
                    icon = Icons.Filled.Storage,
                    text = connection.numVpnSessionAsString,
                )
                MetricChip(
                    icon = Icons.Filled.Bolt,
                    text = connection.getUpTimeShort(),
                )
            }
            val badges = buildList {
                // v1.0.54 (§1.6.47) PART 2.1: UDP is always shown. The removed
                // "Include UDP server" switch defaulted to true, so these two
                // conditions are the old default made permanent.
                if (connection.tcpPort > 0) add(ProtocolBadges.TCP)
                if (connection.udpPort > 0) add(ProtocolBadges.UDP)
                if (connection.seTcpPort > 0 || connection.seUdpPort > 0 || connection.seUdpSupported) {
                    add(ProtocolBadges.SOFTETHER)
                }
                if (connection.isSSTPSupport()) add(ProtocolBadges.SSTP)
                if (connection.isL2TPSupport()) add(ProtocolBadges.L2TP)
            }
            if (badges.isNotEmpty()) {
                Row(
                    modifier = Modifier.padding(top = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    badges.forEach { ProtocolBadge(it) }
                }
            }
        }
    }
}

/** "Connected" / "Connecting…" badge of the server the app is bound to. */
@Composable
private fun ActiveServerBadge(highlight: ServerCardHighlight) {
    Surface(
        shape = RoundedCornerShape(50),
        color = MaterialTheme.colorScheme.primary,
    ) {
        Text(
            text = when (highlight) {
                ServerCardHighlight.CONNECTED -> stringResource(R.string.server_active_connected)
                ServerCardHighlight.CONNECTING -> stringResource(R.string.server_active_connecting)
            },
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onPrimary,
            maxLines = 1,
        )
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

/** Flag loaded with Coil, with instantaneous native emoji fallback. */
@Composable
fun FlagImage(
    url: String? = null,
    countryCode: String? = null,
    modifier: Modifier = Modifier,
    corner: Dp = 8.dp,
) {
    val derivedCode = countryCode ?: url?.substringAfterLast('/')?.substringBefore('.')?.takeIf { it.length == 2 }
    val emoji = remember(derivedCode) { countryCodeToEmoji(derivedCode) }
    var imageFailed by remember(url) { mutableStateOf(false) }

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(corner))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)),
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
    androidx.compose.foundation.layout.Box(
        modifier = modifier
            .fillMaxWidth()
            .background(
                Brush.verticalGradient(
                    listOf(
                        MaterialTheme.colorScheme.primary,
                        MaterialTheme.colorScheme.primary.copy(alpha = 0.0f),
                    ),
                ),
            ),
    ) { content() }
}

/** Small toggle used by the debug sheet for dump/raw views. */
@Composable
fun FilterBadgeButton(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(50),
        color = if (selected) {
            MaterialTheme.colorScheme.primary
        } else {
            MaterialTheme.colorScheme.surfaceVariant
        },
        modifier = modifier,
    ) {
        Text(
            label,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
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
