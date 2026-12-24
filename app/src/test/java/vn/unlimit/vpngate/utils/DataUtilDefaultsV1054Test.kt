package vn.unlimit.vpngate.utils

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import vn.unlimit.vpngate.automode.AutoModeProtocol
import vn.unlimit.vpngate.history.NetworkType

/**
 * v1.0.54 (§1.6.47) PART 2 — the defaults that replaced removed settings.
 *
 * Three contracts are pinned here, all through [DataUtil]'s
 * `internal constructor(sharedPreferences)` seam so no Android runtime is
 * needed:
 *
 *  1. **PART 2.4** — an unset Auto Connect protocol profile reads as
 *     SoftEther UDP, MS-SSTP, and OpenVPN UDP. Before v1.0.54 it read as
 *     an EMPTY list, and an empty list is the contract for "the user disabled
 *     everything", so Auto Connect refused to start on a fresh install.
 *  2. **PART 2.4** — a stored choice is never overwritten by that default, and
 *     an explicitly empty profile stays empty (a refusal, not a silent
 *     substitution).
 *  3. **PART 2.3** — the removed "Cache save time" policy is replaced by the
 *     fixed refresh-interval policy, clamped on write and on read.
 */
class DataUtilDefaultsV1054Test {

    private fun dataUtil(prefs: SharedPreferences = DefaultsFakeSharedPreferences()) =
        DataUtil(prefs)

    // ── PART 2.4: fresh install ───────────────────────────────────────────

    @Test
    fun `direct IP connection is the default on a fresh install`() {
        assertFalse(dataUtil().getUseDomainToConnect())
    }

    @Test
    fun `an absent domain preference retains the v2 4 32 IP behavior on upgrade`() {
        val prefs = DefaultsFakeSharedPreferences()
        assertFalse(prefs.contains(DataUtil.USE_DOMAIN_TO_CONNECT))
        assertFalse(dataUtil(prefs).getUseDomainToConnect())
    }

    @Test
    fun `an explicit IP connection preference is preserved`() {
        val prefs = DefaultsFakeSharedPreferences()
        prefs.edit().putBoolean(DataUtil.USE_DOMAIN_TO_CONNECT, false).apply()
        assertFalse(dataUtil(prefs).getUseDomainToConnect())
    }

    @Test
    fun `an explicit domain connection preference is preserved`() {
        val prefs = DefaultsFakeSharedPreferences()
        prefs.edit().putBoolean(DataUtil.USE_DOMAIN_TO_CONNECT, true).apply()
        assertTrue(dataUtil(prefs).getUseDomainToConnect())
    }


    @Test
    fun `unset protocol profile defaults to the requested five-protocol order`() {
        assertEquals(
            listOf(
                AutoModeProtocol.OPENVPN_TCP,
                AutoModeProtocol.OPENVPN_UDP,
                AutoModeProtocol.SOFTETHER_TCP,
                AutoModeProtocol.SOFTETHER_UDP,
                AutoModeProtocol.MS_SSTP,
            ),
            dataUtil().getAutoModeProtocolPriority(),
        )
    }

    @Test
    fun `fresh Wi-Fi profile defaults to the requested five-protocol order`() {
        assertEquals(
            listOf(
                AutoModeProtocol.OPENVPN_TCP,
                AutoModeProtocol.OPENVPN_UDP,
                AutoModeProtocol.SOFTETHER_TCP,
                AutoModeProtocol.SOFTETHER_UDP,
                AutoModeProtocol.MS_SSTP,
            ),
            dataUtil().getAutoModeProtocolPriority(NetworkType.WIFI),
        )
    }

    @Test
    fun `fresh cellular profile defaults to the same requested five-protocol order`() {
        assertEquals(
            listOf(
                AutoModeProtocol.OPENVPN_TCP,
                AutoModeProtocol.OPENVPN_UDP,
                AutoModeProtocol.SOFTETHER_TCP,
                AutoModeProtocol.SOFTETHER_UDP,
                AutoModeProtocol.MS_SSTP,
            ),
            dataUtil().getAutoModeProtocolPriority(NetworkType.CELLULAR),
        )
    }

    @Test
    fun `the default is the approved five protocols and excludes L2TP`() {
        val default = DataUtil.DEFAULT_AUTO_PROTOCOL_PRIORITY
        assertEquals(5, default.size)
        assertEquals(listOf(AutoModeProtocol.OPENVPN_TCP, AutoModeProtocol.OPENVPN_UDP, AutoModeProtocol.SOFTETHER_TCP, AutoModeProtocol.SOFTETHER_UDP, AutoModeProtocol.MS_SSTP), default)
        assertTrue(default.none { it == AutoModeProtocol.L2TP_IPSEC })
        assertTrue(default.contains(AutoModeProtocol.SOFTETHER_TCP))
        assertTrue(default.contains(AutoModeProtocol.OPENVPN_TCP))
    }

