package vn.unlimit.vpngate.ui.screens.status

import android.content.Context
import vn.unlimit.vpngate.App
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * BLOCK v1.0.82 — "today's traffic" for the Status report.
 *
 * The screen already shows the SESSION totals (this tunnel) and the ALL-TIME
 * totals (persisted by [TotalTraffic]). Neither answers the question a user
 * actually asks — "how much did I move today?" — so this keeps one extra pair of
 * counters, reset when the calendar day changes.
 *
 * Written from the traffic snapshots the ViewModel already receives: the
 * caller passes the SESSION bytes, and this stores the largest value seen for
 * the day rather than summing deltas. That is deliberate — a listener can fire
 * twice with the same snapshot, and a re-connect restarts the session counter at
 * zero; max-per-session avoids both the double count and the negative delta.
 */
internal object DailyTraffic {

    private const val PREFS = "daily_traffic"
    private const val KEY_DAY = "day"
    private const val KEY_IN = "in"
    private const val KEY_OUT = "out"

    private fun prefs(): android.content.SharedPreferences? {
        val ctx: Context = App.instance ?: return null
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    }

    private fun today(): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    /**
     * Adds only the increase since the previous snapshot. Repeated snapshots
     * add zero; a counter reset on reconnect starts a new session contribution.
     */
    @Synchronized
    fun record(sessionIn: Long, sessionOut: Long, source: String = "default"): Pair<Long, Long> {
        val currentIn = sessionIn.coerceAtLeast(0L)
        val currentOut = sessionOut.coerceAtLeast(0L)
        val p = prefs() ?: return currentIn to currentOut
        val day = today()
        val sameDay = p.getString(KEY_DAY, null) == day
        val lastInKey = "last_${source}_in"
        val lastOutKey = "last_${source}_out"
        val previousIn = if (sameDay) p.getLong(lastInKey, 0L) else 0L
        val previousOut = if (sameDay) p.getLong(lastOutKey, 0L) else 0L
        val deltaIn = if (currentIn >= previousIn) currentIn - previousIn else currentIn
        val deltaOut = if (currentOut >= previousOut) currentOut - previousOut else currentOut
        val inToday = safeAdd(if (sameDay) p.getLong(KEY_IN, 0L) else 0L, deltaIn)
        val outToday = safeAdd(if (sameDay) p.getLong(KEY_OUT, 0L) else 0L, deltaOut)
        p.edit()
            .putString(KEY_DAY, day)
            .putLong(KEY_IN, inToday)
            .putLong(KEY_OUT, outToday)
            .putLong(lastInKey, currentIn)
            .putLong(lastOutKey, currentOut)
            .apply()
        return inToday to outToday
    }

    private fun safeAdd(a: Long, b: Long): Long {
        val left = a.coerceAtLeast(0L)
        val right = b.coerceAtLeast(0L)
        return if (Long.MAX_VALUE - left < right) Long.MAX_VALUE else left + right
    }

    /** Today's totals without recording anything (for the first paint). */
    fun peek(): Pair<Long, Long> {
        val p = prefs() ?: return 0L to 0L
        if (p.getString(KEY_DAY, null) != today()) return 0L to 0L
        return p.getLong(KEY_IN, 0L) to p.getLong(KEY_OUT, 0L)
    }

    fun clear() {
        prefs()?.edit()
            ?.putLong(KEY_IN, 0L)
            ?.putLong(KEY_OUT, 0L)
            ?.remove("last_openvpn_in")
            ?.remove("last_openvpn_out")
            ?.remove("last_softether_in")
            ?.remove("last_softether_out")
            ?.remove("last_sstp_in")
            ?.remove("last_sstp_out")
            ?.remove("last_default_in")
            ?.remove("last_default_out")
            ?.apply()
    }
}
