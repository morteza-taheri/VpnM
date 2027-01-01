package vn.unlimit.vpngate.ui.screens.automode

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.UnfoldLess
import androidx.compose.material.icons.rounded.UnfoldMore
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import vn.unlimit.vpngate.R
import vn.unlimit.vpngate.automode.AutoModeLogStore
import vn.unlimit.vpngate.automode.AutoModeState
import vn.unlimit.vpngate.ui.theme.ExtendedTheme
import vn.unlimit.vpngate.ui.theme.rememberWindowMetrics

private data class LogConsolePalette(
    val viewportBg: Color,
    val headerBg: Color,
    val controlsBg: Color,
    val searchFieldBg: Color,
    val border: Color,
    val textPrimary: Color,
    val textMuted: Color,
    val highlightedButtonBg: Color,
    val highlightedButtonTint: Color,
    val sourceTagText: Color,
    val levelError: Color,
    val levelWarn: Color,
    val levelSuccess: Color,
    val levelInfo: Color,
    val levelDebug: Color,
    val messageError: Color,
    val messageWarn: Color,
    val messageSuccess: Color,
    val messageInfo: Color,
    val messageDebug: Color,
    val highlightBg: Color,
    val highlightText: Color,
    val jumpBottomBg: Color,
    val jumpBottomContent: Color,
)

@Composable
private fun rememberLogConsolePalette(): LogConsolePalette {
    val colorScheme = MaterialTheme.colorScheme
    val extended = ExtendedTheme
    val isDark = colorScheme.surface.luminance() < 0.5f
    return remember(colorScheme, extended, isDark) {
        if (isDark) {
            LogConsolePalette(
                viewportBg = colorScheme.surfaceContainerLowest,
                headerBg = colorScheme.surfaceContainer,
                controlsBg = colorScheme.surfaceContainerLow,
                searchFieldBg = colorScheme.surfaceContainerLowest,
                border = extended.cardBorder,
                textPrimary = colorScheme.onSurface,
                textMuted = colorScheme.onSurfaceVariant,
                highlightedButtonBg = colorScheme.primaryContainer,
                highlightedButtonTint = colorScheme.onPrimaryContainer,
                sourceTagText = Color(0xFF93C5FD),
                levelError = Color(0xFFFB7185),
                levelWarn = extended.autoConnecting,
                levelSuccess = extended.autoConnected,
                levelInfo = extended.link,
                levelDebug = colorScheme.onSurfaceVariant,
                messageError = Color(0xFFFECDD3),
                messageWarn = Color(0xFFFDE68A),
                messageSuccess = Color(0xFFA7F3D0),
                messageInfo = colorScheme.onSurface,
                messageDebug = colorScheme.onSurfaceVariant,
                highlightBg = Color(0x66F59E0B),
                highlightText = Color(0xFFFFFBEB),
                jumpBottomBg = extended.link.copy(alpha = 0.92f),
                jumpBottomContent = Color(0xFF041022),
            )
        } else {
            LogConsolePalette(
                viewportBg = colorScheme.surfaceContainerLowest,
                headerBg = colorScheme.surfaceContainer,
                controlsBg = colorScheme.surfaceContainerLow,
                searchFieldBg = colorScheme.surfaceContainerLowest,
                border = extended.cardBorder,
                textPrimary = colorScheme.onSurface,
                textMuted = colorScheme.onSurfaceVariant,
                highlightedButtonBg = colorScheme.primaryContainer,
                highlightedButtonTint = colorScheme.onPrimaryContainer,
                sourceTagText = colorScheme.primary,
                levelError = Color(0xFFDC2626),
                levelWarn = Color(0xFFB45309),
                levelSuccess = Color(0xFF047857),
                levelInfo = extended.link,
                levelDebug = colorScheme.onSurfaceVariant,
                messageError = Color(0xFF991B1B),
                messageWarn = Color(0xFF92400E),
                messageSuccess = Color(0xFF065F46),
                messageInfo = colorScheme.onSurface,
                messageDebug = colorScheme.onSurfaceVariant,
                highlightBg = Color(0xFFFDE68A),
                highlightText = Color(0xFF78350F),
                jumpBottomBg = colorScheme.primary,
                jumpBottomContent = colorScheme.onPrimary,
            )
        }
    }
}

