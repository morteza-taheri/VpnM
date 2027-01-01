package vn.unlimit.vpngate.repository

import vn.unlimit.vpngate.App

/**
 * BLOCK v1.0.86 — the operator-configurable server-list ceiling.
 *
 * `capRetainedServers` is a pure function used from three places, and
 * `ManualServerAdmission` is built once as a process-wide singleton. Neither
 * can hold a Context, so the configured capacity is resolved through this
 * seam: production reads the SharedPreferences setting, tests override
 * [resolver] with a fixed number.
 *
 * The quota rule the operator asked for: manual form + CSV import may use at most
 * **one tenth** of the configured ceiling. The remaining capacity is available
 * to the network feed. An import that would cross the quota is rejected with a
 * warning by [ManualImportStore].
 */
object ServerListCap {

    const val MIN: Int = 10
    const val MAX: Int = 2000
    // Keep the initial retained list manageable while allowing expansion
    // when the user needs more candidates. Configurable within [MIN, MAX].
    const val DEFAULT: Int = 500

    /** Injected by tests; production falls through to the app's DataUtil. */
    @Volatile
    var resolver: (() -> Int)? = null

    fun current(): Int {
        val injected = resolver?.invoke()
        if (injected != null) return injected.coerceIn(MIN, MAX)
        return App.instance?.dataUtil?.getServerListCap() ?: DEFAULT
    }

    /** Ten percent of the ceiling (rounded upward) is the manual/import quota. */
    fun manualQuota(): Int = manualServerQuota(current())
}
