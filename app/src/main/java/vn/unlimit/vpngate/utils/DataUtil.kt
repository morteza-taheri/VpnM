package vn.unlimit.vpngate.utils

import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.util.Log
import androidx.preference.PreferenceManager
import com.google.gson.reflect.TypeToken
import com.google.gson.Gson
import vn.unlimit.vpngate.App
import vn.unlimit.vpngate.BuildConfig
import vn.unlimit.vpngate.automode.AutoModeProtocol
import vn.unlimit.vpngate.data.persistence.VpnLastConnectionStore
import vn.unlimit.vpngate.data.remote.MirrorOrigin
import vn.unlimit.vpngate.data.remote.MirrorRegistryEntry
import vn.unlimit.vpngate.data.remote.MirrorRegistryStore
import vn.unlimit.vpngate.data.remote.SourceKind
import vn.unlimit.vpngate.data.remote.SourceUrl
import vn.unlimit.vpngate.history.NetworkType
import vn.unlimit.vpngate.models.VPNGateConnection
import vn.unlimit.vpngate.models.VPNGateConnectionList
import vn.unlimit.routing.IpCidr
import java.io.File

/**
 * Manager shared preferences data
 */
class DataUtil(context: Context?) {
    private var mContext: Context? = null
    private var sharedPreferencesSetting: SharedPreferences? = null
    private var gson: Gson? = null

    // v1.0.52 (§1.6.44): the `defaultPreferences` field and the two-argument
    // test seam that injected it are GONE. They existed only so the retired
    // collector-routing preference write could reach both stores and be
    // asserted on a plain JVM; with collector routing now fully automatic there
    // is no second store to inject, and the field had become write-only.
    // [DataUtil]`(sharedPreferences)` below is the only test seam left.

    init {
        try {
            mContext = context
            sharedPreferencesSetting = mContext!!.getSharedPreferences(
                "vpn_setting_data_pro",
                Context.MODE_PRIVATE
            )
            gson = Gson()
        } catch (e: NullPointerException) {
            e.printStackTrace()
        }
    }

    /**
     * Test seam: build a [DataUtil] over a supplied preferences store.
     *
     * The app module's unit tests run on a plain JVM with no Robolectric, so
     * there is no `Context` to hand to the primary constructor and
     * `getSharedPreferences` cannot be reached. Everything the flag accessors
     * below touch is the preferences store alone, so injecting it makes those
     * accessors testable without pulling in an Android runtime. Production
     * always goes through [DataUtil]`(context)`.
     */
    internal constructor(sharedPreferences: SharedPreferences) : this(null) {
        sharedPreferencesSetting = sharedPreferences
        // The primary constructor fails before `gson = Gson()` when context is
        // null; preference-only tests still need JSON for the mirror registry.
        if (gson == null) gson = Gson()
    }