    /**
     * BLOCK v1.0.75 PART D1 — one test per shipped default. Auto-Reconnect is
     * ON for a fresh install; the server-list interval is 24 h (daily)
     * ([vn.unlimit.vpngate.ServerListUpdaterTest] pins that one); the per-attempt Auto Mode timeout defaults to 10 s and is clamped to 5..30
     * ([DataUtilTimeoutRangeTest]); the per-server/protocol reconnect allowance defaults to
     * two extra dials and preserves a stored user choice (tested below); the
     * emergency default source is pinned by [vn.unlimit.vpngate.db.EmergencyDefaultSeedTest].
     */
    @Test
    fun `official VPN Gate CSV download defaults to enabled`() {
        assertTrue(dataUtil().getDownloadVpnGateCsv())
    }

    @Test
    fun `Iranian split routing master defaults to off while the IP source remains enabled`() {
        val util = dataUtil()
        assertFalse(util.getBooleanSetting(DataUtil.SETTING_SPLIT_ROUTING_ENABLED, false))
        assertTrue(util.getBooleanSetting(DataUtil.SETTING_SPLIT_ROUTING_USE_IRAN_IPS, true))
    }

    @Test
    fun `optional notification content defaults to OFF for a fresh install`() {
        val util = dataUtil()
        assertFalse(
            util.getBooleanSetting(DataUtil.SETTING_NOTIFY_SPEED, DataUtil.DEFAULT_NOTIFY_SPEED),
        )
        assertFalse(
            util.getBooleanSetting(
                DataUtil.SETTING_NOTIFY_AUTO_MODE_PROGRESS,
                DataUtil.DEFAULT_NOTIFY_AUTO_MODE_PROGRESS,
            ),
        )
        assertFalse(
            util.getDisconnectNotificationsEnabled(),
        )
    }

    @Test
    fun `auto-reconnect defaults to ON for a fresh install`() {
        assertTrue(dataUtil().getAutoReconnectInAutoMode())
    }

    @Test
    fun `per-server protocol reconnect allowance defaults to two and persists user choice`() {
        val prefs = DefaultsFakeSharedPreferences()
        val util = dataUtil(prefs)

        assertEquals(2, util.getAutoMaxAttemptsPerServer())

        util.setAutoMaxAttemptsPerServer(4)
        assertEquals(4, dataUtil(prefs).getAutoMaxAttemptsPerServer())
    }

    @Test
    fun `server list cap defaults to 500 on a fresh install`() {
        assertEquals(500, dataUtil().getServerListCap())
    }

    @Test
    fun `server list update timeout defaults to 120 seconds`() {
        assertEquals(120, dataUtil().getServerListUpdateTimeoutSeconds())
    }

    @Test
    fun `Auto Mode per-protocol timeout defaults to 10 seconds`() {
        assertEquals(10, dataUtil().getAutoModeTimeoutSeconds())
    }

    // ── PART 2.4: a stored choice always wins ─────────────────────────────

    @Test
    fun `a stored user choice is never overwritten by the default`() {
        val prefs = DefaultsFakeSharedPreferences()
        val util = dataUtil(prefs)
        util.setAutoModeProtocolPriority(
            listOf(AutoModeProtocol.MS_SSTP, AutoModeProtocol.OPENVPN_UDP),
        )

        assertEquals(
            listOf(AutoModeProtocol.MS_SSTP, AutoModeProtocol.OPENVPN_UDP),
            dataUtil(prefs).getAutoModeProtocolPriority(),
        )
    }

    @Test
    fun `an explicitly empty profile stays empty so Auto Connect still refuses`() {
        val prefs = DefaultsFakeSharedPreferences()
        dataUtil(prefs).setAutoModeProtocolPriority(emptyList())

        assertEquals(
            "an empty stored profile means the user disabled every protocol",
            emptyList<AutoModeProtocol>(),
            dataUtil(prefs).getAutoModeProtocolPriority(),
        )
    }

