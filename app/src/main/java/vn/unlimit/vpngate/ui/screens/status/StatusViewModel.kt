package vn.unlimit.vpngate.ui.screens.status

import android.app.Activity
import android.app.Application
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.SharedPreferences
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.RemoteException
import android.util.Log
import android.widget.Toast
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.launch
import de.blinkt.openvpn.VpnProfile
import de.blinkt.openvpn.core.ConfigParser
import de.blinkt.openvpn.core.ConnectionStatus
import de.blinkt.openvpn.core.IOpenVPNServiceInternal
import de.blinkt.openvpn.core.OpenVPNManagement
import de.blinkt.openvpn.core.OpenVPNService
import de.blinkt.openvpn.core.ProfileManager
import de.blinkt.openvpn.core.VPNLaunchHelper
import de.blinkt.openvpn.core.VpnStatus
import de.blinkt.openvpn.utils.TotalTraffic
import kittoku.osc.preference.OscPrefKey
import kittoku.osc.service.SstpTrafficSnapshot
import kittoku.osc.service.SstpVpnService
import vn.unlimit.softether.SoftEtherTrafficSnapshot
import vn.unlimit.softether.SoftEtherVpnService
import vn.unlimit.vpngate.App
import vn.unlimit.vpngate.App.Companion.instance
import vn.unlimit.vpngate.BuildConfig
import vn.unlimit.vpngate.R
import vn.unlimit.vpngate.models.VPNGateConnection
import vn.unlimit.vpngate.utils.AppConfig
import vn.unlimit.vpngate.utils.DataUtil
import vn.unlimit.vpngate.utils.NotificationUtil
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStreamReader

/** Immutable snapshot of every UI-observable field the old StatusFragment wrote to views. */
data class StatusUiState(
    val connecting: Boolean = false,
    /** BLOCK v1.0.82: the report replaced the power button — see StatusScreen. */
    val connected: Boolean = false,
    val serverCountry: String = "",
    val serverHost: String = "",
    val serverIp: String = "",
    val protocolLabel: String = "",
    val assignedIp: String = "",
    val connectedSinceLabel: String = "",
    val todayDownload: String = TrafficStats.zeroVolume(),
    val todayUpload: String = TrafficStats.zeroVolume(),
    val statusText: String = "",
    val showCheckIp: Boolean = false,
    val excludedAppsCount: Int = 0,
    val downloadSession: String = TrafficStats.zeroVolume(),
    val downloadSpeed: String = TrafficStats.zeroSpeed(),
    val uploadSession: String = TrafficStats.zeroVolume(),
    val uploadSpeed: String = TrafficStats.zeroSpeed(),
    val totalDownload: String = TrafficStats.zeroVolume(),
    val totalUpload: String = TrafficStats.zeroVolume(),
)

/**
 * Port of StatusFragment's logic (service binding, OpenVPN/SoftEther/SSTP
 * listeners, connect/disconnect flows). Only the view layer moved to
 * Compose; every listener body and ordering is preserved.
 */
class StatusViewModel(application: Application) : AndroidViewModel(application) {
    companion object {
        private const val TAG = "StatusViewModel"
        const val START_VPN_SSTP: Int = 80
        const val ACTION_VPN_CONNECT: String = "kittoku.osc.connect"
        const val ACTION_VPN_DISCONNECT: String = "kittoku.osc.disconnect"
    }

    private val appContext: Context get() = getApplication<Application>().applicationContext
    val dataUtil: DataUtil = instance!!.dataUtil!!
    val state = MutableLiveData(StatusUiState())

    private fun update(transform: (StatusUiState) -> StatusUiState) {
        state.value = transform(state.value ?: StatusUiState())
    }

    private val handler = Handler(Looper.getMainLooper())

    var mVPNService: IOpenVPNServiceInternal? = null
    private val mConnection: ServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(className: ComponentName, service: IBinder) {
            mVPNService = IOpenVPNServiceInternal.Stub.asInterface(service)
        }

