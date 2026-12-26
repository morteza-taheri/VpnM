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
 * The approved rule is **one tenth** of the configured ceiling for user-supplied
 * servers (manual form + CSV import). The remaining 90% belongs to the network feed. An import that would cross that line is rejected
 * with a warning by [ManualImportStore].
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

    /** One tenth of the ceiling is the combined manual/import quota. */
    fun manualQuota(): Int = manualServerQuota(current())
}
