package vn.unlimit.vpngate.automode

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.preference.PreferenceManager
import de.blinkt.openvpn.core.ConnectionStatus
import de.blinkt.openvpn.core.LogItem
import de.blinkt.openvpn.core.VpnStatus
import kittoku.osc.preference.OscPrefKey
import vn.unlimit.softether.SoftEtherVpnService
import java.io.BufferedReader
import java.io.InputStreamReader

/**
 * Taps the real module outputs and feeds them into [AutoModeLogStore]:
 *  - SoftEther: [SoftEtherVpnService] state changes plus the module's own
 *    logcat output (ConnectionController / SoftEtherProtocol / SoftEtherJNI /
 *    SoftEtherVpnService / TunTerminal tags are all logged by the SoftEther
 *    stack in this process).
 *  - OpenVPN: [VpnStatus.LogListener] — the module's canonical log stream.
 *  - MS-SSTP: the kittoku OSC service's logcat output (SstpVpnService /
 *    SSTPController / SstpClient / osc tags) plus the ROOT_STATE pref.
 *
 * `logcat -s TAG...` on a normal app reads only its own process's entries,
 * which is exactly the module output we want — no extra permissions.
 */
object AutoModeModuleLogTap :
    SoftEtherVpnService.StateListener,
    VpnStatus.LogListener,
    VpnStatus.StateListener {

    private const val TAG = "AutoModeLogTap"

    /** Tags of the SoftEther stack (JNI + Kotlin service layer). */
    private val SOFTETHER_TAGS =
        arrayOf("ConnectionController", "SoftEtherProtocol", "SoftEtherJNI", "SoftEtherVpnService", "TunTerminal", "KeepAliveManager", "SoftEtherClient")

    /** Tags of the kittoku OSC (MS-SSTP) stack. */
    private val SSTP_TAGS =
        arrayOf("SstpVpnService", "SSTPController", "SstpClient", "OSC", "Muxer", "SstpProtocol", "ControlPacket", "DataPacket", "SstpServer")

    private var prefs: SharedPreferences? = null
    private var logcatThread: Thread? = null

    /**
     * BLOCK v1.0.81 (review finding #7): the logcat child process.
     *
     * [stopLogcatTap] used to only interrupt the reader thread and drop the
     * reference. `Thread.interrupt()` does NOT unblock a `readLine()` on a
     * process stream, and nothing ever called `destroy()`, so every
     * attach/detach cycle leaked one `logcat` process that kept running (and
     * kept a pipe open) for the lifetime of the app process.
     */
    @Volatile
    private var logcatProcess: Process? = null

    @Volatile
    private var logcatRunning = false

    @Volatile
    private var attached = false

    @Volatile
    private var foregroundActive = false

    @Volatile
    private var autoModeActive = false

    private val pauseListener: (Boolean) -> Unit = { _ ->
        syncLogcatState()
    }

    fun setForegroundActive(active: Boolean) {
        if (foregroundActive == active) return
        foregroundActive = active
        syncLogcatState()
    }

    fun setAutoModeActive(active: Boolean) {
        if (autoModeActive == active) return
        autoModeActive = active
        syncLogcatState()
    }

    @Synchronized
    private fun syncLogcatState() {
        val shouldRun = attached && !AutoModeLogStore.isPaused.value && (foregroundActive || autoModeActive)
        if (shouldRun) {
            startLogcatTap()
        } else {
            stopLogcatTap()
        }
    }

    private val sstpStateListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == OscPrefKey.ROOT_STATE.toString()) {
                val up = prefs?.getBoolean(key, false) == true
                AutoModeLogStore.add(AutoModeLogStore.Source.SSTP, "ROOT_STATE = $up")
            }
        }

    fun attach(context: Context) {
        if (attached) return
        attached = true
        prefs = PreferenceManager.getDefaultSharedPreferences(context.applicationContext)
        prefs?.registerOnSharedPreferenceChangeListener(sstpStateListener)
        SoftEtherVpnService.addStateListener(this)
        VpnStatus.addLogListener(this)
        VpnStatus.addStateListener(this)
        AutoModeLogStore.addPauseListener(pauseListener)
        Log.d(TAG, "Module log tap attached (paused=${AutoModeLogStore.isPaused.value})")
    }

    fun detach() {
        attached = false
        AutoModeLogStore.removePauseListener(pauseListener)
        prefs?.unregisterOnSharedPreferenceChangeListener(sstpStateListener)
        prefs = null
        SoftEtherVpnService.removeStateListener(this)
        VpnStatus.removeLogListener(this)
        VpnStatus.removeStateListener(this)
        syncLogcatState()
    }

    // ---- SoftEther: state stream ----

    override fun onSoftEtherStateChanged(state: String, assignedIp: String) {
        val text = if (assignedIp.isNotEmpty()) "$state ip=$assignedIp" else state
        AutoModeLogStore.add(AutoModeLogStore.Source.SOFTETHER, text)
    }

    // ---- OpenVPN: canonical module log stream ----

    override fun newLog(logItem: LogItem) {
        // State/log lines the OpenVPN module itself produced.
        AutoModeLogStore.add(AutoModeLogStore.Source.OPENVPN, logItem.toString())
    }

    override fun updateState(
        state: String,
        logmessage: String,
        localizedResId: Int,
        status: ConnectionStatus,
        intent: android.content.Intent?,
    ) {
        // Not duplicated into the store: newLog receives the same events
        // already formatted by the module.
    }

    override fun setConnectedVPN(uuid: String?) {
        // Not used for the log window.
    }

    // ---- logcat tap for the native stacks ----

    private fun startLogcatTap() {
        if (logcatRunning) return
        logcatRunning = true
        val tags = SOFTETHER_TAGS + SSTP_TAGS
        val command = arrayOf("logcat", "-v", "time", "-s") + tags
        logcatThread = Thread({
            var localProcess: Process? = null
            try {
                val process = Runtime.getRuntime().exec(command)
                localProcess = process
                logcatProcess = process
                if (!logcatRunning) {
                    runCatching { process.destroy() }
                    if (logcatProcess === process) logcatProcess = null
                    return@Thread
                }
                val reader = BufferedReader(InputStreamReader(process.inputStream))
                while (logcatRunning) {
                    val raw = reader.readLine() ?: break
                    if (raw.isBlank()) continue
                    val parsed = parseLogcatLine(raw) ?: continue
                    if (parsed.second in SOFTETHER_TAGS) {
                        AutoModeLogStore.add(AutoModeLogStore.Source.SOFTETHER, parsed.first)
                    } else if (parsed.second in SSTP_TAGS) {
                        AutoModeLogStore.add(AutoModeLogStore.Source.SSTP, parsed.first)
                    }
                }
            } catch (e: Exception) {
                if (logcatRunning) {
                    Log.w(TAG, "logcat tap stopped: ${e.message}")
                }
            } finally {
                // BLOCK v1.0.81 (review finding #7): release the child process on
                // every exit path, including the one where the reader ended on
                // its own because logcat died.
                runCatching { localProcess?.destroy() }
                if (localProcess != null && logcatProcess === localProcess) {
                    logcatProcess = null
                }
            }
        }, "AutoModeLogcatTap").apply {
            isDaemon = true
            start()
        }
    }

    private fun stopLogcatTap() {
        logcatRunning = false
        // Destroying the process closes its stdout, which is what actually
        // unblocks the reader; `interrupt()` alone does not (see the field
        // comment). Both are issued so a reader parked in `readLine()` exits
        // promptly instead of waiting for the next log line.
        runCatching { logcatProcess?.destroy() }
        logcatProcess = null
        logcatThread?.interrupt()
        logcatThread = null
    }

    /**
     * `logcat -v time -s TAG` prints `MM-DD HH:MM:SS.mmm LEVEL/TAG( PID): msg`
     * Keep only the message part; the store adds its own timestamp.
     */
    private fun parseLogcatLine(raw: String): Pair<String, String>? {
        val closeParen = raw.indexOf("): ")
        if (closeParen < 0) return null
        val head = raw.substring(0, closeParen)
        val openParen = head.lastIndexOf('(')
        if (openParen < 0) return null
        val tag = head.substring(head.lastIndexOf('/', openParen - 1) + 1, openParen).trim()
        val message = raw.substring(closeParen + 3)
        if (message.isBlank()) return null
        return message to tag
    }
}