        override fun onServiceDisconnected(arg0: ComponentName) {
            mVPNService = null
        }
    }

    private var mVpnGateConnection: VPNGateConnection? = null
    private var isConnecting = false
    private var isAuthFailed = false
    private var vpnProfile: VpnProfile? = null
    private var isSSTPConnected = false
    private var isSSTPConnectOrDisconnecting = false
    private var isSoftEtherConnected = false
    private var lastOpenVpnInBytes = 0L
    private var lastOpenVpnOutBytes = 0L
    private var lastOpenVpnDiffInBytes = 0L
    private var lastOpenVpnDiffOutBytes = 0L

    // Cache of the formatted lifetime totals, so the per-second traffic tick does
    // not hit SharedPreferences. Invalidated by comparing the raw counters.
    private var cachedLifetimeTotals: List<String>? = null
    private var cachedInTotal = -1L
    private var cachedOutTotal = -1L
    private var cachedSoftEtherTotals: Pair<Long, Long>? = null
    private var cachedSstpTotals: Pair<Long, Long>? = null

    /** Timestamp of the last OpenVPN BYTECOUNT tick, to measure the real interval. */
    private var lastByteCountAtMs = 0L
    private lateinit var prefs: SharedPreferences
    private lateinit var prefsListener: SharedPreferences.OnSharedPreferenceChangeListener
    private lateinit var excludeAppsManager: vn.unlimit.vpngate.utils.ExcludeAppsManager
    private var isStarted = false
    private var isServiceBound = false

    // Results of the ActivityResult launchers — surfaced back to the screen
    // via the activity, which forwards here.
    var onVpnPermissionResult: ((Boolean) -> Unit)? = null

    private val isFreeConnected: Boolean
        get() = checkStatus() || isSoftEtherConnected || isSSTPConnected

    private val isAnyConnected: Boolean
        get() = checkStatus() || isSSTPConnected || isSoftEtherConnected

    private val connectionName: String
        get() {
            val method = dataUtil.getStringSetting(DataUtil.LAST_CONNECT_METHOD, "openvpn")
            val useUdp = if (method == "sstp") {
                false
            } else {
                dataUtil.getBooleanSetting(DataUtil.LAST_CONNECT_USE_UDP, false)
            }
            val baseName = mVpnGateConnection!!.getName(useUdp, method == "softether")
            return if (method == "sstp") {
                "MS-SSTP:$baseName"
            } else if (method == "softether") {
                "SoftEther:$baseName"
            } else {
                "OpenVPN:$baseName"
            }
        }

    // ------------------------------------------------------------------ init

    fun start(excludeAppsManager: vn.unlimit.vpngate.utils.ExcludeAppsManager) {
        this.excludeAppsManager = excludeAppsManager
        excludeAppsManager.setCallback(object :
            vn.unlimit.vpngate.utils.ExcludeAppsManager.ExcludeAppsCallback {
            override fun updateButtonText(count: Int) {
                update { it.copy(excludedAppsCount = count) }
            }

            override fun restartVpnIfRunning() {
                var vpnRestarted = false
                if (checkStatus()) {
                    stopVpn()
                    handler.postDelayed({ prepareVpn() }, 500)
                    vpnRestarted = true
                } else if (isSoftEtherConnected && mVpnGateConnection != null) {
                    stopVpn()
                    handler.postDelayed({
                        val useTcp = !dataUtil.getBooleanSetting(DataUtil.LAST_CONNECT_USE_UDP, false)
                        startSoftEtherConnection(useTcp)
                    }, 500)
                    vpnRestarted = true
                } else if (isSSTPConnected && mVpnGateConnection != null) {
                    startVpnSSTPService(ACTION_VPN_DISCONNECT)
                    handler.postDelayed({ connectSSTPVPN() }, 500)
                    vpnRestarted = true
                }
                if (vpnRestarted) {
                    Toast.makeText(
                        appContext,
                        appContext.getString(R.string.vpn_restarted_for_settings),
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
        })
        excludeAppsManager.updateExcludeAppsButtonText { _ ->
            update { it.copy(excludedAppsCount = excludeAppsManager.getExcludedAppsCount()) }
        }
        if (isStarted) {
            bindData()
            return
        }
        isStarted = true
        initSSTP()
        bindData()
        registerListeners()
        bindService()

        viewModelScope.launch {
            vn.unlimit.vpngate.state.GlobalVpnTracker.vpnState.collect { gState ->
                if (gState.status == vn.unlimit.vpngate.state.VpnConnectionStatus.DISCONNECTED ||
                    gState.status == vn.unlimit.vpngate.state.VpnConnectionStatus.ERROR) {
                    if (isSoftEtherConnected || isSSTPConnected) {
                        isSoftEtherConnected = false
                        isSSTPConnected = false
                        isConnecting = false
                        update {
                            it.copy(
                                connecting = false,
                                statusText = appContext.getString(
                                    R.string.tap_to_connect_last,
                                    connectionName,
                                ),
                                showCheckIp = false,
                            )
                        }
                    }
                }
            }
        }
    }

    override fun onCleared() {
        handler.removeCallbacksAndMessages(null)
        try {
            if (isStarted) {
                VpnStatus.removeStateListener(stateListener)
                VpnStatus.removeByteCountListener(byteCountListener)
                SoftEtherVpnService.removeStateListener(softEtherStateListener)
                SoftEtherVpnService.removeTrafficListener(softEtherTrafficListener)
                SstpVpnService.removeTrafficListener(sstpTrafficListener)
                if (this::prefs.isInitialized) {
                    prefs.unregisterOnSharedPreferenceChangeListener(prefsListener)
                }
            }
            TotalTraffic.saveTotal(appContext)
            if (isServiceBound) {
                appContext.unbindService(mConnection)
                isServiceBound = false
            }
        } catch (e: Exception) {
            Log.e(TAG, "onCleared cleanup error", e)
        }
        super.onCleared()
    }

    fun onResumeActivity() {
        if (isServiceBound) return
        try {
            val intent = Intent(appContext, OpenVPNService::class.java)
            OpenVPNService.mDisplaySpeed =
                dataUtil.getBooleanSetting(DataUtil.SETTING_NOTIFY_SPEED, DataUtil.DEFAULT_NOTIFY_SPEED)
            SoftEtherVpnService.mDisplaySpeed =
                dataUtil.getBooleanSetting(DataUtil.SETTING_NOTIFY_SPEED, DataUtil.DEFAULT_NOTIFY_SPEED)
            SstpVpnService.mDisplaySpeed =
                dataUtil.getBooleanSetting(DataUtil.SETTING_NOTIFY_SPEED, DataUtil.DEFAULT_NOTIFY_SPEED)
            intent.action = OpenVPNService.START_SERVICE
            isServiceBound = appContext.bindService(intent, mConnection, Context.BIND_AUTO_CREATE)
        } catch (ex: Exception) {
            ex.printStackTrace()
        }
    }

    fun onPauseActivity() {
        try {
            TotalTraffic.saveTotal(appContext)
            if (isServiceBound) {
                appContext.unbindService(mConnection)
                isServiceBound = false
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun bindService() {
        // onResumeActivity() handles (re)binding when the screen is visible.
    }

    private fun registerListeners() {
        VpnStatus.addStateListener(stateListener)
        VpnStatus.addByteCountListener(byteCountListener)
        SoftEtherVpnService.addStateListener(softEtherStateListener)
        SoftEtherVpnService.addTrafficListener(softEtherTrafficListener)
        SstpVpnService.addTrafficListener(sstpTrafficListener)
    }

    // ------------------------------------------------------------- bind data

    fun bindData() {
        try {
            mVpnGateConnection = dataUtil.lastVPNConnection
            val base = appContext.getString(
                if (isFreeConnected) R.string.tap_to_disconnect
                else R.string.tap_to_connect_last,
                connectionName,
            )
            if (isFreeConnected) {
                update {
                    it.copy(
                        statusText = base,
                    )
                }
            } else if (mVpnGateConnection != null) {
                update {
                    it.copy(
                        statusText = base,
                    )
                }
            } else {
                update {
                    it.copy(
                        statusText = appContext.getString(R.string.no_last_vpn_server),
                    )
                }
            }
            refreshTrafficMonitor()
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    // ----------------------------------------------------------- OpenVPN

    private val stateListener = object : VpnStatus.StateListener {
        override fun setConnectedVPN(uuid: String) {}

        override fun updateState(
            state: String,
            logmessage: String,
            localizedResId: Int,
            status: ConnectionStatus,
            intent: Intent?,
        ) {
            handler.post {
                try {
                    if (!isSSTPConnected && !isSoftEtherConnected) {
                        update { it.copy(statusText = VpnStatus.getLastCleanLogMessage(appContext)) }
                    }
                    dataUtil.setBooleanSetting(DataUtil.USER_ALLOWED_VPN, true)
                    when (status) {
                        ConnectionStatus.LEVEL_CONNECTED -> {
                            isConnecting = false
                            isAuthFailed = false
                            update {
                                it.copy(
                                    connecting = false,
                                    showCheckIp = true,
                                    statusText = appContext.getString(
                                        R.string.connected_to, connectionName,
                                    ),
                                )
                            }
                            val isStartUpDetail =
                                dataUtil.getIntSetting(DataUtil.SETTING_STARTUP_SCREEN, 0) == 0
                            OpenVPNService.setNotificationActivityClass(
                                if (isStartUpDetail) vn.unlimit.vpngate.activities.DetailActivity::class.java
                                else vn.unlimit.vpngate.activities.MainActivity::class.java,
                            )
                        }

                        ConnectionStatus.LEVEL_WAITING_FOR_USER_INPUT ->
                            dataUtil.setBooleanSetting(DataUtil.USER_ALLOWED_VPN, false)

                        ConnectionStatus.LEVEL_NOTCONNECTED ->
                            if (!isConnecting && !isAuthFailed && !isSSTPConnected && !isSoftEtherConnected) {
                                update {
                                    it.copy(
                                        connecting = false,
                                        showCheckIp = false,
                                        statusText = appContext.getString(
                                            R.string.tap_to_connect_last, connectionName,
                                        ),
                                    )
                                }
                            }

                        ConnectionStatus.LEVEL_AUTH_FAILED -> {
                            isAuthFailed = true
                            isConnecting = false
                            update {
                                it.copy(
                                    connecting = false,
                                    showCheckIp = false,
                                    statusText = appContext.getString(R.string.vpn_auth_failure),
                                )
                            }
                        }

                        else -> update { it.copy(showCheckIp = false) }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Status update error", e)
                }
            }
        }
    }

    private val byteCountListener = object : VpnStatus.ByteCountListener {
        override fun updateByteCount(`in`: Long, out: Long, diffIn: Long, diffOut: Long) {
            lastOpenVpnInBytes = `in`
            lastOpenVpnOutBytes = out
            lastOpenVpnDiffInBytes = diffIn
            lastOpenVpnDiffOutBytes = diffOut
            handler.post {
                if (isFreeConnected && !isSoftEtherConnected && !isSSTPConnected) {
                    updateOpenVpnTrafficUi()
                }
            }
        }
    }

    private fun updateOpenVpnTrafficUi() {
        // Measured interval, not the nominal 2 s: a coalesced or late BYTECOUNT
        // tick would otherwise be reported at the wrong rate, and the integer
        // division of the old `diff / mBytecountInterval` threw away any sub-unit
        // precision (a 500 B burst in 2 s read as 250 B/s -> 2 kbit/s, not 2.0).
        val now = System.currentTimeMillis()
        val interval = if (lastByteCountAtMs > 0L) now - lastByteCountAtMs else
            OpenVPNManagement.mBytecountInterval * 1000L
        lastByteCountAtMs = now
        val inRate = TrafficStats.bytesPerSecond(lastOpenVpnDiffInBytes, interval)
        val outRate = TrafficStats.bytesPerSecond(lastOpenVpnDiffOutBytes, interval)
        // Record the newest session snapshot before reconciling lifetime totals.
        // Otherwise reconciliation sees a one-tick-old DailyTraffic value.
        val (todayDown, todayUp) = todayLabels(lastOpenVpnInBytes, lastOpenVpnOutBytes)
        val totals = lifetimeTotals()
        update {
            it.copy(
                todayDownload = todayDown,
                todayUpload = todayUp,
                downloadSession = OpenVPNService.humanReadableByteCount(lastOpenVpnInBytes, false, appContext.resources),
                downloadSpeed = OpenVPNService.humanReadableByteCount(inRate, true, appContext.resources),
                uploadSession = OpenVPNService.humanReadableByteCount(lastOpenVpnOutBytes, false, appContext.resources),
                uploadSpeed = OpenVPNService.humanReadableByteCount(outRate, true, appContext.resources),
                totalDownload = totals.getOrNull(0) ?: TrafficStats.zeroVolume(),
                totalUpload = totals.getOrNull(1) ?: TrafficStats.zeroVolume(),
            )
        }
    }

    // ------------------------------------------------------------ SoftEther

    private val softEtherStateListener = object : SoftEtherVpnService.StateListener {
        override fun onSoftEtherStateChanged(state: String, assignedIp: String) {
            handler.post {
                when (state) {
                    SoftEtherVpnService.STATE_CONNECTED -> {
                        isSoftEtherConnected = true
                        isConnecting = false
                        update {
                            it.copy(
                                connecting = false,
                                showCheckIp = true,
                                statusText = appContext.getString(
                                    R.string.tap_to_disconnect, connectionName,
                                ),
                            )
                        }
                        renderSoftEtherTraffic(SoftEtherVpnService.currentTrafficSnapshot)
                    }
                    SoftEtherVpnService.STATE_DISCONNECTED,
                    SoftEtherVpnService.STATE_ERROR,
                    -> {
                        isSoftEtherConnected = false
                        isConnecting = false
                        refreshTrafficMonitor()
                        if (!isAnyConnected) {
                            update {
                                it.copy(
                                    connecting = false,
                                    showCheckIp = false,
                                    statusText = appContext.getString(
                                        R.string.tap_to_connect_last, connectionName,
                                    ),
                                )
                            }
                        }
                    }
                    SoftEtherVpnService.STATE_CONNECTING -> {
                        isConnecting = true
                        update {
                            it.copy(
                                connecting = true,
                                statusText = appContext.getString(R.string.softether_connecting),
                            )
                        }
                    }
                    SoftEtherVpnService.STATE_TLS_HANDSHAKE -> {
                        isConnecting = true
                        update {
                            it.copy(
                                connecting = true,
                                statusText = appContext.getString(R.string.softether_tls_handshake),
                            )
                        }
                    }
                    SoftEtherVpnService.STATE_PROTOCOL_HANDSHAKE -> {
                        isConnecting = true
                        update {
                            it.copy(
                                connecting = true,
                                statusText = appContext.getString(R.string.softether_protocol_handshake),
                            )
                        }
                    }
                    SoftEtherVpnService.STATE_AUTHENTICATING -> {
                        isConnecting = true
                        update {
                            it.copy(
                                connecting = true,
                                statusText = appContext.getString(R.string.softether_authenticating),
                            )
                        }
                    }
                    SoftEtherVpnService.STATE_SESSION_SETUP -> {
                        isConnecting = true
                        update {
                            it.copy(
                                connecting = true,
                                statusText = appContext.getString(R.string.softether_session_setup),
                            )
                        }
                    }
                    SoftEtherVpnService.STATE_DISCONNECTING -> {
                        isConnecting = false
                        update {
                            it.copy(
                                connecting = false,
                                statusText = appContext.getString(R.string.softether_disconnecting),
                            )
                        }
                    }
                }
            }
        }
    }

    private val softEtherTrafficListener = object : SoftEtherVpnService.TrafficListener {
        override fun onSoftEtherTrafficUpdated(snapshot: SoftEtherTrafficSnapshot) {
            if (!isSoftEtherConnected) return
            handler.post { renderSoftEtherTraffic(snapshot) }
        }
    }

    private fun renderSoftEtherTraffic(snapshot: SoftEtherTrafficSnapshot) {
        val today = todayLabels(snapshot.inBytes, snapshot.outBytes, "softether")
        val totals = lifetimeTotals()
        update {
            it.copy(
                downloadSession = OpenVPNService.humanReadableByteCount(snapshot.inBytes, false, appContext.resources),
                downloadSpeed = OpenVPNService.humanReadableByteCount(snapshot.inBytesPerSecond(), true, appContext.resources),
                uploadSession = OpenVPNService.humanReadableByteCount(snapshot.outBytes, false, appContext.resources),
                uploadSpeed = OpenVPNService.humanReadableByteCount(snapshot.outBytesPerSecond(), true, appContext.resources),
                totalDownload = totals.getOrNull(0) ?: TrafficStats.zeroVolume(),
                totalUpload = totals.getOrNull(1) ?: TrafficStats.zeroVolume(),
                todayDownload = today.first,
                todayUpload = today.second,
            )
        }
    }

    // ----------------------------------------------------------------- SSTP

    private val sstpTrafficListener = object : SstpVpnService.TrafficListener {
        override fun onSstpTrafficUpdated(snapshot: SstpTrafficSnapshot) {
            if (!isSSTPConnected) return
            handler.post { renderSstpTraffic(snapshot) }
        }
    }

    private fun renderSstpTraffic(snapshot: SstpTrafficSnapshot) {
        val today = todayLabels(snapshot.inBytes, snapshot.outBytes, "sstp")
        val totals = lifetimeTotals()
        update {
            it.copy(
                downloadSession = OpenVPNService.humanReadableByteCount(snapshot.inBytes, false, appContext.resources),
                downloadSpeed = OpenVPNService.humanReadableByteCount(snapshot.inBytesPerSecond(), true, appContext.resources),
                uploadSession = OpenVPNService.humanReadableByteCount(snapshot.outBytes, false, appContext.resources),
                uploadSpeed = OpenVPNService.humanReadableByteCount(snapshot.outBytesPerSecond(), true, appContext.resources),
                totalDownload = totals.getOrNull(0) ?: TrafficStats.zeroVolume(),
                totalUpload = totals.getOrNull(1) ?: TrafficStats.zeroVolume(),
                todayDownload = today.first,
                todayUpload = today.second,
            )
        }
    }

    /** Daily traffic is accumulated from per-protocol snapshot deltas. */
    /**
     * BLOCK v1.0.82: the protocol of the live tunnel, for the report card. Falls
     * back to OpenVPN because that is the only stack that connects without an
     * explicit flag here (its state listener has no dedicated boolean).
     */
    fun currentProtocolLabel(): String = when {
        isSoftEtherConnected -> "SoftEther"
        isSSTPConnected -> "SSTP"
        else -> "OpenVPN"
    }

    private fun todayLabels(sessionIn: Long, sessionOut: Long, source: String = "openvpn"): Pair<String, String> {
        val (inToday, outToday) = DailyTraffic.record(sessionIn, sessionOut, source)
        return OpenVPNService.humanReadableByteCount(inToday, false, appContext.resources) to
            OpenVPNService.humanReadableByteCount(outToday, false, appContext.resources)
    }

    /**
     * Formatted lifetime totals, re-reading them from disk only when the
     * in-memory counters are still zero.
     *
     * [TotalTraffic.getTotalTraffic] reads SharedPreferences whenever the
     * static totals are 0, so calling it on every 1 s traffic tick meant a disk
     * read per tick for a user whose totals are legitimately 0. Caching the
     * result keeps the tick path free of I/O; the cache is dropped whenever the
     * totals actually change (i.e. on a "clear statistics" or a real update).
     */
    private fun lifetimeTotals(): List<String> {
        // Each tunnel implementation persists its own lifetime counters. The
        // old report displayed only TotalTraffic (OpenVPN), which made the
        // lifetime total smaller than a SoftEther/SSTP session.
        TotalTraffic.getTotalTraffic(appContext)
        // SoftEther and SSTP share a dedicated non-OpenVPN preferences bucket.
        // It is intentionally separate from OpenVPN's default preferences,
        // otherwise both backends read/write the same keys and lifetime totals
        // either overwrite or double-count one another.
        val nonOpenVpn = SoftEtherVpnService.getPersistedTraffic(appContext)

        // Older builds could lose the live OpenVPN lifetime increment on process
        // death while DailyTraffic had already persisted it. Recover that known
        // current-day minimum instead of continuing to show All time below Today.
        val today = DailyTraffic.peek()
        TotalTraffic.ensureAtLeast(
            appContext,
            (today.first - nonOpenVpn.first).coerceAtLeast(0L),
            (today.second - nonOpenVpn.second).coerceAtLeast(0L),
        )

        if (cachedLifetimeTotals == null ||
            TotalTraffic.inTotal != cachedInTotal ||
            TotalTraffic.outTotal != cachedOutTotal ||
            nonOpenVpn != cachedSoftEtherTotals
        ) {
            val download = TrafficStats.sumNonNegative(TotalTraffic.inTotal, nonOpenVpn.first)
            val upload = TrafficStats.sumNonNegative(TotalTraffic.outTotal, nonOpenVpn.second)
            cachedLifetimeTotals = listOf(
                OpenVPNService.humanReadableByteCount(download, false, appContext.resources),
                OpenVPNService.humanReadableByteCount(upload, false, appContext.resources),
            )
            cachedInTotal = TotalTraffic.inTotal
            cachedOutTotal = TotalTraffic.outTotal
            cachedSoftEtherTotals = nonOpenVpn
            cachedSstpTotals = nonOpenVpn
        }
        return cachedLifetimeTotals!!
    }

    private fun refreshTrafficMonitor() {
        val lastConnectMethod = dataUtil.getStringSetting(DataUtil.LAST_CONNECT_METHOD, "openvpn")
        when {
            isSoftEtherConnected ->
                renderSoftEtherTraffic(SoftEtherVpnService.currentTrafficSnapshot)
            isSSTPConnected ->
                renderSstpTraffic(SstpVpnService.currentTrafficSnapshot)
            checkStatus() -> updateOpenVpnTrafficUi()
            lastConnectMethod == "softether" &&
                    SoftEtherVpnService.lastTrafficSnapshot != SoftEtherTrafficSnapshot.EMPTY ->
                renderSoftEtherTraffic(SoftEtherVpnService.lastTrafficSnapshot)
            lastConnectMethod == "sstp" &&
                    SstpVpnService.lastTrafficSnapshot != SstpTrafficSnapshot.EMPTY ->
                renderSstpTraffic(SstpVpnService.lastTrafficSnapshot)
            else -> resetTrafficUi()
        }
    }

    private fun resetTrafficUi() {
        // Session counters and speeds are per-connection, so zeroing them is
        // correct. The *totals* are lifetime figures persisted across
        // disconnects and must survive a disconnect — re-read them instead of
        // resetting, otherwise pulling the tunnel down wipes the user's stats.
        val totals = lifetimeTotals()
        update {
            it.copy(
                downloadSession = TrafficStats.zeroVolume(),
                downloadSpeed = TrafficStats.zeroSpeed(),
                uploadSession = TrafficStats.zeroVolume(),
                uploadSpeed = TrafficStats.zeroSpeed(),
                totalDownload = totals.getOrNull(0) ?: TrafficStats.zeroVolume(),
                totalUpload = totals.getOrNull(1) ?: TrafficStats.zeroVolume(),
                // Today's counters survive a disconnect; only the session ones reset.
                todayDownload = DailyTraffic.peek().let {
                    OpenVPNService.humanReadableByteCount(it.first, false, appContext.resources)
                },
                todayUpload = DailyTraffic.peek().let {
                    OpenVPNService.humanReadableByteCount(it.second, false, appContext.resources)
                },
            )
        }
    }

    private fun initSSTP() {
        prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(appContext)
        prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            handler.post {
                if (OscPrefKey.ROOT_STATE.toString() == key) {
                    val newState = prefs.getBoolean(OscPrefKey.ROOT_STATE.toString(), false)
                    if (!newState) {
                        update {
                            it.copy(
                                statusText = appContext.getString(
                                    if (isSSTPConnectOrDisconnecting) R.string.sstp_disconnected
                                    else R.string.sstp_disconnected_by_error,
                                ),
                            )
                        }
                        isSSTPConnected = false
                        update { it.copy(showCheckIp = false) }
                        bindData()
                        refreshTrafficMonitor()
                    }
                    isSSTPConnectOrDisconnecting = false
                }
                if (OscPrefKey.HOME_CONNECTED_IP.toString() == key) {
                    val connectedIp = prefs.getString(OscPrefKey.HOME_CONNECTED_IP.toString(), "")
                    if ("" != connectedIp) {
                        update {
                            it.copy(
                                statusText = appContext.getString(R.string.sstp_connected, connectedIp),
                                connecting = false,
                                showCheckIp = true,
                            )
                        }
                        isSSTPConnected = true
                        renderSstpTraffic(SstpVpnService.currentTrafficSnapshot)
                    }
                }
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(prefsListener)

        isSSTPConnected = prefs.getBoolean(OscPrefKey.ROOT_STATE.toString(), false)
        if (isSSTPConnected) {
            val connectedIp = prefs.getString(OscPrefKey.HOME_CONNECTED_IP.toString(), "")
            if (connectedIp!!.isNotEmpty()) {
                update {
                    it.copy(
                        statusText = appContext.getString(R.string.sstp_connected, connectedIp),
                        connecting = false,
                        showCheckIp = true,
                    )
                }
                refreshTrafficMonitor()
            }
        }
    }

    // -------------------------------------------------------------- actions

    // BLOCK v1.0.82: the Status power button was removed on operator request.
    // Connecting is Auto Mode's job (the hero button on its own tab); the Status
    // screen is a REPORT now, so its click handler went with the button.


    fun clearStatistics() {
        // OpenVPN and the combined SoftEther/SSTP backend persist in separate
        // preference stores. Clear both stores so no backend can restore stale
        // lifetime values on the next status refresh.
        TotalTraffic.clearTotal(appContext)
        SoftEtherVpnService.clearPersistedTraffic(appContext)
        SstpVpnService.clearPersistedTraffic(appContext)
        cachedLifetimeTotals = null
        cachedInTotal = -1L
        cachedOutTotal = -1L
        cachedSoftEtherTotals = null
        cachedSstpTotals = null
        DailyTraffic.clear()
        Toast.makeText(appContext, "Statistics clear completed", Toast.LENGTH_SHORT).show()
        update {
            it.copy(
                totalUpload = TrafficStats.zeroVolume(),
                totalDownload = TrafficStats.zeroVolume(),
            )
        }
    }

    fun openExcludeApps(onOpen: () -> Unit) {
        onOpen()
    }

    fun prepareVpn() {
        if (loadVpnProfile()) {
            startVpn()
        } else {
            Toast.makeText(appContext, appContext.getString(R.string.error_load_profile), Toast.LENGTH_SHORT).show()
        }
    }

    private fun requestNotificationPermission(activity: android.app.Activity?) {
        (activity as? androidx.appcompat.app.AppCompatActivity)?.let {
            NotificationUtil(it).requestPermission()
        }
    }

    private fun startVpn(activity: android.app.Activity? = null) {
        requestNotificationPermission(activity)
        val intent = VpnService.prepare(appContext)
        if (intent != null) {
            VpnStatus.updateStateString(
                "USER_VPN_PERMISSION", "", de.blinkt.openvpn.R.string.state_user_vpn_permission,
                ConnectionStatus.LEVEL_WAITING_FOR_USER_INPUT,
            )
            try {
                onVpnPermissionResult = { granted ->
                    if (granted) {
                        vpnProfile?.let { profile ->
                            VPNLaunchHelper.startOpenVpn(profile, appContext, null, true)
                        }
                    }
                }
                // The screen launches the system dialog and calls
                // vpnPermissionResult() with the outcome.
                notifyPermissionRequest?.invoke(intent)
            } catch (ane: ActivityNotFoundException) {
                VpnStatus.logError(de.blinkt.openvpn.R.string.no_vpn_support_image)
            }
        } else {
            VPNLaunchHelper.startOpenVpn(vpnProfile, appContext, null, true)
        }
    }

    /** Set by the screen: called when the OS VPN permission dialog is needed. */
    var notifyPermissionRequest: ((Intent) -> Unit)? = null

    fun vpnPermissionResult(granted: Boolean) {
        val callback = onVpnPermissionResult
        onVpnPermissionResult = null
        if (granted) {
            callback?.invoke(true)
            dataUtil.setBooleanSetting(DataUtil.USER_ALLOWED_VPN, true)
        } else {
            dataUtil.setBooleanSetting(DataUtil.USER_ALLOWED_VPN, false)
        }
    }

    private fun stopVpn() {
        ProfileManager.setConntectedVpnProfileDisconnected(appContext)
        if (mVPNService != null) {
            try {
                mVPNService!!.stopVPN(false)
            } catch (e: RemoteException) {
                e.printStackTrace()
            }
        }
        if (isSoftEtherConnected) {
            val intent = Intent(appContext, SoftEtherVpnService::class.java)
            intent.action = SoftEtherVpnService.ACTION_DISCONNECT
            appContext.startService(intent)
        }
    }

    private fun checkStatus(): Boolean {
        return try {
            VpnStatus.isVPNActive()
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    // ------------------------------------------------------------- SoftEther

    fun softEtherPermissionGranted() {
        handler.postDelayed({ startSoftEtherConnection() }, 500)
    }

    private fun startSoftEtherConnection(useTcp: Boolean = true, activity: android.app.Activity? = null) {
        requestNotificationPermission(activity)
        if (mVpnGateConnection == null) {
            Toast.makeText(appContext, R.string.error_load_profile, Toast.LENGTH_SHORT).show()
            return
        }
        val vpnIntent = VpnService.prepare(appContext)
        if (vpnIntent != null) {
            try {
                onSoftEtherPermissionResult = { granted ->
                    if (granted) {
                        handler.postDelayed({ startSoftEtherConnection(useTcp) }, 500)
                    } else {
                        Toast.makeText(appContext, R.string.error_unknown, Toast.LENGTH_SHORT).show()
                    }
                }
                notifyPermissionRequest?.invoke(vpnIntent)
            } catch (e: ActivityNotFoundException) {
                Log.e(TAG, "OS does not support VPN", e)
            }
            return
        }

        val serverName = mVpnGateConnection!!.getName(!useTcp, true)
        val useDomainToConnect = dataUtil.getBooleanSetting(DataUtil.USE_DOMAIN_TO_CONNECT, false)
        val serverHost = if (useDomainToConnect && mVpnGateConnection!!.calculateHostName.isNotEmpty()) {
            mVpnGateConnection!!.calculateHostName
        } else {
            mVpnGateConnection!!.ip?.takeIf { it.isNotBlank() }
                ?: mVpnGateConnection!!.calculateHostName.ifEmpty { return }
        }
        val isUdpOnly = mVpnGateConnection!!.isUdpOnly
        // serverPort is the server's TCP listener port for EVERY transport
        // (the native stack uses it only for the TCP connect and the login
        // PACK). SoftEther UDP accelerates over that same TCP control channel
        // and learns the UDP endpoint from the server's Welcome PACK or the
        // NAT-T rendezvous, so a UDP port must never be passed here.
        // 0 = no TCP listener published (UDP-only server).
        val serverPort = mVpnGateConnection!!.seTcpPort
        val config = vn.unlimit.softether.model.ConnectionConfig(
            serverHost = serverHost,
            serverPort = serverPort,
            username = "vpn",
            password = "vpn",
            virtualHub = "vpngate",
            sessionName = serverName,
            localAddress = "10.21.0.2",
            prefixLength = 19,
            dnsServer = resolvePrimaryDns(),
            secondaryDnsServer = resolveSecondaryDns(),
            routes = listOf(vn.unlimit.softether.model.Route("0.0.0.0", 0)),
            mtu = dataUtil.getSoftEtherMtu(),
            useTcp = useTcp,
            useUdp = !useTcp,
            udpPort = mVpnGateConnection!!.seUdpPort,
            udpOnly = isUdpOnly,
            connectTimeoutMs = dataUtil.getSoftEtherConnectTimeoutSec() * 1000,
            keepAliveIntervalMs = dataUtil.getSoftEtherKeepAliveIntervalSec() * 1000,
            clientProductName = "VPN Gate Connector Pro",
            clientVersion = BuildConfig.VERSION_NAME,
            clientBuild = BuildConfig.VERSION_CODE,
            maxConnections = dataUtil.getSoftEtherMaxConnections(),
            fullDuplex = dataUtil.getSoftEtherFullDuplexOverride(),
            excludedApps = (App.instance?.excludedAppDao?.getAllExcludedApps() ?: emptyList())
                .map { it.packageName },
            splitRoutingEnabled = vn.unlimit.vpngate.utils.SplitRoutingSettings.enabled(dataUtil),
            bypassRoutes = vn.unlimit.vpngate.utils.SplitRoutingSettings.softEtherBypassRoutes(dataUtil, appContext),
            udpAccelerationPolicy = dataUtil.getSoftEtherUdpAccelerationPolicy(),
            useCompression = dataUtil.getSoftEtherUseCompression(),
            disableNatTraversal = dataUtil.getSoftEtherDisableNatTraversal(),
            noRoutingTracking = dataUtil.getSoftEtherNoRoutingTracking(),
            randomMacPerConnect = dataUtil.getSoftEtherRandomMacPerConnect(),
            additionalConnectionIntervalSec = dataUtil.getSoftEtherAdditionalConnectionIntervalSec(),
            checkServerCert = dataUtil.getSoftEtherCheckServerCert(),
        )
        val isStartUpDetail = dataUtil.getIntSetting(DataUtil.SETTING_STARTUP_SCREEN, 0) == 0
        SoftEtherVpnService.notificationTargetActivity =
            if (isStartUpDetail) vn.unlimit.vpngate.activities.DetailActivity::class.java
            else vn.unlimit.vpngate.activities.MainActivity::class.java
        val intent = Intent(appContext, SoftEtherVpnService::class.java).apply {
            action = SoftEtherVpnService.ACTION_CONNECT
            putExtra(SoftEtherVpnService.EXTRA_CONFIG, config)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            appContext.startForegroundService(intent)
        } else {
            appContext.startService(intent)
        }
        dataUtil.setBooleanSetting(DataUtil.LAST_CONNECT_USE_UDP, !useTcp)
        dataUtil.setBooleanSetting(DataUtil.LAST_CONNECT_SOFTETHER_USE_UDP, !useTcp)
        dataUtil.setStringSetting(DataUtil.LAST_CONNECT_METHOD, "softether")
    }

    var onSoftEtherPermissionResult: ((Boolean) -> Unit)? = null

    // --------------------------------------------------------------- SSTP

    fun sstpPermissionResult(granted: Boolean) {
        handleActivityResult(START_VPN_SSTP, if (granted) Activity.RESULT_OK else Activity.RESULT_CANCELED)
    }

    private fun handleActivityResult(requestCode: Int, resultCode: Int) {
        try {
            if (resultCode == Activity.RESULT_OK) {
                if (requestCode == START_VPN_SSTP) {
                    connectSSTPVPN()
                }
                dataUtil.setBooleanSetting(DataUtil.USER_ALLOWED_VPN, true)
            } else {
                dataUtil.setBooleanSetting(DataUtil.USER_ALLOWED_VPN, false)
            }
        } catch (e: Exception) {
            Log.e(TAG, "handleActivityResult error", e)
        }
    }

    private fun startSSTPVPN() {
        requestNotificationPermission(null)
        if (checkStatus()) {
            stopVpn()
        }
        val intent = VpnService.prepare(appContext)
        if (intent != null) {
            try {
                onSstpPermissionRequest?.invoke(intent)
            } catch (_: ActivityNotFoundException) {
                Log.e(TAG, "OS does not support VPN")
            }
        } else {
            handleActivityResult(START_VPN_SSTP, Activity.RESULT_OK)
        }
    }

    var onSstpPermissionRequest: ((Intent) -> Unit)? = null

    private fun connectSSTPVPN() {
        if (mVpnGateConnection == null) return
        val excludedApps = instance?.excludedAppDao?.getAllExcludedApps() ?: emptyList()
        val excludedPackageNames = excludedApps.map { it.packageName }.toSet()
        val useDomain = dataUtil.getBooleanSetting(DataUtil.USE_DOMAIN_TO_CONNECT, false)
        val sstpHost = mVpnGateConnection!!.calculateHostName
        prefs.edit {
            putString(OscPrefKey.HOME_HOSTNAME.toString(), sstpHost)
            putString(
                OscPrefKey.HOME_HOSTNAME_IP.toString(),
                if (useDomain && sstpHost.isNotEmpty()) "" else mVpnGateConnection!!.ip.orEmpty(),
            )
            putString(
                OscPrefKey.HOME_COUNTRY.toString(),
                mVpnGateConnection!!.countryShort?.uppercase() ?: "",
            )
            putString(OscPrefKey.HOME_SERVER_NAME.toString(), mVpnGateConnection!!.getName(false))
            putString(OscPrefKey.HOME_USERNAME.toString(), "vpn")
            putString(OscPrefKey.HOME_PASSWORD.toString(), "vpn")
            putString(OscPrefKey.SSL_PORT.toString(), mVpnGateConnection!!.sstpConnectPort.toString())
            putStringSet(OscPrefKey.ROUTE_EXCLUDED_APPS.toString(), excludedPackageNames)
            if (prefs.getString(OscPrefKey.HOME_ULA_V6.toString(), "").isNullOrEmpty()) {
                putString(
                    OscPrefKey.HOME_ULA_V6.toString(),
                    vn.unlimit.vpngate.utils.Ipv6Ula.getOrDerive(appContext),
                )
            }
        }
        update {
            it.copy(
                connecting = true,
                statusText = appContext.getString(R.string.sstp_connecting),
            )
        }
        startVpnSSTPService(ACTION_VPN_CONNECT)
    }

    private fun handleSSTPBtn() {
        isSSTPConnectOrDisconnecting = true
        val sstpHostName = prefs.getString(OscPrefKey.HOME_HOSTNAME.toString(), "")
        if (isSSTPConnected && sstpHostName != mVpnGateConnection!!.calculateHostName) {
            startVpnSSTPService(ACTION_VPN_DISCONNECT)
            handler.postDelayed({ connectSSTPVPN() }, 100)
        } else if (!isSSTPConnected) {
            dataUtil.lastVPNConnection = mVpnGateConnection
            startSSTPVPN()
        } else {
            startVpnSSTPService(ACTION_VPN_DISCONNECT)
            update {
                it.copy(
                    connecting = false,
                    statusText = appContext.getString(R.string.sstp_disconnecting),
                )
            }
        }
    }

    private fun startVpnSSTPService(action: String) {
        if (action == ACTION_VPN_CONNECT) {
            val isStartUpDetail = dataUtil.getIntSetting(DataUtil.SETTING_STARTUP_SCREEN, 0) == 0
            val targetClass = if (isStartUpDetail) {
                vn.unlimit.vpngate.activities.DetailActivity::class.java
            } else {
                vn.unlimit.vpngate.activities.MainActivity::class.java
            }
            SstpVpnService.notificationTargetActivity = targetClass
            SstpVpnService.mDisplaySpeed =
                dataUtil.getBooleanSetting(DataUtil.SETTING_NOTIFY_SPEED, DataUtil.DEFAULT_NOTIFY_SPEED)
        }
        val intent = Intent(appContext, SstpVpnService::class.java).setAction(action)
        if (action == ACTION_VPN_CONNECT && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            appContext.startForegroundService(intent)
        } else {
            appContext.startService(intent)
        }
    }

    // --------------------------------------------------------------- DNS

    private fun resolvePrimaryDns(): String {
        // v1.0.54 (§1.6.47) PART 2.2: Block-Ads DNS branch removed with the
        // setting. Custom DNS is the only override; the fallback is unchanged.
        return when {
            dataUtil.getBooleanSetting(DataUtil.USE_CUSTOM_DNS, false) ->
                dataUtil.getStringSetting(DataUtil.CUSTOM_DNS_IP_1, "9.9.9.9") ?: "9.9.9.9"
            else -> "9.9.9.9"
        }
    }

    private fun resolveSecondaryDns(): String {
        return when {
            dataUtil.getBooleanSetting(DataUtil.USE_CUSTOM_DNS, false) ->
                dataUtil.getStringSetting(DataUtil.CUSTOM_DNS_IP_2, "149.112.112.112")
                    ?.takeIf { it.isNotEmpty() } ?: "149.112.112.112"
            else -> "149.112.112.112"
        }
    }

    // ---------------------------------------------------------- OpenVPN

    private fun loadVpnProfile(): Boolean {
        try {
            val useUdp = dataUtil.getBooleanSetting(DataUtil.LAST_CONNECT_USE_UDP, false)
            dataUtil.setBooleanSetting(DataUtil.LAST_CONNECT_USE_UDP, useUdp)
            val connection = mVpnGateConnection ?: run {
                Log.w(TAG, "loadVpnProfile: no server selected")
                return false
            }
            val data = connection.getOpenVpnConfigDataString(useUdp)
            if (data.isNullOrEmpty()) {
                // A stored server may carry an OpenVPN port but no profile.
                // Report an unloadable profile instead of throwing.
                Log.w(TAG, "loadVpnProfile: no OpenVPN config stored for ${connection.hostName}")
                return false
            }
            val cp = ConfigParser()
            val isr = InputStreamReader(ByteArrayInputStream(data.toByteArray()))
            cp.parseConfig(isr)
            vpnProfile = cp.convertProfile()
            if (vpnProfile!!.mServerIdentityWarning) {
                Log.w(TAG, "SEC-F5: OpenVPN profile has no server identity verification")
            }
            val loadedProfile = vpnProfile!!
            loadedProfile.mName = connection.getName(useUdp)
            loadedProfile.mCompatMode = App.VPN_PROFILE_COMPAT_MODE_24X
            vn.unlimit.vpngate.utils.SplitRoutingSettings.applyOpenVpn(dataUtil, appContext)
            excludeAppsManager.configureSplitTunneling(loadedProfile)
            loadedProfile.mOverrideDNS = true
            loadedProfile.mDNS1 = resolvePrimaryDns()
            loadedProfile.mDNS2 = resolveSecondaryDns()
            vn.unlimit.vpngate.utils.OpenVpnSettings.applyToProfile(dataUtil, loadedProfile, useUdp)
            ProfileManager.setTemporaryProfile(appContext, loadedProfile)
        } catch (e: IOException) {
            e.printStackTrace()
            return false
        } catch (e: ConfigParser.ConfigParseError) {
            e.printStackTrace()
            return false
        } catch (e: Exception) {
            e.printStackTrace()
            return false
        }
        return true
    }

    val lastConnection: VPNGateConnection?
        get() = mVpnGateConnection
}