/**
 * Specialized, terminal-style Developer Log Console with live level & source filtering,
 * search highlighting, auto-scroll control, pause/resume capture, customizable columns,
 * word-wrap toggle, compact density, expandable height, copy filtered, and share actions.
 */
@Composable
fun DeveloperLogPanel(
    state: AutoModeState,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val allLines by AutoModeLogStore.lines.collectAsStateWithLifecycle()
    val isPaused by AutoModeLogStore.isPaused.collectAsStateWithLifecycle()

    // Console controls & preferences
    var showControls by remember { mutableStateOf(true) }
    var expanded by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }
    var followActiveProtocol by remember { mutableStateOf(false) }
    var selectedSources by remember { mutableStateOf(AutoModeLogStore.Source.entries.toSet()) }
    var selectedLevels by remember { mutableStateOf(AutoModeLogStore.Level.entries.toSet()) }
    var autoScroll by remember { mutableStateOf(true) }
    var showTimestamp by remember { mutableStateOf(true) }
    var showSourceTag by remember { mutableStateOf(true) }
    var wordWrap by remember { mutableStateOf(true) }
    var compactMode by remember { mutableStateOf(false) }

    val activeProtocol = when (state) {
        is AutoModeState.Connecting -> state.protocol
        is AutoModeState.Connected -> state.protocol
        else -> null
    }

    val effectiveSources = remember(followActiveProtocol, activeProtocol, selectedSources) {
        if (followActiveProtocol && activeProtocol != null) {
            setOf(AutoModeLogStore.Source.AUTO, AutoModeLogStore.sourceFor(activeProtocol))
        } else {
            selectedSources
        }
    }

    val filteredLines = remember(allLines, effectiveSources, selectedLevels, searchQuery) {
        AutoModeLogStore.filter(
            lines = allLines,
            sources = effectiveSources,
            levels = selectedLevels,
            query = searchQuery,
        )
    }

    // Single-pass live per-level counts across the full buffer for quick triage
    val levelCounts = remember(allLines) {
        var err = 0
        var wrn = 0
        var ok = 0
        var inf = 0
        var dbg = 0
        for (line in allLines) {
            when (line.level) {
                AutoModeLogStore.Level.ERROR -> err++
                AutoModeLogStore.Level.WARN -> wrn++
                AutoModeLogStore.Level.SUCCESS -> ok++
                AutoModeLogStore.Level.INFO -> inf++
                AutoModeLogStore.Level.DEBUG -> dbg++
            }
        }
        intArrayOf(err, wrn, ok, inf, dbg)
    }
    val errorCount = levelCounts[0]
    val warnCount = levelCounts[1]
    val okCount = levelCounts[2]
    val infoCount = levelCounts[3]
    val debugCount = levelCounts[4]

    val hasActiveFilter = searchQuery.isNotBlank() ||
        selectedSources.size != AutoModeLogStore.Source.entries.size ||
        selectedLevels.size != AutoModeLogStore.Level.entries.size ||
        (followActiveProtocol && activeProtocol != null)

    val listState = rememberLazyListState()
    val isAtBottom by remember {
        derivedStateOf {
            val info = listState.layoutInfo
            val lastVisible = info.visibleItemsInfo.lastOrNull()?.index ?: 0
            info.totalItemsCount == 0 || lastVisible >= info.totalItemsCount - 2
        }
    }

    LaunchedEffect(filteredLines.size, autoScroll) {
        if (autoScroll && filteredLines.isNotEmpty()) {
            listState.scrollToItem(filteredLines.size - 1)
        }
    }

    val metrics = rememberWindowMetrics()
    val compactToolbar = metrics.widthDp < 380

    val consoleHeight by animateDpAsState(
        targetValue = if (expanded) metrics.logExpandedHeight else metrics.logCollapsedHeight,
        animationSpec = tween(durationMillis = 260, easing = FastOutSlowInEasing),
        label = "consoleHeight",
    )

    val staticFullAlpha = remember { mutableFloatStateOf(1f) }
    val liveDotAlphaState: State<Float> = if (!isPaused) {
        val pulseTransition = rememberInfiniteTransition(label = "logPulse")
        pulseTransition.animateFloat(
            initialValue = 1f,
            targetValue = 0.25f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 900, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "liveDotAlpha",
        )
    } else {
        staticFullAlpha
    }

    val palette = rememberLogConsolePalette()

    val statusDotColor by animateColorAsState(
        targetValue = if (isPaused) palette.levelWarn else palette.levelSuccess,
        label = "statusDotColor",
    )

    Surface(
        shape = MaterialTheme.shapes.large,
        color = palette.headerBg,
        border = BorderStroke(1.dp, palette.border),
        modifier = modifier,
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            // ── Header toolbar (1 row on normal screens, clean 2 rows on narrow phones) ──
            val actionButtons: @Composable () -> Unit = {
                HeaderIconButton(
                    icon = if (isPaused) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
                    contentDescription = stringResource(
                        if (isPaused) R.string.log_resume else R.string.log_pause,
                    ),
                    tint = if (isPaused) palette.levelWarn else palette.textPrimary,
                    highlightedBg = palette.highlightedButtonBg,
                    onClick = { AutoModeLogStore.setPaused(!isPaused) },
                )
                HeaderIconButton(
                    icon = if (expanded) Icons.Rounded.UnfoldLess else Icons.Rounded.UnfoldMore,
                    contentDescription = stringResource(
                        if (expanded) R.string.log_collapse else R.string.log_expand,
                    ),
                    tint = palette.textPrimary,
                    highlightedBg = palette.highlightedButtonBg,
                    onClick = { expanded = !expanded },
                )
                HeaderIconButton(
                    icon = Icons.Rounded.Tune,
                    contentDescription = stringResource(R.string.log_controls_toggle),
                    tint = when {
                        showControls -> palette.highlightedButtonTint
                        hasActiveFilter -> palette.levelInfo
                        else -> palette.textPrimary
                    },
                    highlighted = showControls,
                    highlightedBg = palette.highlightedButtonBg,
                    onClick = { showControls = !showControls },
                )
                HeaderIconButton(
                    icon = Icons.Rounded.ContentCopy,
                    contentDescription = stringResource(R.string.auto_mode_log_copy),
                    tint = palette.textPrimary,
                    highlightedBg = palette.highlightedButtonBg,
                    onClick = {
                        val text = AutoModeLogStore.asText(
                            lines = filteredLines,
                            showTimestamp = showTimestamp,
                            showSource = showSourceTag,
                            showLevel = true,
                        )
                        if (text.isNotEmpty()) {
                            val clipboard =
                                context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            clipboard.setPrimaryClip(ClipData.newPlainText("VpnMLog", text))
                            Toast.makeText(
                                context,
                                context.getString(R.string.auto_mode_log_copied),
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                    },
                )
                HeaderIconButton(
                    icon = Icons.Rounded.Share,
                    contentDescription = stringResource(R.string.log_share),
                    tint = palette.textPrimary,
                    highlightedBg = palette.highlightedButtonBg,
                    onClick = {
                        val text = AutoModeLogStore.asText(
                            lines = filteredLines,
                            showTimestamp = showTimestamp,
                            showSource = showSourceTag,
                            showLevel = true,
                        )
                        if (text.isNotEmpty()) {
                            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(Intent.EXTRA_SUBJECT, "VpnM Developer Log")
                                putExtra(Intent.EXTRA_TEXT, text)
                            }
                            runCatching {
                                context.startActivity(
                                    Intent.createChooser(
                                        shareIntent,
                                        context.getString(R.string.log_share),
                                    ),
                                )
                            }
                        }
                    },
                )
                HeaderIconButton(
                    icon = Icons.Rounded.DeleteOutline,
                    contentDescription = stringResource(R.string.auto_mode_log_clear),
                    tint = palette.levelError.copy(alpha = 0.85f),
                    highlightedBg = palette.highlightedButtonBg,
                    onClick = { AutoModeLogStore.clear() },
                )
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = if (compactToolbar) 10.dp else 12.dp, vertical = 9.dp),
                verticalArrangement = Arrangement.spacedBy(if (compactToolbar) 6.dp else 0.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(28.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Terminal,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.auto_mode_log_title),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = palette.textPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Box(
                                modifier = Modifier
                                    .size(7.dp)
                                    .graphicsLayer { alpha = liveDotAlphaState.value }
                                    .clip(CircleShape)
                                    .background(statusDotColor),
                            )
                        }
                        Text(
                            text = stringResource(
                                R.string.log_line_count,
                                filteredLines.size,
                                allLines.size,
                            ),
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontFamily = FontFamily.Monospace,
                                fontFeatureSettings = "tnum",
                                fontSize = 10.sp,
                            ),
                            color = palette.textMuted,
                        )
                    }
                    if (!compactToolbar) {
                        actionButtons()
                    }
                }
                if (compactToolbar) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        actionButtons()
                    }
                }
            }

            // ── Collapsible specialized filter & display settings ──
            AnimatedVisibility(
                visible = showControls,
                enter = expandVertically() + fadeIn(),
                exit = shrinkVertically() + fadeOut(),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(palette.controlsBg)
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(9.dp),
                ) {
                    // Compact terminal search bar
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = palette.searchFieldBg,
                        border = BorderStroke(0.75.dp, palette.border),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                        ) {
                            Icon(
                                Icons.Rounded.Search,
                                contentDescription = null,
                                tint = palette.textMuted,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Box(modifier = Modifier.weight(1f)) {
                                if (searchQuery.isEmpty()) {
                                    Text(
                                        text = stringResource(R.string.log_search_placeholder),
                                        style = MaterialTheme.typography.bodySmall.copy(
                                            fontFamily = FontFamily.Monospace,
                                        ),
                                        color = palette.textMuted,
                                    )
                                }
                                BasicTextField(
                                    value = searchQuery,
                                    onValueChange = { searchQuery = it },
                                    singleLine = true,
                                    textStyle = MaterialTheme.typography.bodySmall.copy(
                                        color = palette.textPrimary,
                                        fontFamily = FontFamily.Monospace,
                                    ),
                                    cursorBrush = SolidColor(palette.levelInfo),
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                            if (searchQuery.isNotEmpty()) {
                                Icon(
                                    Icons.Rounded.Close,
                                    contentDescription = stringResource(R.string.log_reset_filters),
                                    tint = palette.textMuted,
                                    modifier = Modifier
                                        .size(16.dp)
                                        .clip(CircleShape)
                                        .clickable { searchQuery = "" },
                                )
                            }
                        }
                    }

                    // Level filter chips with color dots and live counts
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        val levelItems = listOf(
                            Triple(AutoModeLogStore.Level.ERROR, palette.levelError, errorCount),
                            Triple(AutoModeLogStore.Level.WARN, palette.levelWarn, warnCount),
                            Triple(AutoModeLogStore.Level.SUCCESS, palette.levelSuccess, okCount),
                            Triple(AutoModeLogStore.Level.INFO, palette.levelInfo, infoCount),
                            Triple(AutoModeLogStore.Level.DEBUG, palette.levelDebug, debugCount),
                        )
                        levelItems.forEach { (level, color, count) ->
                            val selected = level in selectedLevels
                            LogFilterPill(
                                label = "${level.tag.trim()} $count",
                                selected = selected,
                                accent = color,
                                palette = palette,
                                showDot = true,
                                onClick = {
                                    selectedLevels = if (selected && selectedLevels.size > 1) {
                                        selectedLevels - level
                                    } else if (selected) {
                                        AutoModeLogStore.Level.entries.toSet()
                                    } else {
                                        selectedLevels + level
                                    }
                                },
                            )
                        }
                    }

                    // Source filter chips + follow active protocol
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        LogFilterPill(
                            label = stringResource(R.string.log_follow_protocol),
                            selected = followActiveProtocol,
                            accent = palette.levelSuccess,
                            palette = palette,
                            onClick = { followActiveProtocol = !followActiveProtocol },
                        )
                        AutoModeLogStore.Source.entries.forEach { source ->
                            val active = source in effectiveSources
                            LogFilterPill(
                                label = source.name,
                                selected = active,
                                accent = palette.levelInfo,
                                palette = palette,
                                onClick = {
                                    followActiveProtocol = false
                                    selectedSources = if (source in selectedSources && selectedSources.size > 1) {
                                        selectedSources - source
                                    } else if (source in selectedSources) {
                                        AutoModeLogStore.Source.entries.toSet()
                                    } else {
                                        selectedSources + source
                                    }
                                },
                            )
                        }
                    }

                    // Display & behavior toggle chips
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        LogToggleChip(
                            label = stringResource(R.string.log_auto_scroll),
                            checked = autoScroll,
                            palette = palette,
                            onClick = { autoScroll = !autoScroll },
                        )
                        LogToggleChip(
                            label = stringResource(R.string.log_timestamps),
                            checked = showTimestamp,
                            palette = palette,
                            onClick = { showTimestamp = !showTimestamp },
                        )
                        LogToggleChip(
                            label = stringResource(R.string.log_source_tag),
                            checked = showSourceTag,
                            palette = palette,
                            onClick = { showSourceTag = !showSourceTag },
                        )
                        LogToggleChip(
                            label = stringResource(R.string.log_word_wrap),
                            checked = wordWrap,
                            palette = palette,
                            onClick = { wordWrap = !wordWrap },
                        )
                        LogToggleChip(
                            label = stringResource(R.string.log_compact),
                            checked = compactMode,
                            palette = palette,
                            onClick = { compactMode = !compactMode },
                        )
                    }
                }
            }

            HorizontalDivider(thickness = 1.dp, color = palette.border)

            // ── Theme-aware console viewport ──
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(consoleHeight)
                    .background(palette.viewportBg),
            ) {
                if (filteredLines.isEmpty()) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(20.dp),
                    ) {
                        Text(
                            text = stringResource(
                                if (allLines.isEmpty()) {
                                    R.string.auto_mode_log_empty
                                } else {
                                    R.string.log_no_matches
                                },
                            ),
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontFamily = FontFamily.Monospace,
                            ),
                            color = palette.textMuted,
                        )
                        if (hasActiveFilter && allLines.isNotEmpty()) {
                            Spacer(modifier = Modifier.height(6.dp))
                            TextButton(
                                onClick = {
                                    searchQuery = ""
                                    followActiveProtocol = false
                                    selectedSources = AutoModeLogStore.Source.entries.toSet()
                                    selectedLevels = AutoModeLogStore.Level.entries.toSet()
                                },
                            ) {
                                Text(
                                    text = stringResource(R.string.log_reset_filters),
                                    color = palette.levelInfo,
                                )
                            }
                        }
                    }
                } else {
                    val horizontalScrollState = rememberScrollState()
                    val listModifier = if (wordWrap) {
                        Modifier.fillMaxSize()
                    } else {
                        Modifier
                            .fillMaxSize()
                            .horizontalScroll(horizontalScrollState)
                    }

                    SelectionContainer(modifier = listModifier) {
                        LazyColumn(
                            state = listState,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(if (compactMode) 1.dp else 4.dp),
                            modifier = Modifier.fillMaxSize(),
                        ) {
                            itemsIndexed(
                                items = filteredLines,
                                key = { index, line -> "${line.timestamp}-${line.source.ordinal}-$index" },
                            ) { _, line ->
                                LogLineRow(
                                    line = line,
                                    showTimestamp = showTimestamp,
                                    showSource = showSourceTag,
                                    compact = compactMode,
                                    wordWrap = wordWrap,
                                    query = searchQuery.trim(),
                                    palette = palette,
                                )
                            }
                        }
                    }
                }

                // Floating Jump to bottom button when user scrolled up
                androidx.compose.animation.AnimatedVisibility(
                    visible = filteredLines.isNotEmpty() && !isAtBottom,
                    enter = fadeIn(),
                    exit = fadeOut(),
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(10.dp),
                ) {
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = palette.jumpBottomBg,
                        shadowElevation = 6.dp,
                        modifier = Modifier.clickable {
                            scope.launch {
                                listState.animateScrollToItem(filteredLines.size - 1)
                            }
                        },
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
                        ) {
                            Icon(
                                Icons.Rounded.ArrowDownward,
                                contentDescription = stringResource(R.string.log_jump_bottom),
                                tint = palette.jumpBottomContent,
                                modifier = Modifier.size(14.dp),
                            )
                            Text(
                                text = stringResource(R.string.log_jump_bottom),
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontWeight = FontWeight.Bold,
                                ),
                                color = palette.jumpBottomContent,
                            )
                        }
                    }
                }
            }

            HorizontalDivider(thickness = 1.dp, color = palette.border)

            // ── Compact footer summary bar ──
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier
                    .fillMaxWidth()
                    .background(palette.headerBg)
                    .padding(horizontal = 12.dp, vertical = 7.dp),
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    FooterCount(label = "ERR", count = errorCount, color = palette.levelError, mutedColor = palette.textMuted)
                    FooterCount(label = "WRN", count = warnCount, color = palette.levelWarn, mutedColor = palette.textMuted)
                    FooterCount(label = "OK", count = okCount, color = palette.levelSuccess, mutedColor = palette.textMuted)
                }
                Text(
                    text = stringResource(
                        if (isPaused) R.string.log_status_paused else R.string.log_status_live,
                    ),
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 10.sp,
                        letterSpacing = 0.8.sp,
                    ),
                    color = statusDotColor,
                )
            }
        }
    }
}

