package vn.unlimit.vpngate.utils

import android.content.SharedPreferences
import vn.unlimit.vpngate.history.NetworkType
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * v1.0.46 (§1.6.39) — T-NEW-70..72: the Auto Mode timeout range.
 * the fresh-install default is 8 s; the supported range is 5..30 (the ceiling was 60).
 *
 * The clamp lives in **both** the reader and the writer. Clamping on read is
 * what makes the change safe for an existing install: a value of 5, 6 or 7
 * written by an older build reads back as 8 without a migration, and a stored
 * 31..60 reads back as 30.
 *
 * Uses [DataUtil]'s `internal constructor(sharedPreferences)` seam, so no
 * Android runtime is needed.
 */
class DataUtilTimeoutRangeTest {

    private fun dataUtil() = DataUtil(TimeoutFakeSharedPreferences())

    // ── T-NEW-70: the default is 8 seconds ─────────────────────────────────

    @Test
    fun `T-NEW-70 the default timeout with no stored value is 8 seconds`() {
        assertEquals(
            "the fresh-install default is 8 s",
            8,
            dataUtil().getAutoModeTimeoutSeconds(),
        )
    }

    @Test
    fun `T-NEW-70b the default equals the controller fallback`() {
        // The two numbers used to be able to drift apart silently (25 / 12 / 5
        // before v1.0.31). Pinning them against each other here means a future
        // change to either one fails this file as well as the controller test.
        assertEquals(
            "the Settings default must equal AutoModeController.DEFAULT_ATTEMPT_TIMEOUT_MS",
            vn.unlimit.vpngate.automode.AutoModeController.DEFAULT_ATTEMPT_TIMEOUT_MS,
            dataUtil().getAutoModeTimeoutSeconds() * 1_000L,
        )
    }

    // ── T-NEW-71: the floor is 5 ──────────────────────────────────────────

    @Test
    fun `T-NEW-71 setting 5 seconds is preserved`() {
        val dataUtil = dataUtil()

        dataUtil.setAutoModeTimeoutSeconds(5)

        assertEquals(
            "5 s is the new supported minimum",
            5,
            dataUtil.getAutoModeTimeoutSeconds(),
        )
    }

    @Test
    fun `T-NEW-71b a value below the new minimum reads back as 5`() {
        // Simulates an upgrade: the stored int is 7, written before this phase.
        val prefs = TimeoutFakeSharedPreferences()
        prefs.edit()
            .putInt(DataUtil.SETTING_AUTO_MODE_TIMEOUT_SECONDS, 4)
            .apply()

        assertEquals(
            "clamp-on-read keeps stored values inside the new supported range",
            5,
            DataUtil(prefs).getAutoModeTimeoutSeconds(),
        )
    }

    // ── T-NEW-72: the ceiling and the exact floor still hold ──────────────

    @Test
    fun `T-NEW-72 setting 100 seconds is clamped down to 30 and 8 is stored as 8`() {
        val dataUtil = dataUtil()

        dataUtil.setAutoModeTimeoutSeconds(100)
        assertEquals(
            "the v1.0.70 maximum is 30 s",
            30,
            dataUtil.getAutoModeTimeoutSeconds(),
        )

        dataUtil.setAutoModeTimeoutSeconds(5)
        assertEquals(
            "5 s is inside the range and must be stored verbatim",
            5,
            dataUtil.getAutoModeTimeoutSeconds(),
        )
    }

    @Test
    fun `T-NEW-72b in-range values pass through untouched`() {
        val dataUtil = dataUtil()
        for (seconds in listOf(5, 6, 8, 9, 12, 29, 30)) {
            dataUtil.setAutoModeTimeoutSeconds(seconds)
            assertEquals("$seconds s is in range and must round-trip", seconds, dataUtil.getAutoModeTimeoutSeconds())
        }
    }

    @Test
    fun `T-NEW-72c a legacy value above the new ceiling reads back as 30`() {
        // An install that stored 60 under the old 8..60 range must not keep a
        // value the Settings picker can no longer show.
        val prefs = TimeoutFakeSharedPreferences()
        prefs.edit().putInt(DataUtil.SETTING_AUTO_MODE_TIMEOUT_SECONDS, 60).apply()

        assertEquals(
            "clamp-on-read brings a legacy 60 s down to the approved 30 s ceiling",
            30,
            DataUtil(prefs).getAutoModeTimeoutSeconds(),
        )
    }

    @Test
    fun `server list update timeout defaults to 45 seconds and clamps`() {
        val util = dataUtil()
        assertEquals(45, util.getServerListUpdateTimeoutSeconds())
        util.setServerListUpdateTimeoutSeconds(5)
        assertEquals(10, util.getServerListUpdateTimeoutSeconds())
        util.setServerListUpdateTimeoutSeconds(300)
        assertEquals(180, util.getServerListUpdateTimeoutSeconds())
        util.setServerListUpdateTimeoutSeconds(90)
        assertEquals(90, util.getServerListUpdateTimeoutSeconds())
    }