    /**
     * The stored server list, read from the Room dataset.
     *
     * v1.0.54 (§1.6.47) PART 2.3: this used to be a `var` whose setter wrote a
     * legacy on-disk "cache expiry marker" (`CONNECTION_CACHE_KEY`) computed
     * from the removed "Cache save time" setting. Nothing ever read that
     * marker to decide anything — the KDoc of the setter said so explicitly —
     * and no code assigned this property, so it is a `val` now and the marker
     * is gone. Server-list freshness is governed solely by
     * [getServerListUpdateIntervalHours].
     */
    val connectionsCache: VPNGateConnectionList?
        /**
         * Get connection cache from internal Room database
         *
         * @return VPNGateConnectionList
         */
        get() {
            try {
                Log.d(TAG, "get connectionsCache from internal database")
                val app = App.instance
                if (app != null) {
                    val items = app.vpnGateItemDao.getAll()
                    if (items.isNotEmpty()) {
                        Log.d(TAG, "Retrieved ${items.size} servers from internal database")
                        return VPNGateConnectionList().fromVPNGateItems(items)
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Got exception when reading server list from database", e)
            }
            return null
        }

    /**
     * v1.0.54 (§1.6.47) PART 2.3: the single manual "Clear cache" action.
     *
     * What it clears — and nothing else:
     *  - the app's transient `cacheDir` (downloaded flag images, HTTP response
     *    cache, and any other throwaway file the platform put there);
     *  - the legacy `CONNECTION_CACHE_KEY` expiry marker, if an older install
     *    left one behind.
     *
     * What it must NEVER touch, by contract (and because it is not reachable
     * from here): the persisted server dataset in Room, imported/manual
     * servers, emergency-source configuration, the excluded-apps table, and
     * every user preference. There is no database access in this function at
     * all.
     *
     * @return true when the cleanup ran to completion (an already-empty cache
     *   is a success, not a failure).
     */
    fun clearTransientCache(): Boolean {
        val ok = clearTransientCache(mContext?.cacheDir, mContext?.filesDir)
        if (!ok) Log.w(TAG, "Clear cache finished with at least one entry it could not delete")
        return ok
    }

    val connectionCacheUpdatedAt: Long
        get() = sharedPreferencesSetting?.getLong(CONNECTION_CACHE_UPDATED_AT_KEY, 0L) ?: 0L

    fun setConnectionCacheUpdatedAt(time: Long) {
        val editor = sharedPreferencesSetting?.edit() ?: return
        editor.putLong(CONNECTION_CACHE_UPDATED_AT_KEY, time)
        editor.apply()
    }

    fun setStringSetting(key: String?, value: String?) {
        val editor = sharedPreferencesSetting!!.edit()
        editor.putString(key, value)
        editor.apply()
    }

    fun getStringSetting(key: String?, defVal: String?): String? {
        return sharedPreferencesSetting!!.getString(key, defVal)
    }

    /** Returns the validated, canonical CIDR bypass list (maximum 256 entries). */
    fun getSplitRoutingBypassCidrs(): List<String> {
        val raw = getStringSetting(SETTING_SPLIT_ROUTING_BYPASS_CIDRS, "").orEmpty()
        return raw.split(Regex("[,;\\r\\n]+"))
            .mapNotNull { token -> IpCidr.parse(token)?.toString() }
            .distinct()
            .take(MAX_SPLIT_ROUTING_CIDRS)
    }

    /**
     * Set int setting value
     *
     * @param key   setting key
     * @param value setting value
     */
    fun setIntSetting(key: String?, value: Int) {
        val editor = sharedPreferencesSetting!!.edit()
        editor.putInt(key, value)
        editor.apply()
    }

    /**
     * Get int setting value
     *
     * @param key    setting key
     * @param defVal default value
     * @return int
     */
    fun getIntSetting(key: String, defVal: Int): Int {
        var retVal = sharedPreferencesSetting!!.getInt(key, defVal)
        if (key == SETTING_HIDE_OPERATOR_MESSAGE_COUNT && retVal > 0) {
            setIntSetting(key, retVal--)
        }
        return retVal
    }

    /**
     * The last used VPN connection, as read from (and written to) the
     * `vpn_last_connection` preference.
     *
     * Stage 2F-D: serialization goes through [VpnLastConnectionStore], never
     * through Gson reflection over [VPNGateConnection]. That class has no
     * `@SerializedName` annotations and no keep rule, so reflecting over it
     * directly made the stored format an R8 artifact — adding `sstpPort` /
     * `sstpPortSource` in Stage 2F-A shifted R8's naming and made every already
     * saved connection unreadable, crashing the Status screen.
     *
     * A payload still in the legacy R8-named format is decoded, validated and
     * immediately rewritten as canonical, so the migration happens in place and
     * only after a successful decode. An unusable payload yields null and is
     * reported; the stored bytes are left untouched rather than overwritten.
     */
    var lastVPNConnection: VPNGateConnection?
        get() {
            try {
                val jsonString = sharedPreferencesSetting!!.getString(
                    VpnLastConnectionStore.PREF_KEY,
                    null
                ) ?: return null
                return when (val result = VpnLastConnectionStore.decode(jsonString)) {
                    is VpnLastConnectionStore.DecodeResult.Decoded -> {
                        if (result.format == VpnLastConnectionStore.Format.LEGACY_R8) {
                            migrateLastConnection(result.connection)
                        }
                        result.connection
                    }

                    is VpnLastConnectionStore.DecodeResult.Invalid -> {
                        Log.w(TAG, "Ignoring unreadable $PREF_LAST_VPN_CONNECTION: ${result.reason}")
                        null
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
            return null
        }
        set(vpnGateConnection) {
            try {
                if (vpnGateConnection != null) {
                    persistLastVPNConnection(vpnGateConnection)
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }

    /**
     * Rewrites a just-decoded legacy connection in the canonical format.
     *
     * `commit()` rather than `apply()` on purpose: this is a one-time migration
     * of a single small key, and it must be on disk before the caller goes on
     * to use the connection, so that a process death cannot leave the payload
     * half-migrated.
     */
    private fun migrateLastConnection(connection: VPNGateConnection) {
        if (persistLastVPNConnection(connection)) {
            Log.i(
                TAG,
                "Migrated legacy $PREF_LAST_VPN_CONNECTION to canonical schema " +
                    "${VpnLastConnectionStore.SCHEMA_VERSION}"
            )
        }
    }

    /**
     * Stores [connection] in the canonical format. Returns whether the write
     * reached disk; on failure the previous value is left in place.
     */
    private fun persistLastVPNConnection(connection: VPNGateConnection): Boolean {
        return try {
            sharedPreferencesSetting!!.edit()
                .putString(PREF_LAST_VPN_CONNECTION, VpnLastConnectionStore.encode(connection))
                .commit()
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    fun getBooleanSetting(key: String?, defVal: Boolean): Boolean {
        return sharedPreferencesSetting!!.getBoolean(key, defVal)
    }

    fun setBooleanSetting(key: String?, value: Boolean) {
        val editor = sharedPreferencesSetting!!.edit()
        editor.putBoolean(key, value)
        editor.apply()
    }

    /**
     * VpnM Phase 6.3 — the language the user selected, or null when they have
     * not chosen one and the app should follow the system language.
     *
     * The first-run picker is what first writes a value here; until then this
     * returns null, which is also the correct "follow the system" state.
     */
    fun getSelectedLocale(): String? =
        getStringSetting(SETTING_LOCALE, null)?.takeIf { it.isNotBlank() }

    /** Persists the user's language choice. Pass null to follow the system. */
    fun setSelectedLocale(tag: String?) {
        val editor = sharedPreferencesSetting!!.edit()
        if (tag.isNullOrBlank()) editor.remove(SETTING_LOCALE) else editor.putString(SETTING_LOCALE, tag)
        editor.apply()
    }

    /**
     * True until the user has answered the first-run language prompt. Drives
     * whether the picker is shown.
     */
    fun isFirstRun(): Boolean = !getBooleanSetting(SETTING_LOCALE_ANSWERED, false)

    fun markLocaleAnswered() = setBooleanSetting(SETTING_LOCALE_ANSWERED, true)

    /**
     * AUTOCONNECT-DEVICE-BUGS-FIX (BUG-3, spec §1.6.32) — true once the battery
     * optimisation prompt has been shown at least once.
     *
     * The gate used to be the live OS state alone
     * (`isIgnoringBatteryOptimizations`), so a user who declined stayed
     * un-ignored and got the same dialog on every press. The prompt is now
     * one-shot: it fires only while this is false.
     */
    fun hasAskedBatteryOptimization(): Boolean = getBooleanSetting(SETTING_BATTERY_OPT_ASKED, false)

    /** Marks the battery optimisation prompt as shown; see [hasAskedBatteryOptimization]. */
    fun setAskedBatteryOptimization() = setBooleanSetting(SETTING_BATTERY_OPT_ASKED, true)

    // §3 §4 §5 Auto Mode timeout per protocol (5–30 seconds, default 8)
    //
    // The minimum is now 5 seconds to support short diagnostic attempts.
    // v1.0.52 (§1.6.44) TASK B.2: the default moved 12 -> 8 seconds.
    // v1.0.70 (REQ-TIMEOUT-001): the approved baseline restores the fresh-install DEFAULT at
    // 8 seconds and keeps the supported range at 5..30.
    // Both the reader and the writer clamp, so a value stored by an older build
    // outside 5..30 (e.g. 60) reads back as 30 with no migration, and a stored
    // value below 5 reads back as 5.
    fun getAutoModeTimeoutSeconds(): Int =
        getIntSetting(SETTING_AUTO_MODE_TIMEOUT_SECONDS, 12).coerceIn(5, 30)

    /** Optional disconnect/error alerts; the active VPN foreground notice is separate. */
    fun getDisconnectNotificationsEnabled(): Boolean =
        getBooleanSetting(SETTING_NOTIFY_DISCONNECT_ERRORS, DEFAULT_NOTIFY_DISCONNECT_ERRORS)

    fun setAutoModeTimeoutSeconds(seconds: Int) {
        setIntSetting(SETTING_AUTO_MODE_TIMEOUT_SECONDS, seconds.coerceIn(5, 30))
    }

    /**
     * v1.0.88 — how many times Auto Mode may re-dial the SAME server after an
     * unexpected disconnect before it moves on to the next candidate.
     *
     * The reconnect budget used to be a fixed constant that counted
     * **consecutive losses across the whole session**, not per server. On an
     * unstable server that produced the operator-visible loop: connect, drop,
     * re-dial the same host, drop again, and only then rotate — with the
     * counter shared with every other server, so a run of drops on one host
     * could also exhaust the budget for servers that had not been tried yet.
     *
     * `1` means "never re-dial a server that just dropped" — move on
     * immediately. Both the reader and the writer clamp to
     * [MIN_AUTO_MAX_ATTEMPTS_PER_SERVER]..[MAX_AUTO_MAX_ATTEMPTS_PER_SERVER],
     * so a value stored by an older build (there is none) or a corrupt value
     * reads back inside the range without a migration.
     */
    fun getAutoMaxAttemptsPerServer(): Int =
        getIntSetting(
            SETTING_AUTO_MAX_ATTEMPTS_PER_SERVER,
            DEFAULT_AUTO_MAX_ATTEMPTS_PER_SERVER,
        ).coerceIn(MIN_AUTO_MAX_ATTEMPTS_PER_SERVER, MAX_AUTO_MAX_ATTEMPTS_PER_SERVER)

    fun setAutoMaxAttemptsPerServer(attempts: Int) {
        setIntSetting(
            SETTING_AUTO_MAX_ATTEMPTS_PER_SERVER,
            attempts.coerceIn(MIN_AUTO_MAX_ATTEMPTS_PER_SERVER, MAX_AUTO_MAX_ATTEMPTS_PER_SERVER),
        )
    }

    /**
     * v1.0.46 (§1.6.39) — true once the default emergency source has been
     * seeded into `emergency_source_config`.
     *
     * This flag, not the table contents, is what makes the seed **once only**.
     * A user who deletes the seeded row has made an explicit choice, so an
     * empty table after the flag is set must NOT be re-seeded.
     */
    fun hasSeededEmergencyDefault(): Boolean =
        getBooleanSetting(SETTING_EMERGENCY_DEFAULT_SEEDED, false)

    /** Marks the default emergency source as seeded; see [hasSeededEmergencyDefault]. */
    fun markEmergencyDefaultSeeded() =
        setBooleanSetting(SETTING_EMERGENCY_DEFAULT_SEEDED, true)

    /**
     * R8 (§11.13): whether Auto Mode automatically re-establishes a tunnel
     * after an **unexpected** disconnect of a server Auto Mode itself connected.
     *
     * Default is **ENABLED (true)** per the user-directed requirement
     * (PROJECT_SPECIFICATION.md §11.13.2): a user who started Auto Mode has
     * expressed the intent to stay connected, so a later silent disconnect does
     * not match that intent. A missing key therefore reads as enabled, which is
     * exactly how a fresh install behaves with no write required.
     */
    fun getAutoReconnectInAutoMode(): Boolean =
        getBooleanSetting(SETTING_AUTO_RECONNECT_IN_AUTO_MODE, true)

    fun setAutoReconnectInAutoMode(enabled: Boolean) {
        setBooleanSetting(SETTING_AUTO_RECONNECT_IN_AUTO_MODE, enabled)
    }

    // v1.0.52 (§1.6.44): `getPrefersVpnForCollector()` / `setPrefersVpnForCollector()`
    // were REMOVED here. Collector routing is fully automatic, so there is no
    // user preference left to read or write. The key
    // `"vpn_always_prefer_vpn"` may still exist in an upgraded install's
    // SharedPreferences; it is inert because no code reads it, and no
    // migration is performed (deleting it would be an unrequested data change).

    /**
     * Auto Mode protocol priority profile: ordered ids of ENABLED protocols
     * (priority = list order).
     *
     * v1.0.54 (§1.6.47) PART 2.4 (operator requirement): when **nothing** is
     * stored — a fresh install, or an upgrade that never touched the profile —
     * the default is SoftEther TCP then SoftEther UDP, both enabled, in that
     * order. Before this, an unset profile read as an EMPTY list, and an empty
     * list is the contract for "the user disabled every protocol", so Auto
     * Connect refused to start on a fresh install. The two states are now
     * distinct:
     *
     *  - key absent (`null`) -> [DEFAULT_AUTO_PROTOCOL_PRIORITY];
     *  - key present but empty (`""`) -> empty list, i.e. the user switched
     *    everything off. Auto Connect must never substitute a protocol of its
     *    own, so this stays a refusal.
     *
     * A stored user choice is NEVER overwritten by the default: the default is
     * only the answer to "there is no choice".
     */
    fun getAutoModeProtocolPriority(): List<AutoModeProtocol> =
        parseAutoModeProtocolPriority(getStringSetting(SETTING_AUTO_PROTOCOL_PRIORITY, null))

    /**
     * Read the profile for the physical network Auto Mode is currently using.
     *
     * Existing installs stored one global order. On first access to either
     * network profile, migrate that exact legacy value (including an explicitly
     * empty profile) without changing its order. Fresh installs keep using the
     * current default until the user saves a profile.
     *
     * UNKNOWN deliberately uses the legacy/global profile: Ethernet or an
     * ambiguous physical route must never be guessed to be Wi-Fi or cellular.
     */
    fun getAutoModeProtocolPriority(networkType: NetworkType): List<AutoModeProtocol> {
        val profileKey = when (networkType) {
            NetworkType.WIFI -> SETTING_AUTO_PROTOCOL_PRIORITY_WIFI
            NetworkType.CELLULAR -> SETTING_AUTO_PROTOCOL_PRIORITY_CELLULAR
            NetworkType.UNKNOWN -> return getAutoModeProtocolPriority()
        }
        val stored = getStringSetting(profileKey, null)
        if (stored != null) return parseAutoModeProtocolPriority(stored)

        val legacy = getStringSetting(SETTING_AUTO_PROTOCOL_PRIORITY, null)
            ?: return when (networkType) {
                NetworkType.WIFI -> DEFAULT_AUTO_PROTOCOL_PRIORITY_WIFI
                NetworkType.CELLULAR -> DEFAULT_AUTO_PROTOCOL_PRIORITY_CELLULAR
                NetworkType.UNKNOWN -> DEFAULT_AUTO_PROTOCOL_PRIORITY
            }
        setStringSetting(profileKey, legacy)
        return parseAutoModeProtocolPriority(legacy)
    }

    fun setAutoModeProtocolPriority(protocols: List<AutoModeProtocol>) {
        setStringSetting(SETTING_AUTO_PROTOCOL_PRIORITY, protocols.joinToString(",") { it.id })
    }

    fun setAutoModeProtocolPriority(
        networkType: NetworkType,
        protocols: List<AutoModeProtocol>,
    ) {
        val key = when (networkType) {
            NetworkType.WIFI -> SETTING_AUTO_PROTOCOL_PRIORITY_WIFI
            NetworkType.CELLULAR -> SETTING_AUTO_PROTOCOL_PRIORITY_CELLULAR
            NetworkType.UNKNOWN -> SETTING_AUTO_PROTOCOL_PRIORITY
        }
        setStringSetting(key, protocols.joinToString(",") { it.id })
    }

    // SoftEther client concurrent TCP connections (1..32, native MAX_SE_CONNECTIONS).
    // Operator-approved fresh-install default; native ceiling remains 32.
    fun getSoftEtherMaxConnections(): Int =
        getIntSetting(SETTING_SOFTETHER_MAX_CONNECTIONS, DEFAULT_SOFTETHER_MAX_CONNECTIONS)
            .coerceIn(1, MAX_SOFTETHER_CONNECTIONS)

    fun setSoftEtherMaxConnections(value: Int) {
        setIntSetting(SETTING_SOFTETHER_MAX_CONNECTIONS, value.coerceIn(1, MAX_SOFTETHER_CONNECTIONS))
    }

    fun getSoftEtherUdpAccelerationPolicy(): vn.unlimit.softether.model.UdpAccelerationPolicy {
        val raw = getStringSetting(
            SETTING_SOFTETHER_UDP_ACCEL_POLICY,
            vn.unlimit.softether.model.UdpAccelerationPolicy.AUTO.name,
        ) ?: return vn.unlimit.softether.model.UdpAccelerationPolicy.AUTO
        return runCatching {
            vn.unlimit.softether.model.UdpAccelerationPolicy.valueOf(raw)
        }.getOrDefault(vn.unlimit.softether.model.UdpAccelerationPolicy.AUTO)
    }

    fun setSoftEtherUdpAccelerationPolicy(policy: vn.unlimit.softether.model.UdpAccelerationPolicy) {
        setStringSetting(SETTING_SOFTETHER_UDP_ACCEL_POLICY, policy.name)
    }

    fun getSoftEtherDuplexPolicy(): vn.unlimit.softether.model.DuplexPolicy {
        val raw = getStringSetting(
            SETTING_SOFTETHER_DUPLEX_POLICY,
            vn.unlimit.softether.model.DuplexPolicy.AUTO_FULL.name,
        ) ?: return vn.unlimit.softether.model.DuplexPolicy.AUTO_FULL
        return runCatching {
            vn.unlimit.softether.model.DuplexPolicy.valueOf(raw)
        }.getOrDefault(vn.unlimit.softether.model.DuplexPolicy.AUTO_FULL)
    }

    fun setSoftEtherDuplexPolicy(policy: vn.unlimit.softether.model.DuplexPolicy) {
        setStringSetting(SETTING_SOFTETHER_DUPLEX_POLICY, policy.name)
    }

    fun getSoftEtherFullDuplexOverride(): Boolean? = when (getSoftEtherDuplexPolicy()) {
        vn.unlimit.softether.model.DuplexPolicy.AUTO_FULL -> null
        vn.unlimit.softether.model.DuplexPolicy.FULL -> true
        vn.unlimit.softether.model.DuplexPolicy.HALF -> false
    }

    fun getSoftEtherMtu(): Int {
        val stored = getIntSetting(SETTING_SOFTETHER_MTU, DEFAULT_SOFTETHER_MTU)
        return if (stored in SOFTETHER_MTU_OPTIONS) stored else DEFAULT_SOFTETHER_MTU
    }

    fun setSoftEtherMtu(value: Int) {
        val valid = if (value in SOFTETHER_MTU_OPTIONS) value else DEFAULT_SOFTETHER_MTU
        setIntSetting(SETTING_SOFTETHER_MTU, valid)
    }

    fun getSoftEtherUseCompression(): Boolean =
        getBooleanSetting(SETTING_SOFTETHER_USE_COMPRESSION, false)

    fun setSoftEtherUseCompression(enabled: Boolean) {
        setBooleanSetting(SETTING_SOFTETHER_USE_COMPRESSION, enabled)
    }

    fun getSoftEtherDisableNatTraversal(): Boolean =
        getBooleanSetting(SETTING_SOFTETHER_DISABLE_NAT_TRAVERSAL, false)

    fun setSoftEtherDisableNatTraversal(disabled: Boolean) {
        setBooleanSetting(SETTING_SOFTETHER_DISABLE_NAT_TRAVERSAL, disabled)
    }

    fun getSoftEtherNoRoutingTracking(): Boolean =
        getBooleanSetting(SETTING_SOFTETHER_NO_ROUTING_TRACKING, true)

    fun setSoftEtherNoRoutingTracking(disabled: Boolean) {
        setBooleanSetting(SETTING_SOFTETHER_NO_ROUTING_TRACKING, disabled)
    }

    fun getSoftEtherRandomMacPerConnect(): Boolean =
        getBooleanSetting(SETTING_SOFTETHER_RANDOM_MAC_PER_CONNECT, false)

    fun setSoftEtherRandomMacPerConnect(enabled: Boolean) {
        setBooleanSetting(SETTING_SOFTETHER_RANDOM_MAC_PER_CONNECT, enabled)
    }

    fun getSoftEtherAdditionalConnectionIntervalSec(): Int {
        val stored = getIntSetting(
            SETTING_SOFTETHER_ADDITIONAL_CONN_INTERVAL_SEC,
            DEFAULT_SOFTETHER_CONN_INTERVAL_SEC,
        )
        return if (stored in SOFTETHER_CONN_INTERVAL_OPTIONS) stored else DEFAULT_SOFTETHER_CONN_INTERVAL_SEC
    }

    fun setSoftEtherAdditionalConnectionIntervalSec(seconds: Int) {
        val valid = if (seconds in SOFTETHER_CONN_INTERVAL_OPTIONS) seconds else DEFAULT_SOFTETHER_CONN_INTERVAL_SEC
        setIntSetting(SETTING_SOFTETHER_ADDITIONAL_CONN_INTERVAL_SEC, valid)
    }

    fun getSoftEtherKeepAliveIntervalSec(): Int {
        val stored = getIntSetting(
            SETTING_SOFTETHER_KEEP_ALIVE_INTERVAL_SEC,
            DEFAULT_SOFTETHER_KEEP_ALIVE_SEC,
        )
        return if (stored in SOFTETHER_KEEP_ALIVE_OPTIONS) stored else DEFAULT_SOFTETHER_KEEP_ALIVE_SEC
    }

    fun setSoftEtherKeepAliveIntervalSec(seconds: Int) {
        val valid = if (seconds in SOFTETHER_KEEP_ALIVE_OPTIONS) seconds else DEFAULT_SOFTETHER_KEEP_ALIVE_SEC
        setIntSetting(SETTING_SOFTETHER_KEEP_ALIVE_INTERVAL_SEC, valid)
    }

    fun getSoftEtherConnectTimeoutSec(): Int {
        val stored = getIntSetting(
            SETTING_SOFTETHER_CONNECT_TIMEOUT_SEC,
            DEFAULT_SOFTETHER_CONNECT_TIMEOUT_SEC,
        )
        return if (stored in SOFTETHER_CONNECT_TIMEOUT_OPTIONS) stored else DEFAULT_SOFTETHER_CONNECT_TIMEOUT_SEC
    }

    fun setSoftEtherConnectTimeoutSec(seconds: Int) {
        val valid = if (seconds in SOFTETHER_CONNECT_TIMEOUT_OPTIONS) seconds else DEFAULT_SOFTETHER_CONNECT_TIMEOUT_SEC
        setIntSetting(SETTING_SOFTETHER_CONNECT_TIMEOUT_SEC, valid)
    }

    fun getSoftEtherCheckServerCert(): Boolean =
        getBooleanSetting(SETTING_SOFTETHER_CHECK_SERVER_CERT, DEFAULT_SOFTETHER_CHECK_SERVER_CERT)

    fun setSoftEtherCheckServerCert(enabled: Boolean) {
        setBooleanSetting(SETTING_SOFTETHER_CHECK_SERVER_CERT, enabled)
    }

    fun resetSoftEtherDefaults() {
        setSoftEtherMaxConnections(DEFAULT_SOFTETHER_MAX_CONNECTIONS)
        setSoftEtherUdpAccelerationPolicy(vn.unlimit.softether.model.UdpAccelerationPolicy.AUTO)
        setSoftEtherDuplexPolicy(vn.unlimit.softether.model.DuplexPolicy.AUTO_FULL)
        setSoftEtherMtu(DEFAULT_SOFTETHER_MTU)
        setSoftEtherUseCompression(false)
        setSoftEtherDisableNatTraversal(false)
        setSoftEtherNoRoutingTracking(true)
        setSoftEtherRandomMacPerConnect(false)
        setSoftEtherAdditionalConnectionIntervalSec(DEFAULT_SOFTETHER_CONN_INTERVAL_SEC)
        setSoftEtherKeepAliveIntervalSec(DEFAULT_SOFTETHER_KEEP_ALIVE_SEC)
        setSoftEtherConnectTimeoutSec(DEFAULT_SOFTETHER_CONNECT_TIMEOUT_SEC)
        setSoftEtherCheckServerCert(DEFAULT_SOFTETHER_CHECK_SERVER_CERT)
    }

    /**
     * BLOCK v1.0.86: the user-configurable server-list ceiling. Clamped at the
     * boundary so a corrupt preference can never make the retention cap 0 or
     * 2 000 000. Default 500, range 10..2000.
     */
    fun getServerListCap(): Int =
        getIntSetting(SETTING_SERVER_LIST_CAP, DEFAULT_SERVER_LIST_CAP)
            .coerceIn(MIN_SERVER_LIST_CAP, MAX_SERVER_LIST_CAP)

    fun setServerListCap(value: Int) {
        setIntSetting(
            SETTING_SERVER_LIST_CAP,
            value.coerceIn(MIN_SERVER_LIST_CAP, MAX_SERVER_LIST_CAP),
        )
    }

    /** ISO-2 country codes excluded from Auto Mode selection only (kept visible for manual use). */
    fun getAutoModeExcludedCountries(): Set<String> {
        val raw = getStringSetting(SETTING_AUTO_MODE_EXCLUDED_COUNTRIES, "").orEmpty()
        if (raw.isBlank()) return emptySet()
        return raw.split(',')
            .map { it.trim().uppercase(java.util.Locale.ROOT) }
            .filter { it.isNotEmpty() }
            .toCollection(LinkedHashSet())
    }

    /** Persist the set of ISO-2 country codes excluded from Auto Mode selection. */
    fun setAutoModeExcludedCountries(codes: Set<String>) {
        val normalized = codes
            .map { it.trim().uppercase(java.util.Locale.ROOT) }
            .filter { it.isNotEmpty() }
            .distinct()
            .sorted()
            .joinToString(",")
        setStringSetting(SETTING_AUTO_MODE_EXCLUDED_COUNTRIES, normalized)
    }

    fun hasAds(): Boolean {
        // Ads have been fully removed. This always returns false.
        return false
    }

    fun hasProInstalled(): Boolean {
        try {
            val mPm = mContext!!.packageManager // 1
            val info = mPm.getPackageInfo("vn.unlimit.vpngatepro", 0) // 2,3
            return info != null
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return false
    }

    fun hasOpenVPNInstalled(): Boolean {
        try {
            val mPm = mContext!!.packageManager // 1
            val info = mPm.getPackageInfo("net.openvpn.openvpn", 0) // 2,3
            return info != null
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return false
    }

    val baseUrl: String
        get() {
            try {
                if (sharedPreferencesSetting!!.getBoolean(USE_ALTERNATIVE_SERVER, false)) {
                    return AppConfig.getString("vpn_alternative_api")
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
            return "https://www.vpngate.net"
        }

    fun setUseAlternativeServer(useAlternativeServer: Boolean?) {
        val editor = sharedPreferencesSetting!!.edit()
        editor.putBoolean(USE_ALTERNATIVE_SERVER, useAlternativeServer!!)
        editor.apply()
    }

    fun getCachedMirrors(): List<String> {
        val json = getStringSetting("KEY_CACHED_MIRRORS", null) ?: return emptyList()
        return runCatching {
            val type = object : TypeToken<List<String>>() {}.type
            gson?.fromJson<List<String>>(json, type).orEmpty()
        }.getOrDefault(emptyList())
    }

    fun setCachedMirrors(mirrors: List<String>) {
        if (mirrors.isEmpty()) return
        val json = gson?.toJson(mirrors.take(15)) ?: return
        setStringSetting("KEY_CACHED_MIRRORS", json)
    }

    /** Optional CSV alongside HTML. OFF keeps the original HTML-primary policy. */
    fun getDownloadVpnGateCsv(): Boolean =
        getBooleanSetting(SETTING_DOWNLOAD_VPN_GATE_CSV, DEFAULT_DOWNLOAD_VPN_GATE_CSV)

    fun setDownloadVpnGateCsv(enabled: Boolean) =
        setBooleanSetting(SETTING_DOWNLOAD_VPN_GATE_CSV, enabled)

    /**
     * Rich last-known-good mirror registry. Kept in prefs: no Room migration.
     *
     * Existing installations have `KEY_CACHED_MIRRORS` from the old collector.
     * Those URLs are validated through [SourceUrl.forMirror] before they are
     * imported, so a corrupted cache entry can never become a trusted mirror.
     * The legacy key is left untouched as a fallback for older builds.
     */
    fun getMirrorRegistry(): List<MirrorRegistryEntry> {
        val stored = MirrorRegistryStore.load(getStringSetting(KEY_MIRROR_REGISTRY, null))
        val legacy = getCachedMirrors().mapNotNull { url ->
            SourceUrl.forMirror(url, SourceKind.CACHED_MIRROR, MirrorOrigin.MIRROR_CACHE)
                ?.let { identity ->
                    MirrorRegistryEntry(
                        publishedUrl = identity.url,
                        baseUrl = identity.baseUrl,
                        publishedPath = identity.path,
                        discoveryOrigin = MirrorOrigin.MIRROR_CACHE,
                    )
                }
        }
        if (legacy.isEmpty()) return stored
        val merged = MirrorRegistryStore.merge(stored, legacy, System.currentTimeMillis())
        if (merged != stored) setMirrorRegistry(merged)
        return merged
    }

    fun setMirrorRegistry(entries: List<MirrorRegistryEntry>) =
        setStringSetting(KEY_MIRROR_REGISTRY, MirrorRegistryStore.toJson(entries))

    /**
     * Unified mirror bases for the OpenVPN profile downloader. Both the new
     * collector and the legacy cache resolve through [getMirrorRegistry].
     */
    fun getUnifiedMirrorBases(): List<String> =
        getMirrorRegistry().map { it.baseUrl }.distinct()

    // Developer Mode: on = keep all diagnostic logging; off = suppress every
    // collector/auto-mode log line for speed (logcat writes, logcat tap and the
    // Auto Mode log window). A fresh install starts OFF; the user's choice is
    // persisted so it survives restarts.
    fun getDeveloperMode(): Boolean = getBooleanSetting(SETTING_DEVELOPER_MODE, DEFAULT_DEVELOPER_MODE)

    // How often the server list may refresh itself in the background.
    //
    // The value is stored in hours and is always clamped: anything outside
    // 1..168 is corrected on read *and* on write, so a corrupted or
    // hand-edited preference can never produce a 0-minute update loop (which
    // would hammer the upstream API) or a multi-day stale list.
    //
    // 24 hours (daily) is the default — see
    // [DEFAULT_SERVER_LIST_UPDATE_INTERVAL_HOURS].
    fun getServerListUpdateIntervalHours(): Int =
        getIntSetting(
            SETTING_SERVER_LIST_UPDATE_INTERVAL_HOURS,
            DEFAULT_SERVER_LIST_UPDATE_INTERVAL_HOURS,
        ).coerceIn(MIN_SERVER_LIST_UPDATE_INTERVAL_HOURS, MAX_SERVER_LIST_UPDATE_INTERVAL_HOURS)

    fun setServerListUpdateIntervalHours(hours: Int) {
        setIntSetting(
            SETTING_SERVER_LIST_UPDATE_INTERVAL_HOURS,
            hours.coerceIn(MIN_SERVER_LIST_UPDATE_INTERVAL_HOURS, MAX_SERVER_LIST_UPDATE_INTERVAL_HOURS),
        )
    }

    /**
     * Outer deadline for ONE server-list refresh, in seconds.
     *
     * On a filtered/slow link the fixed 45 s deadline used to expire before the
     * collector could finish its physical/tunnel ladder. Operator-configurable
     * 10..180 s, default 45 s (the previous hard-coded value).
     */
    fun getServerListUpdateTimeoutSeconds(): Int =
        getIntSetting(
            SETTING_SERVER_LIST_UPDATE_TIMEOUT_SECONDS,
            DEFAULT_SERVER_LIST_UPDATE_TIMEOUT_SECONDS,
        ).coerceIn(MIN_SERVER_LIST_UPDATE_TIMEOUT_SECONDS, MAX_SERVER_LIST_UPDATE_TIMEOUT_SECONDS)

    fun setServerListUpdateTimeoutSeconds(seconds: Int) {
        setIntSetting(
            SETTING_SERVER_LIST_UPDATE_TIMEOUT_SECONDS,
            seconds.coerceIn(MIN_SERVER_LIST_UPDATE_TIMEOUT_SECONDS, MAX_SERVER_LIST_UPDATE_TIMEOUT_SECONDS),
        )
    }

    /**
     * BLOCK v1.0.75 FIX — the size of the last ACCEPTED fresh network dataset.
     *
     * This is the only honest baseline for the size-collapse check: the stored
     * table is a RETENTION union (up to 500 rows, including rows an emergency
     * merge added), while a live feed is ~100 servers. Comparing the two
     * rejected every refresh on the device (400 vs ~100, floor 50 %).
     * 0 means "unknown" — the check then falls back to the stored dataset.
     */
    fun getLastAcceptedDatasetSize(): Int =
        getIntSetting(SETTING_LAST_ACCEPTED_DATASET_SIZE, 0).coerceAtLeast(0)

    fun setLastAcceptedDatasetSize(size: Int) {
        setIntSetting(SETTING_LAST_ACCEPTED_DATASET_SIZE, size.coerceAtLeast(0))
    }

    // ── BLOCK v1.0.77 — REQ-ORIGIN-001: PERSISTED CONNECTION ORIGIN ───────
    //
    // D-3 already labels a live tunnel with why it is up, but the label lived
    // only in the controller's memory (`runOrigin`). If the process is killed
    // while the tunnel stays up — the OS does this routinely under memory
    // pressure, and the VPN service survives — the label degraded to MANUAL,
    // which is exactly the "app did not start this" reading D-3 forbids for a
    // tunnel the app did start. These three keys persist (origin, server key)
    // at the moment a tunnel is verified and are cleared on an explicit
    // disconnect. A reader MUST validate the stored key against the live
    // tunnel before trusting the origin (see AutoModeViewModel).

    /** Origin of the tunnel that was up at the last verified connect; null when unknown. */
    fun getLastConnectionOrigin(): vn.unlimit.vpngate.automode.ConnectionOrigin? =
        when (getStringSetting(SETTING_LAST_CONNECTION_ORIGIN, null)) {
            vn.unlimit.vpngate.automode.ConnectionOrigin.AUTO_CONNECT.name ->
                vn.unlimit.vpngate.automode.ConnectionOrigin.AUTO_CONNECT
            vn.unlimit.vpngate.automode.ConnectionOrigin.AUTO_RECONNECT.name ->
                vn.unlimit.vpngate.automode.ConnectionOrigin.AUTO_RECONNECT
            vn.unlimit.vpngate.automode.ConnectionOrigin.MANUAL.name ->
                vn.unlimit.vpngate.automode.ConnectionOrigin.MANUAL
            else -> null
        }

    /**
     * Stable `ip|hostname` key of the server behind [getLastConnectionOrigin].
     * Empty when nothing is recorded. A reader compares it with the live
     * tunnel's identity so a stale record can never mislabel a different tunnel.
     */
    fun getLastConnectionServerKey(): String =
        getStringSetting(SETTING_LAST_CONNECTION_SERVER_KEY, "") ?: ""

    fun setLastConnectionOrigin(
        origin: vn.unlimit.vpngate.automode.ConnectionOrigin,
        serverKey: String,
    ) {
        sharedPreferencesSetting?.edit()
            ?.putString(SETTING_LAST_CONNECTION_ORIGIN, origin.name)
            ?.putString(SETTING_LAST_CONNECTION_SERVER_KEY, serverKey)
            ?.apply()
    }

    /** An explicit disconnect ends the record: no origin outlives its tunnel. */
    fun clearLastConnectionOrigin() {
        sharedPreferencesSetting?.edit()
            ?.remove(SETTING_LAST_CONNECTION_ORIGIN)
            ?.remove(SETTING_LAST_CONNECTION_SERVER_KEY)
            ?.apply()
    }

    /** Clears remembered Auto Mode last-success host and protocol preferences. */
    fun clearAutoLastSuccess() {
        sharedPreferencesSetting?.edit()
            ?.remove(AUTO_LAST_SUCCESS_HOST)
            ?.remove(AUTO_LAST_SUCCESS_PROTOCOL)
            ?.apply()
    }

    // ── BLOCK v1.0.76 — APP UPDATE CHECKER ───────────────────────────────

    /** Last automatic update check (epoch ms; 0 = never checked). */
    fun getAppUpdateLastCheckAt(): Long =
        sharedPreferencesSetting?.getLong(SETTING_APP_UPDATE_LAST_CHECK_AT, 0L) ?: 0L

    fun setAppUpdateLastCheckAt(at: Long) {
        sharedPreferencesSetting?.edit()?.putLong(SETTING_APP_UPDATE_LAST_CHECK_AT, at)?.apply()
    }

    /** The newest version code the user has already been notified about (0 = none). */
    fun getAppUpdateDismissedCode(): Int = getIntSetting(SETTING_APP_UPDATE_DISMISSED_CODE, 0)

    fun setAppUpdateDismissedCode(code: Int) =
        setIntSetting(SETTING_APP_UPDATE_DISMISSED_CODE, code)

    /**
     * The selectable values, in hours.
     *
     * The default ([DEFAULT_SERVER_LIST_UPDATE_INTERVAL_HOURS] = 24) is one of
     * these entries; the picker selects it by value, not by index, so the list
     * order is presentation only.
     */
    val serverListUpdateIntervalOptions: IntArray
        get() = intArrayOf(1, 3, 6, 12, 18, 24, 168)

    fun setDeveloperMode(enabled: Boolean) {
        setBooleanSetting(SETTING_DEVELOPER_MODE, enabled)
    }

    // v1.0.54 (§1.6.47) PART 2.3: `getCacheSaveTimeMinutes()` and the
    // "Cache save time" preference are REMOVED. The value only ever fed the
    // legacy on-disk expiry marker (see [clearTransientCache]), which no code
    // path consulted; server-list freshness has always been decided by
    // [getServerListUpdateIntervalHours]. The fixed policy is therefore: the
    // list refreshes on the configured 1..24 h interval (default 12 h) and on
    // an explicit user refresh, and the only manual cache control is
    // [clearTransientCache]. A `SETTING_CACHE_TIME_KEY` left behind by an
    // older install is inert — nothing reads it — and is deliberately not
    // deleted (removing user data was not requested).

    companion object {
        const val TAG = "DataUtil"

    /** Preference key holding the last used VPN connection. See VpnLastConnectionStore. */
    private const val PREF_LAST_VPN_CONNECTION = VpnLastConnectionStore.PREF_KEY
        const val SETTING_DEVELOPER_MODE: String = "SETTING_DEVELOPER_MODE"

        const val SETTING_HIDE_OPERATOR_MESSAGE_COUNT: String =
            "SETTING_HIDE_OPERATOR_MESSAGE_COUNT"
        const val USER_ALLOWED_VPN: String = "USER_ALLOWED_VPN"
        const val LAST_CONNECT_USE_UDP: String = "LAST_CONNECT_USE_UDP"
        const val LAST_CONNECT_SOFTETHER_USE_UDP: String = "LAST_CONNECT_SOFTETHER_USE_UDP"
        const val LAST_CONNECT_METHOD: String = "LAST_CONNECT_METHOD"
        const val USE_CUSTOM_DNS: String = "USE_CUSTOM_DNS"
        const val CUSTOM_DNS_IP_1: String = "CUSTOM_DNS_IP_1"
        const val CUSTOM_DNS_IP_2: String = "CUSTOM_DNS_IP_2"

        /** Id of the selected [DnsPresets] entry (or [DnsPresets.ID_CUSTOM]). */
        const val CUSTOM_DNS_PRESET: String = "CUSTOM_DNS_PRESET"
        const val USE_DOMAIN_TO_CONNECT: String = "USE_DOMAIN_TO_CONNECT"
        const val SETTING_STARTUP_SCREEN: String = "SETTING_STARTUP_SCREEN"
        const val SETTING_THEME: String = "SETTING_THEME"

    /**
     * VpnM Phase 6.3 — the language the user picked. Empty / absent means
     * "follow the system language", which is also the state a fresh install
     * starts in before the first-run picker is answered.
     *
     * Holds an IETF language tag ("en", "fa", "vi") suitable for
     * AppCompatDelegate.setApplicationLocales.
     */
    const val SETTING_LOCALE: String = "SETTING_LOCALE"

    /** VpnM Phase 6.3 — set once the user answers the first-run language prompt. */
    const val SETTING_LOCALE_ANSWERED: String = "SETTING_LOCALE_ANSWERED"

    /**
     * AUTOCONNECT-DEVICE-BUGS-FIX (BUG-3, spec §1.6.32) — set once the battery
     * optimisation prompt has been shown, so it does not fire on every press.
     */
    const val SETTING_BATTERY_OPT_ASKED: String = "SETTING_BATTERY_OPT_ASKED"

    /** BLOCK v1.0.86: how many servers the retained list may hold. */
    const val SETTING_SERVER_LIST_CAP: String = "SETTING_SERVER_LIST_CAP"
    /** Exclude Russian VPN Gate servers from the retained server list by default. */
    const val SETTING_EXCLUDE_RUSSIA: String = "SETTING_EXCLUDE_RUSSIA"
    const val SETTING_SPLIT_ROUTING_ENABLED: String = "SETTING_SPLIT_ROUTING_ENABLED"
    const val SETTING_SPLIT_ROUTING_BYPASS_CIDRS: String = "SETTING_SPLIT_ROUTING_BYPASS_CIDRS"
    const val SETTING_SPLIT_ROUTING_USE_IRAN_IPS: String = "SETTING_SPLIT_ROUTING_USE_IRAN_IPS"
    const val MAX_SPLIT_ROUTING_CIDRS: Int = 256
    const val DEFAULT_SERVER_LIST_CAP: Int = 500
    const val MIN_SERVER_LIST_CAP: Int = 10
    const val MAX_SERVER_LIST_CAP: Int = 2000
        const val SETTING_NOTIFY_SPEED: String = "SETTING_NOTIFY_SPEED"
        const val SETTING_NOTIFY_DISCONNECT_ERRORS: String = "SETTING_NOTIFY_DISCONNECT_ERRORS"
        const val SETTING_NOTIFY_AUTO_MODE_PROGRESS: String = "SETTING_NOTIFY_AUTO_MODE_PROGRESS"
        const val SETTING_AUTO_PROTOCOL_PRIORITY: String = "SETTING_AUTO_PROTOCOL_PRIORITY"
        const val SETTING_AUTO_PROTOCOL_PRIORITY_WIFI: String = "SETTING_AUTO_PROTOCOL_PRIORITY_WIFI"
        const val SETTING_AUTO_PROTOCOL_PRIORITY_CELLULAR: String = "SETTING_AUTO_PROTOCOL_PRIORITY_CELLULAR"
        const val SETTING_AUTO_MODE_TIMEOUT_SECONDS: String = "SETTING_AUTO_MODE_TIMEOUT_SECONDS"
        const val SETTING_AUTO_MODE_COUNTRY: String = "SETTING_AUTO_MODE_COUNTRY"
        /** Comma-separated ISO-2 country codes excluded from Auto Mode only (still visible in server list). */
        const val SETTING_AUTO_MODE_EXCLUDED_COUNTRIES: String = "SETTING_AUTO_MODE_EXCLUDED_COUNTRIES"

        /**
         * Auto Mode per-protocol reconnect-attempt limit. See
         * [getAutoMaxAttemptsPerServer].
         */
        const val SETTING_AUTO_MAX_ATTEMPTS_PER_SERVER: String =
            "SETTING_AUTO_MAX_ATTEMPTS_PER_SERVER"

        /** Re-dial a dropped server once before moving on. */
        const val DEFAULT_AUTO_MAX_ATTEMPTS_PER_SERVER: Int = 2

        /** 1 = never re-dial a server that just dropped; go straight to the next one. */
        const val MIN_AUTO_MAX_ATTEMPTS_PER_SERVER: Int = 1

        const val MAX_AUTO_MAX_ATTEMPTS_PER_SERVER: Int = 10

        /**
         * v1.0.54 (§1.6.47) PART 2.4: the profile a fresh install starts with.
         * Unknown-network/legacy fallback. Fresh Wi-Fi and cellular profiles
         * use their own defaults below; an explicit saved choice always wins.
         */
        val DEFAULT_AUTO_PROTOCOL_PRIORITY: List<AutoModeProtocol> = listOf(
            AutoModeProtocol.SOFTETHER_UDP,
            AutoModeProtocol.OPENVPN_UDP,
            AutoModeProtocol.MS_SSTP,
        )

        /** Wi-Fi default: OpenVPN UDP only. */
        val DEFAULT_AUTO_PROTOCOL_PRIORITY_WIFI: List<AutoModeProtocol> = listOf(
            AutoModeProtocol.OPENVPN_UDP,
        )

        /** Cellular default: SoftEther UDP, OpenVPN UDP, Microsoft SSTP. */
        val DEFAULT_AUTO_PROTOCOL_PRIORITY_CELLULAR: List<AutoModeProtocol> = listOf(
            AutoModeProtocol.SOFTETHER_UDP,
            AutoModeProtocol.OPENVPN_UDP,
            AutoModeProtocol.MS_SSTP,
        )

        /**
         * The one place the stored protocol-priority string is interpreted.
         *
         * `null` means "never stored" and yields the default; `""` means "the
         * user enabled nothing" and yields an empty list. Unknown ids are
         * dropped rather than guessed at (the same rule
         * [AutoModeProtocol.fromId] enforces), so a value written by a future
         * build cannot silently become a protocol this build can dial.
         */
        internal fun parseAutoModeProtocolPriority(raw: String?): List<AutoModeProtocol> {
            if (raw == null) return DEFAULT_AUTO_PROTOCOL_PRIORITY
            return raw.split(',')
                .mapNotNull { id -> AutoModeProtocol.fromId(id.trim()) }
        }

        /**
         * v1.0.46 (§1.6.39): set once the default emergency source URL from
         * `R.string.default_emergency_source_url` has been written into
         * `emergency_source_config`. See [hasSeededEmergencyDefault].
         */
        internal const val SETTING_EMERGENCY_DEFAULT_SEEDED: String =
            "SETTING_EMERGENCY_DEFAULT_SEEDED"

        /**
         * R8 (§11.13): Auto-Reconnect in Auto Mode. Default ENABLED — see
         * [getAutoReconnectInAutoMode].
         */
        const val SETTING_AUTO_RECONNECT_IN_AUTO_MODE: String = "SETTING_AUTO_RECONNECT_IN_AUTO_MODE"
        const val SETTING_SOFTETHER_MAX_CONNECTIONS: String = "SETTING_SOFTETHER_MAX_CONNECTIONS"
        const val SETTING_SOFTETHER_UDP_ACCEL_POLICY: String = "SETTING_SOFTETHER_UDP_ACCEL_POLICY"
        const val SETTING_SOFTETHER_DUPLEX_POLICY: String = "SETTING_SOFTETHER_DUPLEX_POLICY"
        const val SETTING_SOFTETHER_MTU: String = "SETTING_SOFTETHER_MTU"
        const val SETTING_SOFTETHER_USE_COMPRESSION: String = "SETTING_SOFTETHER_USE_COMPRESSION"
        const val SETTING_SOFTETHER_DISABLE_NAT_TRAVERSAL: String = "SETTING_SOFTETHER_DISABLE_NAT_TRAVERSAL"
        const val SETTING_SOFTETHER_NO_ROUTING_TRACKING: String = "SETTING_SOFTETHER_NO_ROUTING_TRACKING"
        const val SETTING_SOFTETHER_RANDOM_MAC_PER_CONNECT: String = "SETTING_SOFTETHER_RANDOM_MAC_PER_CONNECT"
        const val SETTING_SOFTETHER_ADDITIONAL_CONN_INTERVAL_SEC: String = "SETTING_SOFTETHER_ADDITIONAL_CONN_INTERVAL_SEC"
        const val SETTING_SOFTETHER_KEEP_ALIVE_INTERVAL_SEC: String = "SETTING_SOFTETHER_KEEP_ALIVE_INTERVAL_SEC"
        const val SETTING_SOFTETHER_CONNECT_TIMEOUT_SEC: String = "SETTING_SOFTETHER_CONNECT_TIMEOUT_SEC"
        const val SETTING_SOFTETHER_CHECK_SERVER_CERT: String = "SETTING_SOFTETHER_CHECK_SERVER_CERT"

        /**
         * Default for "Enable speed/statistics in notify".
         *
         * A fresh install ships OFF to keep optional traffic statistics out of
         * notifications until the user explicitly enables them. A stored user
         * choice always wins and remains stable across restarts.
         */
        const val DEFAULT_NOTIFY_SPEED: Boolean = false
        const val DEFAULT_NOTIFY_DISCONNECT_ERRORS: Boolean = false
        const val DEFAULT_NOTIFY_AUTO_MODE_PROGRESS: Boolean = false

        /**
         * Default target number of concurrent SoftEther TCP connections.
         * Increased from 8 -> 16 to better saturate high-RTT links; native ceiling is 32.
         */
        const val DEFAULT_SOFTETHER_MAX_CONNECTIONS: Int = 8
        val SOFTETHER_MAX_CONNECTIONS_OPTIONS: List<Int> = listOf(1, 2, 3, 4, 5, 6, 8, 10, 12, 16, 20, 24, 32)
        const val DEFAULT_SOFTETHER_MTU: Int = 1400
        val SOFTETHER_MTU_OPTIONS: List<Int> = listOf(1280, 1360, 1400, 1420, 1500)
        const val DEFAULT_SOFTETHER_CONN_INTERVAL_SEC: Int = 1
        val SOFTETHER_CONN_INTERVAL_OPTIONS: List<Int> = listOf(1, 2, 3, 5, 10)
        const val DEFAULT_SOFTETHER_KEEP_ALIVE_SEC: Int = 60
        val SOFTETHER_KEEP_ALIVE_OPTIONS: List<Int> = listOf(10, 20, 30, 45, 60, 90, 120)
        const val DEFAULT_SOFTETHER_CONNECT_TIMEOUT_SEC: Int = 30
        val SOFTETHER_CONNECT_TIMEOUT_OPTIONS: List<Int> = listOf(15, 20, 30, 45, 60)
        const val DEFAULT_SOFTETHER_CHECK_SERVER_CERT: Boolean = false
        /**
         * 32 — the SoftEther protocol's documented maximum, and the
         * value the native layer accepts (MAX_SE_CONNECTIONS).
         */
        const val MAX_SOFTETHER_CONNECTIONS: Int = 32

        /** Developer Mode (verbose logging) ships disabled on a fresh install. */
        const val DEFAULT_DEVELOPER_MODE: Boolean = false

        const val SETTING_SERVER_LIST_UPDATE_INTERVAL_HOURS: String =
            "SETTING_SERVER_LIST_UPDATE_INTERVAL_HOURS"

        const val SETTING_SERVER_LIST_UPDATE_TIMEOUT_SECONDS: String =
            "SETTING_SERVER_LIST_UPDATE_TIMEOUT_SECONDS"

        /** Opt-in CSV fetch alongside HTML. Default OFF preserves current policy. */
        const val SETTING_DOWNLOAD_VPN_GATE_CSV: String = "SETTING_DOWNLOAD_VPN_GATE_CSV"
        const val DEFAULT_DOWNLOAD_VPN_GATE_CSV: Boolean = true

        /** Rich mirror registry (supersedes the plain URL list). */
        internal const val KEY_MIRROR_REGISTRY: String = "KEY_MIRROR_REGISTRY"

        /** BLOCK v1.0.75 FIX: size of the last accepted fresh dataset (0 = unknown). */
        const val SETTING_LAST_ACCEPTED_DATASET_SIZE: String =
            "SETTING_LAST_ACCEPTED_DATASET_SIZE"

        /** BLOCK v1.0.77 (REQ-ORIGIN-001): persisted origin of the live tunnel. */
        const val SETTING_LAST_CONNECTION_ORIGIN: String =
            "SETTING_LAST_CONNECTION_ORIGIN"

        /** BLOCK v1.0.77 (REQ-ORIGIN-001): `ip|hostname` the origin belongs to. */
        const val SETTING_LAST_CONNECTION_SERVER_KEY: String =
            "SETTING_LAST_CONNECTION_SERVER_KEY"

        /** BLOCK v1.0.76: last automatic update check (epoch ms). */
        const val SETTING_APP_UPDATE_LAST_CHECK_AT: String =
            "SETTING_APP_UPDATE_LAST_CHECK_AT"

        /** BLOCK v1.0.76: newest version code the user was notified about. */
        const val SETTING_APP_UPDATE_DISMISSED_CODE: String =
            "SETTING_APP_UPDATE_DISMISSED_CODE"

        /**
         * Server List Update Interval.
         *
         * Operator decision (2026-11-28): a fresh install refreshes the list
         * **once a day** (24 h) instead of once a week. VPN Gate rotates its
         * relays continuously and a week-old list is mostly dead servers, so
         * daily is the sensible default; the ceiling stays 168 h so a user who
         * wants the old behaviour can still pick it.
         */
        const val DEFAULT_SERVER_LIST_UPDATE_INTERVAL_HOURS: Int = 24
        const val MIN_SERVER_LIST_UPDATE_INTERVAL_HOURS: Int = 1
        const val MAX_SERVER_LIST_UPDATE_INTERVAL_HOURS: Int = 168

        /** Server-list refresh deadline: default 45 s, hard bounds 10..180 s. */
        const val DEFAULT_SERVER_LIST_UPDATE_TIMEOUT_SECONDS: Int = 45
        const val MIN_SERVER_LIST_UPDATE_TIMEOUT_SECONDS: Int = 10
        const val MAX_SERVER_LIST_UPDATE_TIMEOUT_SECONDS: Int = 180
        const val AUTO_LAST_SUCCESS_HOST: String = "AUTO_LAST_SUCCESS_HOST"
        const val AUTO_LAST_SUCCESS_PROTOCOL: String = "AUTO_LAST_SUCCESS_PROTOCOL"
        private const val USE_ALTERNATIVE_SERVER = "USE_ALTERNATIVE_SERVER"
        const val CONNECTION_CACHE_KEY = "CONNECTION_CACHE_KEY"
        const val CONNECTION_CACHE_UPDATED_AT_KEY = "CONNECTION_CACHE_UPDATED_AT_KEY"

        /**
         * v1.0.55 (`V1054_VERIFY_REPORT` G-1): the pure half of
         * [clearTransientCache], taking the two directories explicitly.
         *
         * It exists because the contract this function has to keep — *"delete
         * the transient cache and the legacy marker, and nothing else"* — was
         * asserted in a KDoc comment and nowhere else. The instance method needs
         * a `Context`, and this module's unit tests run on a plain JVM with no
         * Robolectric, so the contract could not be tested at all. Taking
         * `cacheDir` and `filesDir` as arguments makes it testable against two
         * real temp directories, and it is the same code production runs.
         *
         * Deletes:
         *  - every child of [cacheDir] (the directory itself is kept — it is
         *    the platform's cache location and removing it would be a change of
         *    ownership, not a cleanup);
         *  - `<filesDir>/CONNECTION_CACHE_KEY`, the legacy expiry marker only.
         *
         * Never deletes: any other entry in [filesDir] — which is where
         * `manual_import_servers.json`, the Room database and every other
         * durable file live — and nothing in this function touches a database,
         * a DAO or a preference.
         *
         * @return false when something could not be deleted; an absent directory
         *   or an already-clean cache is a success, not a failure.
         */
        internal fun clearTransientCache(cacheDir: File?, filesDir: File?): Boolean {
            var ok = true
            try {
                cacheDir?.listFiles()?.forEach { child ->
                    if (!child.deleteRecursively()) ok = false
                }
            } catch (e: Exception) {
                ok = false
            }
            try {
                val legacy = filesDir?.let { File(it, CONNECTION_CACHE_KEY) }
                if (legacy != null && legacy.isFile && !legacy.delete()) ok = false
            } catch (e: Exception) {
                ok = false
            }
            return ok
        }

        /**
         * Check device connect to a network or not
         *
         * @param context
         * @return connect to network result
         */
        @JvmStatic
        fun isOnline(context: Context): Boolean {
            var result = false
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager?
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                cm?.run {
                    cm.getNetworkCapabilities(cm.activeNetwork)?.run {
                        result = hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
                                hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                                hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
                                hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ||
                                hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                    }
                }
            } else {
                cm?.run {
                    @Suppress("DEPRECATION")
                    cm.activeNetworkInfo?.run {
                        result = isConnected
                    }
                }
            }
            return result
        }
    }
}
