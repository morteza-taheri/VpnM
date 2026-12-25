package vn.unlimit.vpngate.ui.screens.about

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import vn.unlimit.vpngate.BuildConfig
import vn.unlimit.vpngate.R
import vn.unlimit.vpngate.ui.theme.ExtendedTheme
import vn.unlimit.vpngate.ui.theme.rememberWindowMetrics
import vn.unlimit.vpngate.update.AppUpdateChecker
import vn.unlimit.vpngate.update.AppUpdateDecision

/** About: modern brand hero card, update check row, grouped info cards, author & licenses. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AboutScreen() {
    val context = LocalContext.current
    val metrics = rememberWindowMetrics()
    val appName = stringResource(R.string.app_name)
    val scope = rememberCoroutineScope()
    var updateCheckBusy by remember { mutableStateOf(false) }
    var updateCheckDecision by remember { mutableStateOf<AppUpdateDecision?>(null) }

    fun openUrl(url: String) {
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            Column {
                TopAppBar(
                    title = {
                        Text(
                            stringResource(R.string.about),
                            style = MaterialTheme.typography.titleLarge,
                        )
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
            // Hero Identity Card
            item {
                Surface(
                    shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    border = BorderStroke(0.75.dp, ExtendedTheme.cardBorder),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(
                                Brush.verticalGradient(
                                    colors = listOf(
                                        MaterialTheme.colorScheme.primary.copy(alpha = 0.14f),
                                        Color.Transparent,
                                    ),
                                ),
                            )
                            .padding(
                                vertical = if (metrics.isCompact) 16.dp else 24.dp,
                                horizontal = metrics.cardPadding,
                            ),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(if (metrics.isCompact) 74.dp else 92.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Image(
                                painter = painterResource(R.drawable.ic_app_logo),
                                contentDescription = stringResource(R.string.app_icon),
                                modifier = Modifier.size(if (metrics.isCompact) 54.dp else 68.dp),
                            )
                        }
                        Spacer(modifier = Modifier.height(if (metrics.isCompact) 10.dp else 14.dp))
                        Text(
                            appName,
                            style = (if (metrics.isCompactWidth) MaterialTheme.typography.titleLarge else MaterialTheme.typography.headlineSmall)
                                .copy(fontWeight = FontWeight.Bold),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center,
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Surface(
                            shape = RoundedCornerShape(50),
                            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.8f),
                            border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.3f)),
                        ) {
                            Text(
                                "${stringResource(R.string.version)} ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
                                style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                            )
                        }
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            stringResource(R.string.about_copyright),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            }

            // Update Check Card
            item {
                SectionSurface {
                    SectionHeader(
                        icon = Icons.Rounded.SystemUpdate,
                        title = stringResource(R.string.update_check_title),
                    )
                    ActionRow(
                        label = stringResource(R.string.update_check_button),
                        supporting = if (updateCheckBusy) {
                            stringResource(R.string.update_check_running)
                        } else {
                            stringResource(
                                R.string.update_check_button_subtitle,
                                BuildConfig.VERSION_NAME,
                                BuildConfig.VERSION_CODE,
                            )
                        },
                        busy = updateCheckBusy,
                        onClick = {
                            if (!updateCheckBusy) {
                                updateCheckBusy = true
                                scope.launch(Dispatchers.IO) {
                                    val decision = runCatching {
                                        AppUpdateChecker().check()
                                    }.getOrElse {
                                        AppUpdateDecision.Unknown(it.message ?: "error")
                                    }
                                    withContext(Dispatchers.Main) {
                                        updateCheckDecision = decision
                                        updateCheckBusy = false
                                    }
                                }
                            }
                        },
                    )
                }
            }

            // Overview & Protocols Card
            item {
                SectionSurface {
                    SectionHeader(
                        icon = Icons.Rounded.Shield,
                        title = stringResource(R.string.about_protocols_title),
                    )
                    Text(
                        stringResource(R.string.about_html, appName),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                    )
                    Text(
                        stringResource(R.string.about_protocols_summary),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                    InsetDivider()
                    LinkRow(
                        label = stringResource(R.string.vpn_gate_link),
                        onClick = { openUrl(context.getString(R.string.vpn_gate_link)) },
                    )
                }
            }

            // Features & Auto Mode
            item {
                SectionSurface {
                    SectionHeader(
                        icon = Icons.Rounded.Hub,
                        title = stringResource(R.string.about_features_title),
                    )
                    Text(
                        stringResource(R.string.about_features_summary),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                    InsetDivider()
                    Text(
                        stringResource(R.string.about_auto_mode_title),
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                    Text(
                        stringResource(R.string.about_auto_mode_summary),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                }
            }

            // Sources & CSV
            item {
                SectionSurface {
                    SectionHeader(
                        icon = Icons.Rounded.Description,
                        title = stringResource(R.string.about_server_sources_title),
                    )
                    Text(
                        stringResource(R.string.about_server_sources_summary),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                    InsetDivider()
                    Text(
                        stringResource(R.string.about_csv_title),
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                    Text(
                        stringResource(R.string.about_csv_summary),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                    InsetDivider()
                    Text(
                        stringResource(R.string.about_android_compatibility_title),
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                    Text(
                        stringResource(R.string.about_android_compatibility_summary),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                }
            }

            // Development & Source Code
            item {
                SectionSurface {
                    SectionHeader(
                        icon = Icons.Rounded.Code,
                        title = stringResource(R.string.about_development),
                    )
                    Text(
                        stringResource(R.string.about_author_label),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )
                    Text(
                        stringResource(R.string.about_author_name),
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                    LinkRow(
                        label = stringResource(R.string.about_author_email),
                        onClick = { openUrl("mailto:" + context.getString(R.string.about_author_email)) },
                    )
                    LinkRow(
                        label = stringResource(R.string.about_author_github),
                        onClick = { openUrl(context.getString(R.string.about_author_github)) },
                    )
                    InsetDivider()
                    Text(
                        stringResource(R.string.about_source_title),
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                    Text(
                        stringResource(R.string.about_source_description),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )
                    LinkRow(
                        label = stringResource(R.string.about_source_link),
                        onClick = { openUrl(context.getString(R.string.about_source_link)) },
                    )
                }
            }

            // Licenses
            item {
                SectionSurface {
                    SectionHeader(
                        icon = Icons.Rounded.Description,
                        title = stringResource(R.string.license),
                    )
                    Text(
                        stringResource(R.string.license_html, appName),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                    LinkRow(
                        label = stringResource(R.string.license_label),
                        onClick = { openUrl(context.getString(R.string.license_link)) },
                    )
                    InsetDivider()
                    LinkRow(
                        label = stringResource(R.string.license_glide_label),
                        onClick = { openUrl(context.getString(R.string.license_glide_link)) },
                    )
                    LinkRow(
                        label = stringResource(R.string.license_sstp_label),
                        onClick = { openUrl(context.getString(R.string.license_sstp_link)) },
                    )
                    LinkRow(
                        label = stringResource(R.string.license_softether_label),
                        onClick = { openUrl(context.getString(R.string.license_softether_link)) },
                    )
                }
            }
        }
    }

    updateCheckDecision?.let { decision ->
        val titleRes: Int
        val bodyText: String
        when (decision) {
            is AppUpdateDecision.UpToDate -> {
                titleRes = R.string.update_check_up_to_date_title
                bodyText = stringResource(
                    R.string.update_check_up_to_date_body,
                    BuildConfig.VERSION_NAME,
                    BuildConfig.VERSION_CODE,
                )
            }
            is AppUpdateDecision.UpdateAvailable -> {
                titleRes = R.string.update_check_available_title
                bodyText = stringResource(
                    R.string.update_check_available_body,
                    decision.manifest.versionName,
                    decision.manifest.versionCode,
                )
            }
            is AppUpdateDecision.Unknown -> {
                titleRes = R.string.update_check_failed_title
                bodyText = stringResource(R.string.update_check_failed_body)
            }
        }
        AlertDialog(
            onDismissRequest = { updateCheckDecision = null },
            shape = RoundedCornerShape(26.dp),
            title = { Text(stringResource(titleRes)) },
            text = { Text(bodyText) },
            confirmButton = {
                if (decision is AppUpdateDecision.UpdateAvailable) {
                    TextButton(onClick = {
                        openUrl(decision.manifest.releasePageUrl)
                        updateCheckDecision = null
                    }) { Text(stringResource(R.string.update_check_open_page)) }
                } else {
                    TextButton(onClick = { updateCheckDecision = null }) {
                        Text(stringResource(R.string.update_check_later))
                    }
                }
            },
            dismissButton = if (decision is AppUpdateDecision.UpdateAvailable) {
                {
                    TextButton(onClick = { updateCheckDecision = null }) {
                        Text(stringResource(R.string.update_check_later))
                    }
                }
            } else {
                null
            },
        )
    }
}

@Composable
private fun SectionSurface(content: @Composable () -> Unit) {
    Surface(
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(0.75.dp, ExtendedTheme.cardBorder),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(vertical = 10.dp)) {
            content()
        }
    }
}

@Composable
private fun SectionHeader(icon: ImageVector, title: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
    ) {
        Box(
            modifier = Modifier
                .size(30.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(MaterialTheme.colorScheme.primaryContainer),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier.size(17.dp),
            )
        }
        Spacer(modifier = Modifier.width(10.dp))
        Text(
            title,
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

@Composable
private fun InsetDivider() {
    HorizontalDivider(
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        thickness = 0.65.dp,
        color = ExtendedTheme.cardBorder.copy(alpha = 0.7f),
    )
}

@Composable
private fun LinkRow(label: String, onClick: () -> Unit) {
    ListItem(
        headlineContent = {
            Text(
                label,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary,
                textAlign = TextAlign.Start,
            )
        },
        trailingContent = {
            Icon(
                Icons.AutoMirrored.Rounded.OpenInNew,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                modifier = Modifier.size(17.dp),
            )
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier
            .padding(horizontal = 4.dp)
            .clickable(onClick = onClick),
    )
}

@Composable
private fun ActionRow(
    label: String,
    supporting: String,
    busy: Boolean = false,
    onClick: () -> Unit,
) {
    ListItem(
        headlineContent = {
            Text(
                label,
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                color = MaterialTheme.colorScheme.primary,
            )
        },
        supportingContent = {
            Text(
                supporting,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        trailingContent = if (busy) {
            {
                CircularProgressIndicator(
                    modifier = Modifier.size(20.dp),
                    strokeWidth = 2.dp,
                )
            }
        } else null,
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier
            .padding(horizontal = 4.dp)
            .clickable(onClick = onClick),
    )
}
