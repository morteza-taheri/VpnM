package vn.unlimit.vpngate.automode

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Shared Auto Mode log window store:
 * a bounded, timestamped, source-tagged, level-classified ring buffer of log lines
 * fed by [AutoModeModuleLogTap] (the real per-module outputs) and the Auto Mode
 * controller lines.
 */
object AutoModeLogStore {

    /** Which stack a line originates from — drives the per-protocol filter. */
    enum class Source { AUTO, SOFTETHER, OPENVPN, SSTP, SYSTEM }

    /** Severity classification inferred from log content for fast triage & filtering. */
    enum class Level(val tag: String) {
        ERROR("ERR"),
        WARN("WRN"),
        SUCCESS("OK "),
        INFO("INF"),
        DEBUG("DBG"),
    }

    data class Line(
        val timestamp: Long,
        val source: Source,
        val text: String,
        val level: Level = inferLevel(text),
        internal val lowerText: String = text.lowercase(Locale.ROOT),
    )

    private const val MAX_LINES = 2000

    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    private val buffer = ArrayDeque<Line>(MAX_LINES)
    private val pauseListeners = mutableListOf<(Boolean) -> Unit>()

    private val _lines = MutableStateFlow<List<Line>>(emptyList())
    val lines: StateFlow<List<Line>> = _lines

    private val _isPaused = MutableStateFlow(false)
    val isPaused: StateFlow<Boolean> = _isPaused

    @Volatile
    private var paused = false

    @Volatile
    private var uiCoalesceIntervalMs: Long = 0L

    private val flushScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var flushJob: Job? = null
    private var dirty = false

    fun setUiCoalesceIntervalMs(intervalMs: Long) {
        uiCoalesceIntervalMs = intervalMs.coerceAtLeast(0L)
        if (uiCoalesceIntervalMs == 0L) {
            flushPending()
        }
    }

    fun flushPending() {
        val snapshot = synchronized(this) {
            flushJob?.cancel()
            flushJob = null
            if (!dirty) return
            dirty = false
            buffer.toList()
        }
        _lines.value = snapshot
    }

    private fun snapshot(): List<Line> = synchronized(this) { buffer.toList() }

    fun inferLevel(text: String): Level = inferLevelFromLower(text.lowercase(Locale.ROOT))

    private fun inferLevelFromLower(lower: String): Level = when {
        lower.contains("error") ||
            lower.contains("fail") ||
            lower.contains("exception") ||
            lower.contains("fatal") ||
            lower.contains("denied") ||
            lower.contains("refused") ||
            lower.contains("timeout") ||
            lower.contains("unreachable") ||
            lower.contains("crash") ||
            lower.contains("abort") ||
            lower.startsWith("e/") -> Level.ERROR
        lower.contains("warn") ||
            lower.contains("retry") ||
            lower.contains("reconnect") ||
            lower.contains("fallback") ||
            lower.contains("cancel") ||
            lower.contains("skip") ||
            lower.startsWith("w/") -> Level.WARN
        lower.contains("connected") && !lower.contains("disconnected") ||
            lower.contains("success") ||
            lower.contains("established") ||
            lower.contains("authenticated") ||
            lower.contains("tunnel up") ||
            lower.contains("ready") -> Level.SUCCESS
        lower.contains("debug") ||
            lower.contains("trace") ||
            lower.startsWith("d/") ||
            lower.startsWith("v/") -> Level.DEBUG
        else -> Level.INFO
    }

    fun add(source: Source, text: String) {
        if (paused || text.isBlank()) return
        val immediateSnapshot: List<Line>?
        synchronized(this) {
            if (paused) return
            val cleaned = text.replace('\n', ' ').trim()
            val lower = cleaned.lowercase(Locale.ROOT)
            val line = Line(
                timestamp = System.currentTimeMillis(),
                source = source,
                text = cleaned,
                level = inferLevelFromLower(lower),
                lowerText = lower,
            )
            while (buffer.size >= MAX_LINES) {
                buffer.removeFirst()
            }
            buffer.addLast(line)
            val interval = uiCoalesceIntervalMs
            if (interval <= 0L) {
                dirty = false
                immediateSnapshot = buffer.toList()
            } else {
                immediateSnapshot = null
                dirty = true
                if (flushJob?.isActive != true) {
                    flushJob = flushScope.launch {
                        delay(interval)
                        flushPending()
                    }
                }
            }
        }
        if (immediateSnapshot != null) {
            _lines.value = immediateSnapshot
        }
    }