    @Test
    fun `SSID protocol profile overrides generic Wi-Fi without changing it`() {
        val util = dataUtil()
        val generic = listOf(
            vn.unlimit.vpngate.automode.AutoModeProtocol.OPENVPN_UDP,
            vn.unlimit.vpngate.automode.AutoModeProtocol.OPENVPN_TCP,
        )
        val named = listOf(
            vn.unlimit.vpngate.automode.AutoModeProtocol.SOFTETHER_UDP,
            vn.unlimit.vpngate.automode.AutoModeProtocol.MS_SSTP,
        )
        util.setAutoModeProtocolPriority(NetworkType.WIFI, generic)
        util.setAutoModeProtocolPriorityForWifiSsid("Home-WiFi", named)

        assertEquals(named, util.getAutoModeProtocolPriority(NetworkType.WIFI, "\"Home-WiFi\""))
        assertEquals(generic, util.getAutoModeProtocolPriority(NetworkType.WIFI, "Office-WiFi"))
        assertEquals(generic, util.getAutoModeProtocolPriority(NetworkType.WIFI))
    }

    @Test
    fun `SSID override can be cleared without affecting other profiles`() {
        val util = dataUtil()
        val generic = listOf(vn.unlimit.vpngate.automode.AutoModeProtocol.OPENVPN_UDP)
        val named = listOf(vn.unlimit.vpngate.automode.AutoModeProtocol.SOFTETHER_UDP)
        util.setAutoModeProtocolPriority(NetworkType.WIFI, generic)
        util.setAutoModeProtocolPriorityForWifiSsid("Home-WiFi", named)

        util.clearAutoModeProtocolPriorityForWifiSsid("Home-WiFi")

        assertEquals(generic, util.getAutoModeProtocolPriority(NetworkType.WIFI, "Home-WiFi"))
        assertEquals(generic, util.getAutoModeProtocolPriority(NetworkType.WIFI))
    }

    @Test
    fun `unreadable SSID falls back to generic Wi-Fi profile`() {
        val util = dataUtil()
        val generic = listOf(vn.unlimit.vpngate.automode.AutoModeProtocol.OPENVPN_UDP)
        util.setAutoModeProtocolPriority(NetworkType.WIFI, generic)

        assertEquals(generic, util.getAutoModeProtocolPriority(NetworkType.WIFI, null))
        assertEquals(generic, util.getAutoModeProtocolPriority(NetworkType.WIFI, "<unknown ssid>"))

        // An SSID must never change the physical network type. Cellular keeps
        // its own profile instead of inheriting a Wi-Fi preference.
        val cellular = listOf(vn.unlimit.vpngate.automode.AutoModeProtocol.MS_SSTP)
        util.setAutoModeProtocolPriority(NetworkType.CELLULAR, cellular)
        assertEquals(cellular, util.getAutoModeProtocolPriority(NetworkType.CELLULAR, "Home-WiFi"))
    }

}

/**
 * In-memory [SharedPreferences]. Named uniquely so it cannot collide with the
 * top-level private fakes in the other test files of this package.
 */
private class TimeoutFakeSharedPreferences : SharedPreferences {

    private val values = LinkedHashMap<String, Any?>()

    override fun getAll(): MutableMap<String, *> = LinkedHashMap(values)

    override fun getString(key: String, defValue: String?): String? =
        values[key] as? String ?: defValue

    override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? =
        @Suppress("UNCHECKED_CAST")
        (values[key] as? MutableSet<String>) ?: defValues

    override fun getInt(key: String, defValue: Int): Int = values[key] as? Int ?: defValue

    override fun getLong(key: String, defValue: Long): Long = values[key] as? Long ?: defValue

    override fun getFloat(key: String, defValue: Float): Float = values[key] as? Float ?: defValue

    override fun getBoolean(key: String, defValue: Boolean): Boolean =
        values[key] as? Boolean ?: defValue

    override fun contains(key: String?): Boolean = values.containsKey(key)

    override fun edit(): SharedPreferences.Editor = TimeoutFakeEditor(values)

    override fun registerOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener?,
    ) = Unit

    override fun unregisterOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener?,
    ) = Unit
}

private class TimeoutFakeEditor(
    private val values: MutableMap<String, Any?>,
) : SharedPreferences.Editor {

    private val pending = LinkedHashMap<String, Any?>()
    private val removed = HashSet<String>()
    private var cleared = false

    override fun putString(key: String, value: String?): SharedPreferences.Editor {
        pending[key] = value
        return this
    }

    override fun putStringSet(
        key: String,
        values: MutableSet<String>?,
    ): SharedPreferences.Editor {
        pending[key] = values
        return this
    }

    override fun putInt(key: String, value: Int): SharedPreferences.Editor {
        pending[key] = value
        return this
    }

    override fun putLong(key: String, value: Long): SharedPreferences.Editor {
        pending[key] = value
        return this
    }

    override fun putFloat(key: String, value: Float): SharedPreferences.Editor {
        pending[key] = value
        return this
    }

    override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor {
        pending[key] = value
        return this
    }

    override fun remove(key: String): SharedPreferences.Editor {
        removed.add(key)
        return this
    }

    override fun clear(): SharedPreferences.Editor {
        cleared = true
        return this
    }

    override fun commit(): Boolean {
        apply()
        return true
    }

    override fun apply() {
        if (cleared) values.clear()
        removed.forEach { values.remove(it) }
        values.putAll(pending)
    }
}
