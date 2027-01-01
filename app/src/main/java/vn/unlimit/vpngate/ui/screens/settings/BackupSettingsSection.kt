package vn.unlimit.vpngate.ui.screens.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Backup
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.FileUpload
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import vn.unlimit.vpngate.R
import vn.unlimit.vpngate.backup.AppBackupManager
import vn.unlimit.vpngate.backup.AppBackupPayload
import vn.unlimit.vpngate.backup.BackupDecodeResult
import vn.unlimit.vpngate.backup.BackupSummary
import java.text.DateFormat
import java.util.Date

private enum class BackupOperation {
    EXPORTING,
    VALIDATING,
    RESTORING,
}

/**
 * Full-app backup export & restore section using Android Storage Access Framework
 * (zero storage permissions required).
 */
@Composable
fun BackupSettingsSection(
    onFeedback: (String) -> Unit,
    onRestoreCompleted: () -> Unit,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()

    var busyOp by remember { mutableStateOf<BackupOperation?>(null) }
    var pendingRestore by remember { mutableStateOf<Pair<AppBackupPayload, BackupSummary>?>(null) }

    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        busyOp = BackupOperation.EXPORTING
        scope.launch {
            val result = AppBackupManager.exportToUri(context, uri)
            busyOp = null
            result.onSuccess { summary ->
                onFeedback(
                    resources.getString(
                        R.string.backup_export_success,
                        summary.serverCount,
                        summary.historySummaryCount,
                    ),
                )
            }.onFailure { error ->
                onFeedback(
                    resources.getString(
                        R.string.backup_export_failed,
                        error.message ?: error.javaClass.simpleName,
                    ),
                )
            }
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        busyOp = BackupOperation.VALIDATING
        scope.launch {
            val decoded = AppBackupManager.readAndValidate(context, uri)
            busyOp = null
            when (decoded) {
                is BackupDecodeResult.Valid -> {
                    pendingRestore = decoded.payload to decoded.summary
                }
                is BackupDecodeResult.Invalid -> {
                    val reasonRes = when (decoded.reason) {
                        BackupDecodeResult.Reason.INVALID_JSON -> R.string.backup_error_invalid_json
                        BackupDecodeResult.Reason.WRONG_FORMAT -> R.string.backup_error_wrong_format
                        BackupDecodeResult.Reason.UNSUPPORTED_SCHEMA -> R.string.backup_error_unsupported_schema
                        BackupDecodeResult.Reason.TOO_LARGE -> R.string.backup_error_too_large
                        BackupDecodeResult.Reason.EMPTY_OR_CORRUPT -> R.string.backup_error_empty_or_corrupt
                    }
                    onFeedback(resources.getString(reasonRes))
                }
            }
        }
    }

    SettingsSection(
        title = stringResource(R.string.settings_section_backup),
        icon = Icons.Outlined.Backup,
    ) {
        SettingActionRow(
            title = stringResource(R.string.backup_export_title),
            subtitle = stringResource(R.string.backup_export_subtitle),
            icon = Icons.Outlined.FileUpload,
            actionLabel = stringResource(R.string.backup_export_action),
            onClick = {
                if (busyOp == null) {
                    exportLauncher.launch(AppBackupManager.suggestedFileName())
                }
            },
            modifier = Modifier.testTag("backup_export_row"),
        )
        SettingDivider()
        SettingActionRow(
            title = stringResource(R.string.backup_import_title),
            subtitle = stringResource(R.string.backup_import_subtitle),
            icon = Icons.Outlined.CloudDownload,
            actionLabel = stringResource(R.string.backup_import_action),
            onClick = {
                if (busyOp == null) {
                    importLauncher.launch(
                        arrayOf("application/json", "text/plain", "application/octet-stream"),
                    )
                }
            },
            modifier = Modifier.testTag("backup_import_row"),
        )

        if (busyOp != null) {
            SettingDivider(hasIcon = false)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                )
                Text(
                    text = stringResource(
                        when (busyOp) {
                            BackupOperation.EXPORTING -> R.string.backup_status_exporting
                            BackupOperation.VALIDATING -> R.string.backup_status_validating
                            BackupOperation.RESTORING -> R.string.backup_status_restoring
                            null -> R.string.backup_status_exporting
                        },
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }

    pendingRestore?.let { (payload, summary) ->
        val dateText = remember(summary.exportedAt) {
            if (summary.exportedAt > 0L) {
                DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
                    .format(Date(summary.exportedAt))
            } else {
                resources.getString(R.string.backup_date_unknown)
            }
        }

        AlertDialog(
            onDismissRequest = { if (busyOp == null) pendingRestore = null },
            title = { Text(stringResource(R.string.backup_restore_dialog_title)) },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = stringResource(R.string.backup_restore_dialog_message),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                    BackupSummaryRow(
                        label = stringResource(R.string.backup_summary_date),
                        value = dateText,
                    )
                    if (summary.appVersionName.isNotBlank()) {
                        BackupSummaryRow(
                            label = stringResource(R.string.backup_summary_version),
                            value = summary.appVersionName,
                        )
                    }
                    BackupSummaryRow(
                        label = stringResource(R.string.backup_summary_servers),
                        value = summary.serverCount.toString(),
                    )
                    BackupSummaryRow(
                        label = stringResource(R.string.backup_summary_manual_imported),
                        value = (summary.manualServerCount + summary.importedServerCount).toString(),
                    )
                    BackupSummaryRow(
                        label = stringResource(R.string.backup_summary_sources),
                        value = summary.emergencySourceCount.toString(),
                    )
                    BackupSummaryRow(
                        label = stringResource(R.string.backup_summary_favourites),
                        value = summary.favouriteCount.toString(),
                    )
                    BackupSummaryRow(
                        label = stringResource(R.string.backup_summary_excluded_apps),
                        value = summary.excludedAppCount.toString(),
                    )
                    BackupSummaryRow(
                        label = stringResource(R.string.backup_summary_history),
                        value = stringResource(
                            R.string.backup_summary_history_value,
                            summary.historySummaryCount,
                            summary.historyEventCount,
                        ),
                    )
                    BackupSummaryRow(
                        label = stringResource(R.string.backup_summary_pref_groups),
                        value = summary.preferenceGroupCount.toString(),
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        pendingRestore = null
                        busyOp = BackupOperation.RESTORING
                        scope.launch {
                            val result = AppBackupManager.restore(context, payload)
                            busyOp = null
                            result.onSuccess { restored ->
                                onRestoreCompleted()
                                onFeedback(
                                    resources.getString(
                                        R.string.backup_import_success,
                                        restored.serverCount,
                                        restored.historySummaryCount,
                                    ),
                                )
                            }.onFailure { error ->
                                onFeedback(
                                    resources.getString(
                                        R.string.backup_import_failed,
                                        error.message ?: error.javaClass.simpleName,
                                    ),
                                )
                            }
                        }
                    },
                    modifier = Modifier.testTag("backup_restore_confirm_button"),
                ) {
                    Text(stringResource(R.string.backup_restore_confirm))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { pendingRestore = null },
                    modifier = Modifier.testTag("backup_restore_cancel_button"),
                ) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }
}

@Composable
private fun BackupSummaryRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        Spacer(modifier = Modifier.width(12.dp))
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold),
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}