    /** All lines joined for clipboard copy (all sources, not filtered). */
    fun asText(): String = _lines.value.joinToString("\n") { format(it) }

    /** Selected/filtered lines formatted with user-chosen metadata columns. */
    fun asText(
        lines: List<Line>,
        showTimestamp: Boolean = true,
        showSource: Boolean = true,
        showLevel: Boolean = false,
    ): String = lines.joinToString("\n") {
        format(
            line = it,
            showTimestamp = showTimestamp,
            showSource = showSource,
            showLevel = showLevel,
        )
    }

    fun format(line: Line): String = format(
        line = line,
        showTimestamp = true,
        showSource = true,
        showLevel = false,
    )

    fun format(
        line: Line,
        showTimestamp: Boolean,
        showSource: Boolean,
        showLevel: Boolean,
    ): String {
        val parts = StringBuilder()
        if (showTimestamp) {
            val stamp = synchronized(timeFormat) { timeFormat.format(Date(line.timestamp)) }
            parts.append(stamp).append(' ')
        }
        if (showLevel) {
            parts.append('[').append(line.level.tag.trim()).append("] ")
        }
        if (showSource) {
            parts.append(line.source.name).append(": ")
        }
        parts.append(line.text)
        return parts.toString()
    }

    fun formatTimestampOnly(line: Line): String =
        synchronized(timeFormat) { timeFormat.format(Date(line.timestamp)) }

    fun clear() {
        synchronized(this) {
            buffer.clear()
            _lines.value = emptyList()
        }
    }

    /**
     * Filter lines for the log panel: while Auto Mode is driving a specific
     * protocol, show that protocol's module output plus the AUTO lines;
     * with no active protocol show everything (SYSTEM included).
     */
    fun filterFor(protocol: AutoModeProtocol?): List<Line> {
        if (protocol == null) return _lines.value
        val moduleSource = sourceFor(protocol)
        return _lines.value.filter { it.source == Source.AUTO || it.source == moduleSource }
    }

    fun sourceFor(protocol: AutoModeProtocol): Source = when (protocol) {
        AutoModeProtocol.SOFTETHER_TCP, AutoModeProtocol.SOFTETHER_UDP -> Source.SOFTETHER
        AutoModeProtocol.OPENVPN_TCP, AutoModeProtocol.OPENVPN_UDP -> Source.OPENVPN
        AutoModeProtocol.MS_SSTP -> Source.SSTP
        AutoModeProtocol.L2TP_IPSEC -> Source.SYSTEM
    }

    /**
     * Flexible multi-criteria filter used by the specialized Developer Log console.
     */
    fun filter(
        lines: List<Line>,
        sources: Set<Source>? = null,
        levels: Set<Level>? = null,
        query: String = "",
    ): List<Line> {
        val q = query.trim().lowercase(Locale.ROOT)
        return lines.filter { line ->
            val sourceOk = sources == null || line.source in sources
            val levelOk = levels == null || line.level in levels
            val queryOk = q.isEmpty() ||
                line.lowerText.contains(q) ||
                line.source.name.lowercase(Locale.ROOT).contains(q) ||
                line.level.name.lowercase(Locale.ROOT).contains(q)
            sourceOk && levelOk && queryOk
        }
    }

    fun addPauseListener(listener: (Boolean) -> Unit) {
        val current = synchronized(this) {
            if (listener !in pauseListeners) {
                pauseListeners.add(listener)
            }
            paused
        }
        listener(current)
    }

    fun removePauseListener(listener: (Boolean) -> Unit) {
        synchronized(this) {
            pauseListeners.remove(listener)
        }
    }

    /** Pause/resume live log capture. */
    fun setPaused(value: Boolean) {
        val listeners = synchronized(this) {
            if (paused == value) return
            paused = value
            _isPaused.value = value
            pauseListeners.toList()
        }
        listeners.forEach { it(value) }
    }
}
