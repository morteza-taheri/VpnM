package vn.unlimit.vpngate.ui.screens.home

import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.filled.NetworkCheck
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.StarBorder
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import vn.unlimit.vpngate.R
import vn.unlimit.vpngate.models.VPNGateConnection
import vn.unlimit.vpngate.repository.VpnServerRepository
import vn.unlimit.vpngate.ui.components.FilterBadgeButton
import vn.unlimit.vpngate.ui.components.FlagImage
import vn.unlimit.vpngate.ui.theme.ExtendedTheme
import vn.unlimit.vpngate.ui.theme.MonospaceStyle
import vn.unlimit.vpngate.ui.theme.rememberWindowMetrics

/**
 * Redesigned long-press server action sheet with a rich server identity hero
 * card (flag, country, hostname, IP, favourite toggle, protocol badges, quick
 * stats) and cleanly grouped Material 3 action rows.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun CopySheet(
    connection: VPNGateConnection,
    isFavourite: Boolean = false,
    onToggleFavourite: (() -> Unit)? = null,
    onOpenDetails: (() -> Unit)? = null,
    onCopyIp: () -> Unit,
    onCopyHostname: () -> Unit,
    onDebugInfo: () -> Unit,
    onDelete: () -> Unit,
    onExportClipboard: () -> Unit,
    onExportFile: () -> Unit,
    onDismiss: () -> Unit,
) {
    val metrics = rememberWindowMetrics()
    val app = LocalContext.current.applicationContext as vn.unlimit.vpngate.App
    val baseUrl = app.dataUtil?.baseUrl ?: "https://www.vpngate.net"
    val hostName = connection.calculateHostName
    val ip = connection.ip.orEmpty()
    val country = connection.countryLong?.takeIf { it.isNotBlank() }
    val countryShort = connection.countryShort?.takeIf { it.isNotBlank() }
    val maxHeight = (metrics.heightDp * 0.85f).coerceIn(360f, 700f).dp

    val protocols = remember(connection) {
        buildList {
            if (connection.tcpPort > 0) add("TCP")
            if (connection.udpPort > 0) add("UDP")
            if (connection.isSSTPSupport == 1) add("SSTP")
            if (connection.seTcpPort > 0 || connection.seUdpPort > 0 || connection.seUdpSupported) add("SoftEther")
            if (connection.isL2TPSupport == 1) add("L2TP")
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = maxHeight)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = if (metrics.isCompactWidth) 16.dp else 20.dp)
                .padding(bottom = 26.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Server Hero Identity Card
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surfaceContainer,
                border = BorderStroke(0.75.dp, ExtendedTheme.cardBorder),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(
                                    MaterialTheme.colorScheme.primary.copy(alpha = 0.10f),
                                    Color.Transparent,
                                ),
                            ),
                        )
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        FlagImage(
                            url = "$baseUrl/images/flags/${countryShort?.uppercase() ?: ""}.png",
                            countryCode = countryShort,
                            modifier = Modifier.size(if (metrics.isCompactWidth) 42.dp else 48.dp),
                            corner = 12.dp,
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = country ?: hostName.ifEmpty { ip },
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = hostName.ifEmpty { ip },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (ip.isNotEmpty()) {
                                Text(
                                    text = ip,
                                    style = MonospaceStyle.copy(
                                        fontSize = 11.5.sp,
                                        fontWeight = FontWeight.SemiBold,
                                    ),
                                    color = MaterialTheme.colorScheme.primary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        if (onToggleFavourite != null) {
                            IconToggleButton(
                                checked = isFavourite,
                                onCheckedChange = { onToggleFavourite() },
                            ) {
                                Icon(
                                    imageVector = if (isFavourite) Icons.Filled.Star else Icons.Outlined.StarBorder,
                                    contentDescription = stringResource(
                                        if (isFavourite) R.string.server_favourite_remove
                                        else R.string.server_favourite_add,
                                    ),
                                    tint = if (isFavourite) {
                                        ExtendedTheme.autoConnecting
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                )
                            }
                        }
                    }

                    // Compact protocol chips & metrics
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        itemVerticalAlignment = Alignment.CenterVertically,
                    ) {
                        protocols.forEach { proto ->
                            Surface(
                                shape = RoundedCornerShape(7.dp),
                                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f),
                            ) {
                                Text(
                                    text = proto,
                                    style = MaterialTheme.typography.labelSmall.copy(
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.SemiBold,
                                    ),
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.5.dp),
                                )
                            }
                        }
                    }

                    HorizontalDivider(
                        thickness = 0.6.dp,
                        color = ExtendedTheme.cardBorder.copy(alpha = 0.7f),
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        HeroMetricItem(
                            icon = Icons.Filled.Speed,
                            value = connection.calculateSpeed,
                            modifier = Modifier.weight(1f),
                        )
                        HeroMetricItem(
                            icon = Icons.Filled.NetworkCheck,
                            value = "${connection.pingAsString} ms",
                            modifier = Modifier.weight(1f),
                        )
                        HeroMetricItem(
                            icon = Icons.Rounded.Hub,
                            value = connection.numVpnSessionAsString,
                            modifier = Modifier.weight(0.75f),
                        )
                    }
                }
            }

            // Group 1: Quick actions
            SheetGroupLabel(text = stringResource(R.string.server_actions_quick_section))
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surfaceContainer,
                border = BorderStroke(0.75.dp, ExtendedTheme.cardBorder),
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    if (onOpenDetails != null) {
                        SheetActionRow(
                            icon = Icons.AutoMirrored.Rounded.OpenInNew,
                            title = stringResource(R.string.server_action_open_details),
                            subtitle = stringResource(R.string.server_action_open_details_hint),
                            trailing = {
                                Icon(
                                    Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(20.dp),
                                )
                            },
                            onClick = onOpenDetails,
                        )
                        SheetInsetDivider()
                    }
                    SheetActionRow(
                        icon = Icons.Rounded.ContentCopy,
                        title = stringResource(R.string.copy_ip),
                        subtitle = ip.ifEmpty { "—" },
                        monoSubtitle = true,
                        onClick = onCopyIp,
                    )
                    SheetInsetDivider()
                    SheetActionRow(
                        icon = Icons.Rounded.ContentCopy,
                        title = stringResource(R.string.copy_hostname),
                        subtitle = hostName.ifEmpty { "—" },
                        monoSubtitle = true,
                        onClick = onCopyHostname,
                    )
                }
            }

            // Group 2: Export & diagnostics
            SheetGroupLabel(text = stringResource(R.string.server_actions_export_section))
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surfaceContainer,
                border = BorderStroke(0.75.dp, ExtendedTheme.cardBorder),
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    SheetActionRow(
                        icon = Icons.Rounded.Download,
                        title = stringResource(R.string.server_export_file),
                        subtitle = stringResource(R.string.server_action_export_file_hint),
                        onClick = onExportFile,
                    )
                    SheetInsetDivider()
                    SheetActionRow(
                        icon = Icons.Rounded.ContentCopy,
                        title = stringResource(R.string.server_export_clipboard),
                        subtitle = stringResource(R.string.server_action_export_clipboard_hint),
                        onClick = onExportClipboard,
                    )
                    SheetInsetDivider()
                    SheetActionRow(
                        icon = Icons.Rounded.BugReport,
                        title = stringResource(R.string.collector_debug_source),
                        subtitle = stringResource(R.string.server_action_debug_hint),
                        trailing = {
                            Icon(
                                Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(20.dp),
                            )
                        },
                        onClick = onDebugInfo,
                    )
                }
            }

            // Group 3: Destructive action
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(MaterialTheme.shapes.large)
                    .clickable(onClick = onDelete),
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.28f),
                border = BorderStroke(0.75.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.38f)),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        modifier = Modifier
                            .size(36.dp)
                            .clip(RoundedCornerShape(11.dp))
                            .background(MaterialTheme.colorScheme.error.copy(alpha = 0.14f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.DeleteOutline,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.server_delete),
                            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.error,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = stringResource(R.string.server_action_delete_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.8f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun HeroMetricItem(
    icon: ImageVector,
    value: String,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(14.dp),
        )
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
private fun SheetGroupLabel(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 6.dp, top = 2.dp),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun SheetInsetDivider() {
    HorizontalDivider(
        modifier = Modifier.padding(start = 62.dp, end = 14.dp),
        thickness = 0.65.dp,
        color = ExtendedTheme.cardBorder.copy(alpha = 0.65f),
    )
}

@Composable
private fun SheetActionRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    monoSubtitle: Boolean = false,
    trailing: (@Composable () -> Unit)? = null,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(36.dp)
                .clip(RoundedCornerShape(11.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerHigh),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(19.dp),
            )
        }
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = subtitle,
                style = if (monoSubtitle) {
                    MonospaceStyle.copy(fontSize = 11.5.sp)
                } else {
                    MaterialTheme.typography.bodySmall
                },
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (trailing != null) {
            Spacer(modifier = Modifier.width(8.dp))
            trailing()
        }
    }
}

/** Collector debug sheet with dump/raw-HTML/raw-API tabs and responsive terminal preview. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DebugSheet(
    hostname: String,
    payload: VpnServerRepository.DebugPayload?,
    onDismiss: () -> Unit,
) {
    val metrics = rememberWindowMetrics()
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    var mode by remember { mutableIntStateOf(0) }
    var content by remember { mutableStateOf(payload?.dump ?: "") }
    val copiedMessage = stringResource(R.string.copied)
    val rawUnavailable = stringResource(R.string.collector_debug_raw_unavailable)
    val previewMaxHeight = (metrics.heightDp * 0.50f).coerceIn(220f, 440f).dp

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = if (metrics.isCompactWidth) 16.dp else 20.dp)
                .padding(bottom = 26.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(MaterialTheme.colorScheme.primaryContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Terminal,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.size(20.dp),
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.collector_debug_title),
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (hostname.isNotEmpty()) {
                        Text(
                            text = hostname,
                            style = MonospaceStyle.copy(fontSize = 11.5.sp),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (payload != null) {
                    TextButton(onClick = {
                        clipboard.setText(AnnotatedString(content))
                        Toast.makeText(context, copiedMessage, Toast.LENGTH_SHORT).show()
                    }) {
                        Icon(Icons.Rounded.ContentCopy, null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(stringResource(R.string.copy_label))
                    }
                }
            }
            if (payload == null) {
                Text(
                    stringResource(R.string.collector_debug_unavailable),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 6.dp),
                )
            } else {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilterBadgeButton(
                        label = stringResource(R.string.collector_debug_dump),
                        selected = mode == 0,
                        onClick = {
                            mode = 0
                            content = payload.dump
                        },
                    )
                    FilterBadgeButton(
                        label = stringResource(R.string.collector_debug_raw_html),
                        selected = mode == 1,
                        onClick = {
                            val raw = payload.rawHtml
                            if (raw == null) {
                                Toast.makeText(context, rawUnavailable, Toast.LENGTH_SHORT).show()
                            } else {
                                mode = 1
                                content = raw
                            }
                        },
                    )
                    FilterBadgeButton(
                        label = stringResource(R.string.collector_debug_raw_api),
                        selected = mode == 2,
                        onClick = {
                            val raw = payload.rawApi
                            if (raw == null) {
                                Toast.makeText(context, rawUnavailable, Toast.LENGTH_SHORT).show()
                            } else {
                                mode = 2
                                content = raw
                            }
                        },
                    )
                }
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLowest,
                    border = BorderStroke(0.75.dp, ExtendedTheme.cardBorder),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 160.dp, max = previewMaxHeight),
                ) {
                    Column(
                        modifier = Modifier
                            .verticalScroll(rememberScrollState())
                            .padding(12.dp),
                    ) {
                        SelectionContainer {
                            Text(
                                content,
                                style = MonospaceStyle,
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.92f),
                            )
                        }
                    }
                }
            }
        }
    }
}
