package vn.unlimit.vpngate.ui.screens.home

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.NetworkCheck
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Sort
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Reorder
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import vn.unlimit.vpngate.R
import vn.unlimit.vpngate.models.VPNGateConnectionList
import vn.unlimit.vpngate.ui.theme.ExtendedTheme
import vn.unlimit.vpngate.ui.theme.rememberWindowMetrics

/**
 * Modern Material 3 sort bottom sheet with icon-backed selectable cards,
 * smart default direction per metric, responsive layout, and vertical scrolling.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SortSheet(
    initialProperty: String?,
    initialType: Int,
    onApply: (String?, Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val metrics = rememberWindowMetrics()
    var property by remember(initialProperty) { mutableStateOf(initialProperty ?: "") }
    var type by remember(initialType) { mutableIntStateOf(initialType) }

    data class SortOption(
        val labelRes: Int,
        val value: String,
        val icon: ImageVector,
        val defaultOrder: Int,
    )

    val options = remember {
        listOf(
            SortOption(
                labelRes = R.string.sort_default_short,
                value = "",
                icon = Icons.Outlined.Reorder,
                defaultOrder = VPNGateConnectionList.ORDER.ASC,
            ),
            SortOption(
                labelRes = R.string.country,
                value = VPNGateConnectionList.SortProperty.COUNTRY,
                icon = Icons.Filled.Public,
                defaultOrder = VPNGateConnectionList.ORDER.ASC,
            ),
            SortOption(
                labelRes = R.string.speed,
                value = VPNGateConnectionList.SortProperty.SPEED,
                icon = Icons.Filled.Speed,
                defaultOrder = VPNGateConnectionList.ORDER.DESC,
            ),
            SortOption(
                labelRes = R.string.ping,
                value = VPNGateConnectionList.SortProperty.PING,
                icon = Icons.Filled.NetworkCheck,
                defaultOrder = VPNGateConnectionList.ORDER.ASC,
            ),
            SortOption(
                labelRes = R.string.score,
                value = VPNGateConnectionList.SortProperty.SCORE,
                icon = Icons.Filled.Star,
                defaultOrder = VPNGateConnectionList.ORDER.DESC,
            ),
            SortOption(
                labelRes = R.string.uptime,
                value = VPNGateConnectionList.SortProperty.UPTIME,
                icon = Icons.Outlined.Schedule,
                defaultOrder = VPNGateConnectionList.ORDER.DESC,
            ),
            SortOption(
                labelRes = R.string.session,
                value = VPNGateConnectionList.SortProperty.SESSION,
                icon = Icons.Rounded.Hub,
                defaultOrder = VPNGateConnectionList.ORDER.DESC,
            ),
        )
    }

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
                        imageVector = Icons.Filled.Sort,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.size(22.dp),
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.sort_property),
                        style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = stringResource(R.string.sort_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (property.isNotEmpty()) {
                    TextButton(
                        onClick = {
                            property = ""
                            type = VPNGateConnectionList.ORDER.ASC
                        },
                    ) {
                        Text(stringResource(R.string.reset))
                    }
                }
            }

            // Sort property cards (1 column on very narrow + large font, 2 columns otherwise)
            val singleCol = metrics.isVeryCompactWidth || metrics.isLargeFontScale
            if (singleCol) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    options.forEach { option ->
                        SortOptionCard(
                            label = stringResource(option.labelRes),
                            icon = option.icon,
                            selected = property == option.value,
                            onClick = {
                                val changed = property != option.value
                                property = option.value
                                if (changed) type = option.defaultOrder
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    options.chunked(2).forEach { rowItems ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            rowItems.forEach { option ->
                                SortOptionCard(
                                    label = stringResource(option.labelRes),
                                    icon = option.icon,
                                    selected = property == option.value,
                                    onClick = {
                                        val changed = property != option.value
                                        property = option.value
                                        if (changed) type = option.defaultOrder
                                    },
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            if (rowItems.size == 1) {
                                Spacer(modifier = Modifier.weight(1f))
                            }
                        }
                    }
                }
            }

            HorizontalDivider(
                thickness = 0.65.dp,
                color = ExtendedTheme.cardBorder.copy(alpha = 0.7f),
            )

            // Direction card
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceContainer,
                border = BorderStroke(0.75.dp, ExtendedTheme.cardBorder),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = stringResource(R.string.sort_type),
                        style = MaterialTheme.typography.titleSmall,
                        color = if (property.isNotEmpty()) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                    Text(
                        text = stringResource(
                            if (property.isNotEmpty()) R.string.sort_direction_hint
                            else R.string.sort_direction_disabled,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        SegmentedButton(
                            selected = type == VPNGateConnectionList.ORDER.ASC,
                            onClick = { type = VPNGateConnectionList.ORDER.ASC },
                            enabled = property.isNotEmpty(),
                            shape = SegmentedButtonDefaults.itemShape(0, 2),
                            icon = {
                                Icon(
                                    imageVector = Icons.Filled.ArrowUpward,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                )
                            },
                        ) {
                            Text(
                                stringResource(R.string.sort_asc),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        SegmentedButton(
                            selected = type == VPNGateConnectionList.ORDER.DESC,
                            onClick = { type = VPNGateConnectionList.ORDER.DESC },
                            enabled = property.isNotEmpty(),
                            shape = SegmentedButtonDefaults.itemShape(1, 2),
                            icon = {
                                Icon(
                                    imageVector = Icons.Filled.ArrowDownward,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                )
                            },
                        ) {
                            Text(
                                stringResource(R.string.sort_desc),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }

            // Action buttons
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedButton(
                    onClick = {
                        property = ""
                        type = VPNGateConnectionList.ORDER.ASC
                        onApply("", VPNGateConnectionList.ORDER.ASC)
                    },
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(0.75.dp, ExtendedTheme.cardBorder),
                    modifier = Modifier
                        .weight(1f)
                        .height(metrics.buttonHeight),
                ) {
                    Text(
                        stringResource(R.string.sort_default_short),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Button(
                    onClick = { onApply(property, type) },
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
private fun SortOptionCard(
    label: String,
    icon: ImageVector,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val containerColor by animateColorAsState(
        targetValue = if (selected) {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.85f)
        } else {
            MaterialTheme.colorScheme.surfaceContainer
        },
        label = "sortCardBg",
    )
    val borderColor by animateColorAsState(
        targetValue = if (selected) {
            MaterialTheme.colorScheme.primary.copy(alpha = 0.65f)
        } else {
            ExtendedTheme.cardBorder
        },
        label = "sortCardBorder",
    )
    val contentColor = if (selected) {
        MaterialTheme.colorScheme.onPrimaryContainer
    } else {
        MaterialTheme.colorScheme.onSurface
    }

    Surface(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(14.dp),
        color = containerColor,
        border = BorderStroke(if (selected) 1.25.dp else 0.75.dp, borderColor),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(30.dp)
                    .clip(RoundedCornerShape(9.dp))
                    .background(
                        if (selected) {
                            MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerHigh
                        },
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = if (selected) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.size(17.dp),
                )
            }
            Spacer(modifier = Modifier.width(10.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium.copy(
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                ),
                color = contentColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (selected) {
                Box(
                    modifier = Modifier
                        .size(20.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primary),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Check,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimary,
                        modifier = Modifier.size(13.dp),
                    )
                }
            }
        }
    }
}