@Composable
private fun HeaderIconButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
    tint: Color,
    highlighted: Boolean = false,
    highlightedBg: Color,
    onClick: () -> Unit,
) {
    IconButton(
        onClick = onClick,
        modifier = Modifier
            .size(31.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(if (highlighted) highlightedBg else Color.Transparent),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = tint,
            modifier = Modifier.size(16.dp),
        )
    }
}

@Composable
private fun LogFilterPill(
    label: String,
    selected: Boolean,
    accent: Color,
    palette: LogConsolePalette,
    showDot: Boolean = false,
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = if (selected) accent.copy(alpha = 0.16f) else Color.Transparent,
        border = BorderStroke(
            width = 0.75.dp,
            color = if (selected) accent.copy(alpha = 0.65f) else palette.border,
        ),
        modifier = Modifier.clickable(onClick = onClick),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
        ) {
            if (showDot) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(if (selected) accent else palette.textMuted),
                )
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall.copy(
                    fontFamily = FontFamily.Monospace,
                    fontFeatureSettings = "tnum",
                    fontSize = 10.5.sp,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                ),
                color = if (selected) accent else palette.textMuted,
            )
        }
    }
}

@Composable
private fun LogToggleChip(
    label: String,
    checked: Boolean,
    palette: LogConsolePalette,
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = if (checked) palette.levelSuccess.copy(alpha = 0.14f) else Color.Transparent,
        border = BorderStroke(
            width = 0.75.dp,
            color = if (checked) palette.levelSuccess.copy(alpha = 0.55f) else palette.border,
        ),
        modifier = Modifier.clickable(onClick = onClick),
    ) {
        Text(
            text = if (checked) "✓ $label" else label,
            style = MaterialTheme.typography.labelSmall.copy(
                fontSize = 10.5.sp,
                fontWeight = if (checked) FontWeight.SemiBold else FontWeight.Normal,
            ),
            color = if (checked) palette.levelSuccess else palette.textMuted,
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
        )
    }
}

