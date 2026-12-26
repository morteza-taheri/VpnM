package vn.unlimit.softether.controller

import android.app.ActivityManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import vn.unlimit.softether.model.ConnectionConfig

/**
 * Phase 17: device-tier selector that decides half vs full-duplex at connect time.
 *
 * Full-duplex (half_connection=0) makes every SoftEther connection BOTH, giving
 * up to 4 independent receive windows and letting each direction borrow any link.
 * It costs extra CPU/SSL/RX overhead per concurrent TLS session, which low-tier
 * devices (few cores, little RAM, weak/volatile link) waste because all TX is
 * serialized behind a single write_mutex anyway. So low-tier devices keep the
 * cheaper half-duplex directional C2S/S2C split (or fewer connections).
 */
object DuplexModeSelector {
    private const val TAG = "DuplexModeSelector"

    /**
     * Only severely constrained hardware falls back to Half-Duplex automatically.
     * Modern phones (Wi-Fi or cellular) default to Full-Duplex to match Windows desktop throughput.
     */
    private const val MIN_CORES_FULL = 2
    private const val MIN_RAM_GB_FULL = 2

    /**
     * Resolve the duplex mode.
     *
     * Precedence:
     *  1. Explicit manual override in [ConnectionConfig.fullDuplex].
     *  2. Hardware floor: devices with >= 2 CPU cores and >= 2 GB RAM use Full-Duplex
     *     regardless of carrier-reported uplink bandwidth estimates.
     *
     * @return true = full-duplex (all BOTH), false = half-duplex (directional split).
     */
    fun resolve(context: Context, config: ConnectionConfig): Boolean {
        config.fullDuplex?.let { override ->
            Log.d(TAG, "Duplex override=$override (manual)")
            return override
        }

        val cores = Runtime.getRuntime().availableProcessors()
        val totalMemGB = totalMemGb(context)
        val fullDuplex = cores >= MIN_CORES_FULL && totalMemGB >= MIN_RAM_GB_FULL

        Log.d(
            TAG,
            "Duplex auto-full: cores=$cores totalMemGB=$totalMemGB => fullDuplex=$fullDuplex"
        )
        return fullDuplex
    }

    private fun totalMemGb(context: Context): Int {
        return runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val memInfo = ActivityManager.MemoryInfo()
            am.getMemoryInfo(memInfo)
            (memInfo.totalMem / (1024L * 1024L * 1024L)).toInt()
        }.getOrDefault(0)
    }
}