    @Test
    fun `wifi and cellular protocol profiles persist independently and keep their order`() {
        val prefs = DefaultsFakeSharedPreferences()
        val util = dataUtil(prefs)
        val wifiOrder = listOf(
            AutoModeProtocol.MS_SSTP,
            AutoModeProtocol.SOFTETHER_TCP,
            AutoModeProtocol.OPENVPN_UDP,
        )
        val cellularOrder = listOf(
            AutoModeProtocol.OPENVPN_TCP,
            AutoModeProtocol.SOFTETHER_UDP,
        )

        util.setAutoModeProtocolPriority(NetworkType.WIFI, wifiOrder)
        util.setAutoModeProtocolPriority(NetworkType.CELLULAR, cellularOrder)

        val reopened = dataUtil(prefs)
        assertEquals(wifiOrder, reopened.getAutoModeProtocolPriority(NetworkType.WIFI))
        assertEquals(cellularOrder, reopened.getAutoModeProtocolPriority(NetworkType.CELLULAR))
    }

    @Test
    fun `legacy global order migrates independently to both network profiles`() {
        val prefs = DefaultsFakeSharedPreferences()
        val legacyOrder = listOf(
            AutoModeProtocol.OPENVPN_TCP,
            AutoModeProtocol.MS_SSTP,
            AutoModeProtocol.SOFTETHER_UDP,
        )
        prefs.edit()
            .putString(
                DataUtil.SETTING_AUTO_PROTOCOL_PRIORITY,
                legacyOrder.joinToString(",") { it.id },
            )
            .apply()

        val util = dataUtil(prefs)
        assertEquals(legacyOrder, util.getAutoModeProtocolPriority(NetworkType.WIFI))
        assertEquals(legacyOrder, util.getAutoModeProtocolPriority(NetworkType.CELLULAR))
    }

    @Test
    fun `unknown physical network keeps using the legacy global profile`() {
        val prefs = DefaultsFakeSharedPreferences()
        val legacyOrder = listOf(AutoModeProtocol.MS_SSTP, AutoModeProtocol.SOFTETHER_TCP)
        dataUtil(prefs).setAutoModeProtocolPriority(legacyOrder)

        assertEquals(legacyOrder, dataUtil(prefs).getAutoModeProtocolPriority(NetworkType.UNKNOWN))
    }

    @Test
    fun `unknown ids are dropped instead of guessed at`() {
        val prefs = DefaultsFakeSharedPreferences()
        prefs.edit()
            .putString(
                DataUtil.SETTING_AUTO_PROTOCOL_PRIORITY,
                "WIREGUARD,SOFTETHER_UDP,SOFTETHER_TCP",
            )
            .apply()

        assertEquals(
            listOf(AutoModeProtocol.SOFTETHER_UDP, AutoModeProtocol.SOFTETHER_TCP),
            dataUtil(prefs).getAutoModeProtocolPriority(),
        )
    }

    // ── PART 2.3: the fixed cache/refresh policy ──────────────────────────

    @Test
    fun `refreshIntervalPolicyIsFixedAndClamped`() {
        val prefs = DefaultsFakeSharedPreferences()
        val util = dataUtil(prefs)

        assertEquals("default is 24 hours (daily)", 24, util.getServerListUpdateIntervalHours())
        assertEquals(
            listOf(1, 3, 6, 12, 18, 24, 168),
            util.serverListUpdateIntervalOptions.toList(),
        )

        util.setServerListUpdateIntervalHours(0)
        assertEquals("0 h is clamped up to the 1 h floor", 1, util.getServerListUpdateIntervalHours())

        util.setServerListUpdateIntervalHours(999)
        assertEquals("999 h is clamped down to the 168 h ceiling", 168, util.getServerListUpdateIntervalHours())

        util.setServerListUpdateIntervalHours(6)
        assertEquals(6, util.getServerListUpdateIntervalHours())
    }

    @Test
    fun `a stale cache-time preference from an older install is harmlessly ignored`() {
        val prefs = DefaultsFakeSharedPreferences()
        // Written by a pre-v1.0.54 build; nothing reads it any more.
        prefs.edit().putInt("SETTING_CACHE_TIME_KEY", 3).apply()

        val util = dataUtil(prefs)
        assertEquals("the setting no longer influences anything", 24, util.getServerListUpdateIntervalHours())
        assertEquals(
            listOf(
                AutoModeProtocol.OPENVPN_TCP,
                AutoModeProtocol.OPENVPN_UDP,
                AutoModeProtocol.SOFTETHER_TCP,
                AutoModeProtocol.SOFTETHER_UDP,
                AutoModeProtocol.MS_SSTP,
            ),
            util.getAutoModeProtocolPriority(),
        )
    }
}

/** In-memory [SharedPreferences]; uniquely named to avoid collisions. */
private class DefaultsFakeSharedPreferences : SharedPreferences {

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

    override fun edit(): SharedPreferences.Editor = DefaultsFakeEditor(values)

    override fun registerOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener?,
    ) = Unit

    override fun unregisterOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener?,
    ) = Unit
}

private class DefaultsFakeEditor(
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