@Composable
private fun LogLineRow(
    line: AutoModeLogStore.Line,
    showTimestamp: Boolean,
    showSource: Boolean,
    compact: Boolean,
    wordWrap: Boolean,
    query: String,
    palette: LogConsolePalette,
) {
    val levelColor = when (line.level) {
        AutoModeLogStore.Level.ERROR -> palette.levelError
        AutoModeLogStore.Level.WARN -> palette.levelWarn
        AutoModeLogStore.Level.SUCCESS -> palette.levelSuccess
        AutoModeLogStore.Level.INFO -> palette.levelInfo
        AutoModeLogStore.Level.DEBUG -> palette.levelDebug
    }
    val fontSize = if (compact) 10.sp else 11.sp
    val lineHeight = if (compact) 13.5.sp else 15.5.sp

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = if (compact) 0.5.dp else 1.5.dp),
        verticalAlignment = Alignment.Top,
    ) {
        // Subtle vertical severity indicator bar
        Box(
            modifier = Modifier
                .width(2.5.dp)
                .height(if (compact) 12.dp else 14.dp)
                .padding(top = 1.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(levelColor.copy(alpha = if (line.level == AutoModeLogStore.Level.DEBUG) 0.35f else 0.9f)),
        )
        Spacer(modifier = Modifier.width(6.dp))
        Text(
            text = remember(line, showTimestamp, showSource, query, levelColor, palette) {
                buildLogAnnotatedString(
                    line = line,
                    levelColor = levelColor,
                    showTimestamp = showTimestamp,
                    showSource = showSource,
                    query = query,
                    palette = palette,
                )
            },
            style = MaterialTheme.typography.bodySmall.copy(
                fontFamily = FontFamily.Monospace,
                fontSize = fontSize,
                lineHeight = lineHeight,
                fontFeatureSettings = "tnum",
            ),
            softWrap = wordWrap,
            maxLines = if (wordWrap) Int.MAX_VALUE else 1,
        )
    }
}

