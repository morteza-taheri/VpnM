package vn.unlimit.vpngate.ui.screens.home

import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.NetworkCheck
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import vn.unlimit.vpngate.R
import vn.unlimit.vpngate.models.VPNGateConnectionList
import vn.unlimit.vpngate.ui.theme.ExtendedTheme
import vn.unlimit.vpngate.ui.theme.rememberWindowMetrics

/**
 * Modern Material 3 filter bottom sheet with grouped protocol cards, select-all
 * shortcut, accessible favourites toggle, quick preset chips, clearable numeric
 * thresholds with unit suffixes, and compact-screen responsiveness.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun FilterSheet(
    initial: VPNGateConnectionList.Filter?,
    onApply: (VPNGateConnectionList.Filter?) -> Unit,
    onReset: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val metrics = rememberWindowMetrics()
    val supportsL2tp = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU
    val mFilter = remember(initial) { initial ?: VPNGateConnectionList.Filter() }

    var showTcp by remember { mutableStateOf(mFilter.isShowTCP) }
    var showUdp by remember { mutableStateOf(mFilter.isShowUDP) }
    var showL2tp by remember { mutableStateOf(mFilter.isShowL2TP && supportsL2tp) }
    var showSstp by remember { mutableStateOf(mFilter.isShowSSTP) }
    var showSoftether by remember { mutableStateOf(mFilter.isShowSoftEther) }
    var favouriteOnly by remember { mutableStateOf(mFilter.isFavouriteOnly) }

    var pingText by remember { mutableStateOf(mFilter.ping?.toString() ?: "") }
    var pingOperator by remember { mutableStateOf(mFilter.pingFilterOperator) }
    var speedText by remember { mutableStateOf(mFilter.speed?.toString() ?: "") }
    var speedOperator by remember { mutableStateOf(mFilter.speedFilterOperator) }
    var sessionText by remember { mutableStateOf(mFilter.sessionCount?.toString() ?: "") }
    var sessionOperator by remember { mutableStateOf(mFilter.sessionCountFilterOperator) }

    val allProtocolsSelected = showTcp && showUdp && (!supportsL2tp || showL2tp) && showSstp && showSoftether
    val activeCriteriaCount = remember(
        allProtocolsSelected,
        favouriteOnly,
        pingText,
        speedText,
        sessionText,
    ) {
        var count = 0
        if (!allProtocolsSelected) count++
        if (favouriteOnly) count++
        if (pingText.isNotBlank()) count++
        if (speedText.isNotBlank()) count++
        if (sessionText.isNotBlank()) count++
        count
    }

    val operatorLabels = listOf(
        stringResource(R.string.operator_equal),
        stringResource(R.string.operator_greater),
        stringResource(R.string.operator_greater_equal),
        stringResource(R.string.operator_less),
        stringResource(R.string.operator_less_equal),
    )
    val operatorSymbols = listOf("=", ">", "≥", "<", "≤")
    val operators = VPNGateConnectionList.NumberFilterOperator.entries

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = if (metrics.isCompactWidth) 16.dp else 20.dp)
                .padding(bottom = 26.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(13.dp))
                        .background(MaterialTheme.colorScheme.primaryContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Filled.FilterList,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.size(22.dp),
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.filter),
                            style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (activeCriteriaCount > 0) {
                            Surface(
                                shape = RoundedCornerShape(50),
                                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f),
                            ) {
                                Text(
                                    text = stringResource(R.string.filter_active_count, activeCriteriaCount),
                                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                )
                            }
                        }
                    }
                    Text(
                        text = stringResource(R.string.filter_protocol_match_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            // Protocols group card
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceContainer,
                border = BorderStroke(0.75.dp, ExtendedTheme.cardBorder),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = stringResource(R.string.filter_server_protocol),
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        TextButton(
                            onClick = {
                                showTcp = true
                                showUdp = true
                                showL2tp = supportsL2tp
                                showSstp = true
                                showSoftether = true
                            },
                            enabled = !allProtocolsSelected,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                            modifier = Modifier.height(30.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.filter_select_all),
                                style = MaterialTheme.typography.labelMedium,
                            )
                        }
                    }
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        ProtocolFilterChip(
                            label = stringResource(R.string.show_tcp_server),
                            selected = showTcp,
                            onClick = { showTcp = !showTcp },
                        )
                        ProtocolFilterChip(
                            label = stringResource(R.string.show_udp_server),
                            selected = showUdp,
                            onClick = { showUdp = !showUdp },
                        )
                        if (supportsL2tp) {
                            ProtocolFilterChip(
                                label = stringResource(R.string.show_l2tp_server),
                                selected = showL2tp,
                                onClick = { showL2tp = !showL2tp },
                            )
                        }
                        ProtocolFilterChip(
                            label = stringResource(R.string.show_sstp_server),
                            selected = showSstp,
                            onClick = { showSstp = !showSstp },
                        )
                        ProtocolFilterChip(
                            label = stringResource(R.string.show_softether_server),
                            selected = showSoftether,
                            onClick = { showSoftether = !showSoftether },
                        )
                    }
                }
            }

            // Favourites toggle card
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = if (favouriteOnly) {
                    MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
                } else {
                    MaterialTheme.colorScheme.surfaceContainer
                },
                border = BorderStroke(
                    width = if (favouriteOnly) 1.dp else 0.75.dp,
                    color = if (favouriteOnly) {
                        MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)
                    } else {
                        ExtendedTheme.cardBorder
                    },
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .toggleable(
                        value = favouriteOnly,
                        role = Role.Switch,
                        onValueChange = { favouriteOnly = it },
                    ),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Star,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(19.dp),
                        )
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    Text(
                        text = stringResource(R.string.server_filter_favourites),
                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Switch(
                        checked = favouriteOnly,
                        onCheckedChange = null,
                    )
                }
            }

            // Performance thresholds card
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceContainer,
                border = BorderStroke(0.75.dp, ExtendedTheme.cardBorder),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        text = stringResource(R.string.filter_thresholds_title),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    NumericFilterSection(
                        icon = Icons.Filled.NetworkCheck,
                        label = stringResource(R.string.filter_ping_label),
                        unit = stringResource(R.string.filter_unit_ms),
                        text = pingText,
                        onText = { pingText = it },
                        operator = pingOperator,
                        operators = operators,
                        operatorLabels = operatorLabels,
                        operatorSymbols = operatorSymbols,
                        onOperator = { pingOperator = it },
                        presets = listOf("50", "100", "200"),
                        presetOperator = VPNGateConnectionList.NumberFilterOperator.LESS_OR_EQUAL,
                        presetPrefix = "≤",
                    )
                    HorizontalDivider(
                        thickness = 0.65.dp,
                        color = ExtendedTheme.cardBorder.copy(alpha = 0.6f),
                    )
                    NumericFilterSection(
                        icon = Icons.Filled.Speed,
                        label = stringResource(R.string.filter_speed_label),
                        unit = stringResource(R.string.filter_unit_mbps),
                        text = speedText,
                        onText = { speedText = it },
                        operator = speedOperator,
                        operators = operators,
                        operatorLabels = operatorLabels,
                        operatorSymbols = operatorSymbols,
                        onOperator = { speedOperator = it },
                        presets = listOf("50", "100", "300"),
                        presetOperator = VPNGateConnectionList.NumberFilterOperator.GREATER_OR_EQUAL,
                        presetPrefix = "≥",
                    )
                    HorizontalDivider(
                        thickness = 0.65.dp,
                        color = ExtendedTheme.cardBorder.copy(alpha = 0.6f),
                    )
                    NumericFilterSection(
                        icon = Icons.Rounded.Hub,
                        label = stringResource(R.string.filter_sessions_label),
                        unit = "",
                        text = sessionText,
                        onText = { sessionText = it },
                        operator = sessionOperator,
                        operators = operators,
                        operatorLabels = operatorLabels,
                        operatorSymbols = operatorSymbols,
                        onOperator = { sessionOperator = it },
                        presets = listOf("50", "100"),
                        presetOperator = VPNGateConnectionList.NumberFilterOperator.LESS_OR_EQUAL,
                        presetPrefix = "≤",
                    )
                }
            }

            // Actions
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedButton(
                    onClick = onReset,
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(0.75.dp, ExtendedTheme.cardBorder),
                    modifier = Modifier
                        .weight(1f)
                        .height(metrics.buttonHeight),
                ) {
                    Text(
                        stringResource(R.string.reset),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Button(
                    onClick = {
                        if (!showTcp && !showUdp && !showL2tp && !showSstp && !showSoftether) {
                            Toast.makeText(
                                context,
                                context.getString(R.string.must_check_at_least_1_protocol),
                                Toast.LENGTH_SHORT,
                            ).show()
                            return@Button
                        }
                        val next = VPNGateConnectionList.Filter().apply {
                            isShowTCP = showTcp
                            isShowUDP = showUdp
                            isShowL2TP = showL2tp
                            isShowSSTP = showSstp
                            isShowSoftEther = showSoftether
                            isFavouriteOnly = favouriteOnly
                            ping = pingText.toIntOrNull()
                            pingFilterOperator = pingOperator
                            speed = speedText.toIntOrNull()
                            speedFilterOperator = speedOperator
                            sessionCount = sessionText.toIntOrNull()
                            sessionCountFilterOperator = sessionOperator
                        }
                        val isDefault = next.isShowTCP &&
                            next.isShowUDP &&
                            (!supportsL2tp || next.isShowL2TP) &&
                            next.isShowSSTP &&
                            next.isShowSoftEther &&
                            !next.isFavouriteOnly &&
                            next.ping == null &&
                            next.speed == null &&
                            next.sessionCount == null
                        onApply(if (isDefault) null else next)
                    },
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(metrics.buttonHeight),
                ) {
                    Text(
                        stringResource(R.string.apply),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun ProtocolFilterChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        shape = RoundedCornerShape(11.dp),
        leadingIcon = if (selected) {
            {
                Icon(
                    imageVector = Icons.Outlined.Check,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
            }
        } else {
            null
        },
        colors = FilterChipDefaults.filterChipColors(
            selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
            selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
            selectedLeadingIconColor = MaterialTheme.colorScheme.primary,
        ),
        label = {
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
            )
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun NumericFilterSection(
    icon: ImageVector,
    label: String,
    unit: String,
    text: String,
    onText: (String) -> Unit,
    operator: VPNGateConnectionList.NumberFilterOperator,
    operators: List<VPNGateConnectionList.NumberFilterOperator>,
    operatorLabels: List<String>,
    operatorSymbols: List<String>,
    onOperator: (VPNGateConnectionList.NumberFilterOperator) -> Unit,
    presets: List<String>,
    presetOperator: VPNGateConnectionList.NumberFilterOperator,
    presetPrefix: String,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(17.dp),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (text.isNotEmpty()) {
                Text(
                    text = "${operatorSymbols[operators.indexOf(operator)]} $text${if (unit.isNotEmpty()) " $unit" else ""}",
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth(),
        ) {
            OperatorDropdown(
                symbol = operatorSymbols[operators.indexOf(operator)],
                labels = operatorLabels,
                onSelect = { index -> onOperator(operators[index]) },
                modifier = Modifier.width(86.dp),
            )
            OutlinedTextField(
                value = text,
                onValueChange = { input -> onText(input.filter { it.isDigit() }) },
                shape = RoundedCornerShape(12.dp),
                placeholder = {
                    Text(
                        stringResource(R.string.filter_value_hint),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                suffix = if (unit.isNotEmpty()) {
                    { Text(unit, style = MaterialTheme.typography.labelMedium) }
                } else {
                    null
                },
                trailingIcon = if (text.isNotEmpty()) {
                    {
                        IconButton(
                            onClick = { onText("") },
                            modifier = Modifier.size(32.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Close,
                                contentDescription = stringResource(R.string.close),
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                } else {
                    null
                },
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
                    unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
                    focusedBorderColor = MaterialTheme.colorScheme.primary,
                    unfocusedBorderColor = ExtendedTheme.cardBorder,
                ),
                modifier = Modifier.weight(1f),
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            )
        }
        // Quick preset chips
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            presets.forEach { preset ->
                val isActive = text == preset && operator == presetOperator
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = if (isActive) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerHigh
                    },
                    border = BorderStroke(
                        width = 0.6.dp,
                        color = if (isActive) {
                            MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)
                        } else {
                            ExtendedTheme.cardBorder
                        },
                    ),
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable {
                            if (isActive) {
                                onText("")
                            } else {
                                onOperator(presetOperator)
                                onText(preset)
                            }
                        },
                ) {
                    Text(
                        text = "$presetPrefix $preset${if (unit.isNotEmpty()) " $unit" else ""}",
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Medium,
                            fontFeatureSettings = "tnum",
                        ),
                        color = if (isActive) {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OperatorDropdown(
    symbol: String,
    labels: List<String>,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    var expanded by remember { mutableStateOf(false) }
    ExposedDropdownMenuBox(
        expanded = expanded,
        onExpandedChange = { expanded = it },
        modifier = modifier,
    ) {
        OutlinedTextField(
            value = symbol,
            onValueChange = {},
            readOnly = true,
            shape = RoundedCornerShape(12.dp),
            trailingIcon = {
                ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded)
            },
            colors = OutlinedTextFieldDefaults.colors(
                focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
                unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
                focusedBorderColor = MaterialTheme.colorScheme.primary,
                unfocusedBorderColor = ExtendedTheme.cardBorder,
            ),
            textStyle = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
            modifier = Modifier
                .fillMaxWidth()
                .menuAnchor(),
            singleLine = true,
        )
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
        ) {
            labels.forEachIndexed { index, label ->
                DropdownMenuItem(
                    text = { Text(label) },
                    onClick = {
                        onSelect(index)
                        expanded = false
                    },
                )
            }
        }
    }
}
