package vn.unlimit.vpngate.automode

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Shared Auto Mode log window store.
 *
 * Producers include Android's main thread, native-module callbacks and the
 * logcat reader. Adding a line must therefore be O(1) and must never rebuild
 * or publish the UI's complete 2,000-line snapshot on the caller's thread.
 * Lines are queued cheaply and published in bounded batches on Dispatchers.Default.
 */
object AutoModeLogStore {

    enum class Source { AUTO, SOFTETHER, OPENVPN, SSTP, SYSTEM }

    data class Line(
        val timestamp: Long,
        val source: Source,
        val text: String,
    )

    private const val MAX_LINES = 2000
    private const val PUBLISH_INTERVAL_MS = 150L

    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private val _lines = MutableStateFlow<List<Line>>(emptyList())
    val lines: StateFlow<List<Line>> = _lines

    private val pendingLock = Any()
    private val pending = ArrayDeque<Line>()
    private val flushScheduled = AtomicBoolean(false)
    private val flushScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Volatile
    private var paused = false

    fun add(source: Source, text: String) {
        if (paused || text.isBlank()) return
        val line = Line(System.currentTimeMillis(), source, text.replace('\\n', ' ').trim())
        synchronized(pendingLock) {
            if (paused) return
            pending.addLast(line)
            // Bound the unpublished queue too, so a pathological log burst
            // cannot grow memory while the background publisher is delayed.
            while (pending.size > MAX_LINES) pending.removeFirst()
        }
        scheduleFlush()
    }

    private fun scheduleFlush() {
        if (!flushScheduled.compareAndSet(false, true)) return
        flushScope.launch {
            delay(PUBLISH_INTERVAL_MS)
            flushPending()
            flushScheduled.set(false)
            val hasPending = synchronized(pendingLock) { pending.isNotEmpty() }
            if (hasPending) scheduleFlush()
        }
    }

    /**
     * Publish one bounded snapshot. The only O(n) work happens on the
     * background publisher, never on a logging callback or the UI thread.
     */
    private fun flushPending() {
        synchronized(pendingLock) {
            if (pending.isEmpty()) return
            val current = _lines.value
            val combined = ArrayList<Line>(minOf(MAX_LINES, current.size + pending.size))
            val total = current.size + pending.size
            val skipFromCurrent = (total - MAX_LINES).coerceAtLeast(0)
            if (skipFromCurrent < current.size) {
                for (index in skipFromCurrent until current.size) combined.add(current[index])
            }
            while (pending.isNotEmpty()) combined.add(pending.removeFirst())
            _lines.value = combined
        }
    }

    /** Deterministic flush seam for JVM tests; production uses the batch publisher. */
    internal fun flushPendingForTests() = flushPending()

    /** All published and queued lines joined for clipboard copy. */
    fun asText(): String {
        val snapshot = synchronized(pendingLock) {
            (_lines.value + pending.toList()).takeLast(MAX_LINES)
        }
        return snapshot.joinToString("\n") { format(it) }
    }

    fun format(line: Line): String {
        val stamp = synchronized(timeFormat) { timeFormat.format(Date(line.timestamp)) }
        return "$stamp ${line.source.name}: ${line.text}"
    }

    fun clear() {
        synchronized(pendingLock) {
            pending.clear()
            _lines.value = emptyList()
        }
    }

    fun filterFor(protocol: AutoModeProtocol?): List<Line> {
        val snapshot = _lines.value
        if (protocol == null) return snapshot
        val moduleSource = when (protocol) {
            AutoModeProtocol.SOFTETHER_TCP, AutoModeProtocol.SOFTETHER_UDP -> Source.SOFTETHER
            AutoModeProtocol.OPENVPN_TCP, AutoModeProtocol.OPENVPN_UDP -> Source.OPENVPN
            AutoModeProtocol.MS_SSTP -> Source.SSTP
            AutoModeProtocol.L2TP_IPSEC -> Source.SYSTEM
        }
        return snapshot.filter { it.source == Source.AUTO || it.source == moduleSource }
    }

    fun setPaused(value: Boolean) {
        paused = value
    }
}