private fun buildLogAnnotatedString(
    line: AutoModeLogStore.Line,
    levelColor: Color,
    showTimestamp: Boolean,
    showSource: Boolean,
    query: String,
    palette: LogConsolePalette,
): AnnotatedString = buildAnnotatedString {
    if (showTimestamp) {
        pushStyle(SpanStyle(color = palette.textMuted))
        append(AutoModeLogStore.formatTimestampOnly(line))
        append(' ')
        pop()
    }
    pushStyle(SpanStyle(color = levelColor, fontWeight = FontWeight.Bold))
    append(line.level.tag.trim())
    append(' ')
    pop()
    if (showSource) {
        pushStyle(SpanStyle(color = palette.sourceTagText))
        append('[')
        append(line.source.name)
        append("] ")
        pop()
    }
    val messageStart = length
    pushStyle(
        SpanStyle(
            color = when (line.level) {
                AutoModeLogStore.Level.ERROR -> palette.messageError
                AutoModeLogStore.Level.WARN -> palette.messageWarn
                AutoModeLogStore.Level.SUCCESS -> palette.messageSuccess
                AutoModeLogStore.Level.DEBUG -> palette.messageDebug
                AutoModeLogStore.Level.INFO -> palette.messageInfo
            },
        ),
    )
    append(line.text)
    pop()

    if (query.isNotEmpty()) {
        val fullLower = line.lowerText
        val queryLower = query.lowercase()
        var index = fullLower.indexOf(queryLower)
        while (index >= 0) {
            addStyle(
                style = SpanStyle(
                    background = palette.highlightBg,
                    color = palette.highlightText,
                    fontWeight = FontWeight.Bold,
                ),
                start = messageStart + index,
                end = messageStart + index + query.length,
            )
            index = fullLower.indexOf(queryLower, startIndex = index + query.length)
        }
    }
}

@Composable
private fun FooterCount(
    label: String,
    count: Int,
    color: Color,
    mutedColor: Color,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(if (count > 0) color else mutedColor.copy(alpha = 0.45f)),
        )
        Text(
            text = "$label: $count",
            style = MaterialTheme.typography.labelSmall.copy(
                fontFamily = FontFamily.Monospace,
                fontFeatureSettings = "tnum",
                fontSize = 10.sp,
            ),
            color = if (count > 0) color else mutedColor,
        )
    }
}
