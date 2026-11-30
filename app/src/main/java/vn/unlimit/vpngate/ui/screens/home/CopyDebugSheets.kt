package vn.unlimit.vpngate.ui.screens.home

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import vn.unlimit.vpngate.R
import vn.unlimit.vpngate.models.VPNGateConnection
import vn.unlimit.vpngate.repository.VpnServerRepository

/** Copy sheet: flag + IP title, copy IP / copy hostname / collector debug. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CopySheet(
    connection: VPNGateConnection,
    onCopyIp: () -> Unit,
    onCopyHostname: () -> Unit,
    onDebugInfo: () -> Unit,
    onDelete: () -> Unit,
    onExportClipboard: () -> Unit,
    onExportFile: () -> Unit,
    onDismiss: () -> Unit,
) {
    val app = LocalContext.current.applicationContext as vn.unlimit.vpngate.App
    val baseUrl = app.dataUtil?.baseUrl ?: "https://www.vpngate.net"
    val title = connection.hostName?.takeIf { it.isNotBlank() } ?: connection.ip.orEmpty()

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 680.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                vn.unlimit.vpngate.ui.components.FlagImage(
                    url = "$baseUrl/images/flags/${connection.countryShort?.uppercase() ?: ""}.png",
                    countryCode = connection.countryShort,
                    modifier = Modifier.padding(top = 4.dp),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(title, style = MaterialTheme.typography.titleLarge)
                    Text(
                        connection.ip.orEmpty(),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    val country = connection.countryLong?.takeIf { it.isNotBlank() }
                    if (country != null) {
                        Text(
                            listOfNotNull(country, connection.countryShort?.takeIf { it.isNotBlank() })
                                .joinToString(" · "),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surfaceContainer,
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        stringResource(R.string.copy_label),
                        style = MaterialTheme.typography.titleSmall,
                    )
                    Text(
                        stringResource(R.string.copy_ip) + "  ·  " + stringResource(R.string.copy_hostname),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = onCopyIp, modifier = Modifier.weight(1f)) {
                            Text(stringResource(R.string.copy_ip))
                        }
                        OutlinedButton(onClick = onCopyHostname, modifier = Modifier.weight(1f)) {
                            Text(stringResource(R.string.copy_hostname))
                        }
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    stringResource(R.string.server_export_file),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                androidx.compose.material3.Button(
                    onClick = onExportFile,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    androidx.compose.material3.Icon(
                        imageVector = androidx.compose.material.icons.Icons.Outlined.FileDownload,
                        contentDescription = null,
                    )
                    androidx.compose.foundation.layout.Spacer(Modifier.size(8.dp))
                    Text(stringResource(R.string.server_export_file))
                }
                OutlinedButton(onClick = onExportClipboard, modifier = Modifier.fillMaxWidth()) {
                    androidx.compose.material3.Icon(
                        imageVector = androidx.compose.material.icons.Icons.Outlined.ContentCopy,
                        contentDescription = null,
                    )
                    androidx.compose.foundation.layout.Spacer(Modifier.size(8.dp))
                    Text(stringResource(R.string.server_export_clipboard))
                }
            }

            TextButton(onClick = onDebugInfo, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.collector_debug_source))
            }
            androidx.compose.material3.OutlinedButton(
                onClick = onDelete,
                modifier = Modifier.fillMaxWidth(),
                colors = androidx.compose.material3.ButtonDefaults.outlinedButtonColors(
                    contentColor = MaterialTheme.colorScheme.error,
                ),
            ) {
                androidx.compose.material3.Icon(
                    imageVector = androidx.compose.material.icons.Icons.Outlined.DeleteOutline,
                    contentDescription = null,
                )
                androidx.compose.foundation.layout.Spacer(Modifier.size(8.dp))
                Text(stringResource(R.string.server_delete))
            }
        }
    }
}

/** Collector debug sheet with dump/raw-HTML/raw-API tabs and copy. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DebugSheet(
    hostname: String,
    payload: VpnServerRepository.DebugPayload?,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    var mode by remember { mutableIntStateOf(0) } // 0 dump, 1 raw html, 2 raw api
    var content by remember { mutableStateOf(payload?.dump ?: "") }
    val copiedMessage = stringResource(R.string.copied)
    val rawUnavailable = stringResource(R.string.collector_debug_raw_unavailable)

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
        ) {
            Text(
                hostname.ifEmpty { stringResource(R.string.collector_debug_title) },
                style = MaterialTheme.typography.titleLarge,
            )
            if (payload == null) {
                Text(
                    stringResource(R.string.collector_debug_unavailable),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 12.dp),
                )
            } else {
                Row(
                    modifier = Modifier.padding(top = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    vn.unlimit.vpngate.ui.components.FilterBadgeButton(
                        label = stringResource(R.string.collector_debug_dump),
                        selected = mode == 0,
                        onClick = {
                            mode = 0
                            content = payload.dump
                        },
                    )
                    vn.unlimit.vpngate.ui.components.FilterBadgeButton(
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
                    vn.unlimit.vpngate.ui.components.FilterBadgeButton(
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
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp)
                        .heightIn(min = 160.dp, max = 420.dp),
                ) {
                    Column(
                        modifier = Modifier
                            .verticalScroll(rememberScrollState())
                            .padding(10.dp),
                    ) {
                        SelectionContainer {
                            Text(
                                content,
                                style = vn.unlimit.vpngate.ui.theme.MonospaceStyle,
                            )
                        }
                    }
                }
                TextButton(onClick = {
                    clipboard.setText(AnnotatedString(content))
                    Toast.makeText(context, copiedMessage, Toast.LENGTH_SHORT).show()
                }) {
                    Text(stringResource(R.string.copy_label))
                }
            }
        }
    }
}
