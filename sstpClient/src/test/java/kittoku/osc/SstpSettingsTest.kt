package kittoku.osc

import android.content.SharedPreferences
import kittoku.osc.preference.DEFAULT_BOOLEAN_MAP
import kittoku.osc.preference.DEFAULT_INT_MAP
import kittoku.osc.preference.OscPrefKey
import kittoku.osc.preference.SstpSettings
import kittoku.osc.preference.checkPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SstpSettingsTest {

    @Test
    fun sslVerifyAndTcpNoDelayDefaultToTrue() {
        assertEquals(true, DEFAULT_BOOLEAN_MAP[OscPrefKey.SSL_DO_VERIFY])
        assertEquals(true, DEFAULT_BOOLEAN_MAP[OscPrefKey.SSL_TCP_NODELAY])
        assertEquals(10, DEFAULT_INT_MAP[OscPrefKey.SSL_CONNECT_TIMEOUT_SEC])
        assertEquals(20, DEFAULT_INT_MAP[OscPrefKey.PPP_ECHO_INTERVAL_SEC])
    }

    @Test
    fun newPrefKeysAreAppendedAfterHomeHostnameIp() {
        assertTrue(OscPrefKey.SSL_TCP_NODELAY.ordinal > OscPrefKey.HOME_HOSTNAME_IP.ordinal)
        assertTrue(OscPrefKey.SSL_CONNECT_TIMEOUT_SEC.ordinal > OscPrefKey.SSL_TCP_NODELAY.ordinal)
        assertTrue(OscPrefKey.PPP_ECHO_INTERVAL_SEC.ordinal > OscPrefKey.SSL_CONNECT_TIMEOUT_SEC.ordinal)
    }

    @Test
    fun optionLaddersContainRecommendedDefaults() {
        assertTrue(SstpSettings.MTU_OPTIONS.contains(SstpSettings.DEFAULT_MTU_VALUE))
        assertTrue(SstpSettings.MRU_OPTIONS.contains(SstpSettings.DEFAULT_MRU_VALUE))
        assertTrue(SstpSettings.CONNECT_TIMEOUT_OPTIONS.contains(SstpSettings.DEFAULT_CONNECT_TIMEOUT_SEC))
        assertTrue(SstpSettings.ECHO_INTERVAL_OPTIONS.contains(SstpSettings.DEFAULT_ECHO_INTERVAL_SEC))
        assertTrue(SstpSettings.AUTH_TIMEOUT_OPTIONS.contains(SstpSettings.DEFAULT_AUTH_TIMEOUT_SEC))
        assertTrue(SstpSettings.RECONNECT_COUNT_OPTIONS.contains(SstpSettings.DEFAULT_RECONNECT_COUNT))
        assertTrue(SstpSettings.RECONNECT_INTERVAL_OPTIONS.contains(SstpSettings.DEFAULT_RECONNECT_INTERVAL_SEC))
    }

    @Test
    fun loadReadsDefaultsSecurelyAndCheckPreferencesValidatesBounds() {
        val prefs = InMemoryPrefs().apply {
            putString(OscPrefKey.HOME_HOSTNAME.name, "vpn.example.opengw.net")
        }
        val loaded = SstpSettings.load(prefs)
        assertTrue(loaded.sslVerify)
        assertTrue(loaded.tcpNoDelay)
        assertEquals(1500, loaded.mtu)
        assertEquals(1500, loaded.mru)
        assertEquals(10, loaded.connectTimeoutSec)
        assertEquals(20, loaded.echoIntervalSec)
        assertNull(checkPreferences(prefs))

        prefs.putString(OscPrefKey.SSL_CONNECT_TIMEOUT_SEC.name, "2")
        assertNotNull(checkPreferences(prefs))

        prefs.putString(OscPrefKey.SSL_CONNECT_TIMEOUT_SEC.name, "15")
        prefs.putString(OscPrefKey.PPP_ECHO_INTERVAL_SEC.name, "200")
        assertNotNull(checkPreferences(prefs))

        prefs.putString(OscPrefKey.PPP_ECHO_INTERVAL_SEC.name, "30")
        assertNull(checkPreferences(prefs))
    }

    private class InMemoryPrefs : SharedPreferences {
        private val data = mutableMapOf<String, Any?>()

        fun putString(key: String, value: String) {
            data[key] = value
        }

        override fun getAll(): MutableMap<String, *> = data.toMutableMap()
        override fun getString(key: String, defValue: String?): String? = (data[key] as? String) ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String, defValue: Int): Int = (data[key] as? Int) ?: defValue
        override fun getLong(key: String, defValue: Long): Long = (data[key] as? Long) ?: defValue
        override fun getFloat(key: String, defValue: Float): Float = (data[key] as? Float) ?: defValue
        override fun getBoolean(key: String, defValue: Boolean): Boolean = (data[key] as? Boolean) ?: defValue
        override fun contains(key: String): Boolean = data.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            private var clearAll = false

            override fun putString(key: String, value: String?): SharedPreferences.Editor {
                pending[key] = value
                return this
            }

            override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor {
                pending[key] = values?.toSet()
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
                pending[key] = null
                return this
            }

            override fun clear(): SharedPreferences.Editor {
                clearAll = true
                return this
            }

            override fun commit(): Boolean {
                apply()
                return true
            }

            override fun apply() {
                if (clearAll) data.clear()
                for ((k, v) in pending) {
                    if (v == null) data.remove(k) else data[k] = v
                }
            }
        }
    }
}
