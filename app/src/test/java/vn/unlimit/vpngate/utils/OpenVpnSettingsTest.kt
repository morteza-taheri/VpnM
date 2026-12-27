package vn.unlimit.vpngate.utils

import android.content.SharedPreferences
import de.blinkt.openvpn.VpnProfile
import de.blinkt.openvpn.core.Connection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import vn.unlimit.vpngate.App

class OpenVpnSettingsTest {

    private fun newPrefs(): SharedPreferences = OpenVpnFakeSharedPreferences()

    private fun baseProfile(): VpnProfile = VpnProfile("test-ovpn").apply {
        mTunMtu = 1450
        mMssFix = 1380
        mNobind = true
        mPersistTun = true
        mUseLzo = false
        mUseIPv6 = true
        mUseDefaultRoutev6 = true
        mBlockUnusedAddressFamilies = false
        mAllowLocalLAN = false
        mExpectTLSCert = true
        mCheckRemoteCN = true
        mCompatMode = 0
        mConnections = arrayOf(
            Connection().apply {
                mServerName = "vpn.example.opengw.net"
                mServerPort = "1194"
                mUseUdp = true
                mUseCustomConfig = true
                mCustomConfiguration = "fragment 1300\npull-filter ignore foo"
            },
        )
    }

    @Test
    fun softEtherCheckServerCertDefaultsToFalseAndResetsToFalse() {
        val prefs = newPrefs()
        val dataUtil = DataUtil(prefs)

        // The default is verified through the public DataUtil getter below.
        assertFalse(dataUtil.getSoftEtherCheckServerCert())

        dataUtil.setSoftEtherCheckServerCert(true)
        assertTrue(dataUtil.getSoftEtherCheckServerCert())

        dataUtil.resetSoftEtherDefaults()
        assertFalse(dataUtil.getSoftEtherCheckServerCert())
    }

    @Test
    fun defaultOpenVpnSettingsPreserveParsedProfileAndApplyCompat24x() {
        val dataUtil = DataUtil(newPrefs())
        val profile = baseProfile()

        OpenVpnSettings.applyToProfile(dataUtil, profile, useUdp = true)

        assertEquals(1450, profile.mTunMtu)
        assertEquals(1380, profile.mMssFix)
        assertTrue(profile.mNobind)
        assertTrue(profile.mPersistTun)
        assertFalse(profile.mUseLzo)
        assertTrue(profile.mUseIPv6)
        assertTrue(profile.mUseDefaultRoutev6)
        assertTrue(profile.mBlockUnusedAddressFamilies)
        assertEquals(App.VPN_PROFILE_COMPAT_MODE_24X, profile.mCompatMode)
        assertFalse(profile.mExpectTLSCert)
        assertFalse(profile.mCheckRemoteCN)
        assertFalse(profile.mUseLegacyProvider)
    }

    @Test
    fun udpVsTcpTransportDirectivesAreAppliedSafelyWithoutProtocolMismatch() {
        val prefs = newPrefs()
        val dataUtil = DataUtil(prefs)
        OpenVpnSettings.setTunMtu(dataUtil, 1360)
        OpenVpnSettings.setMssFix(dataUtil, 0)
        OpenVpnSettings.setUdpFragment(dataUtil, 1280)
        OpenVpnSettings.setSocketBufferPreset(dataUtil, OpenVpnSettings.SOCKET_BUFFER_512KB)
        OpenVpnSettings.setTcpNoDelay(dataUtil, true)
        OpenVpnSettings.setFastIo(dataUtil, true)

        val udpProfile = baseProfile()
        OpenVpnSettings.applyToProfile(dataUtil, udpProfile, useUdp = true)
        assertEquals(1360, udpProfile.mTunMtu)
        assertEquals(0, udpProfile.mMssFix)
        val udpOpts = udpProfile.mCustomConfigOptions.orEmpty()
        assertTrue(udpOpts.contains("sndbuf 524288"))
        assertTrue(udpOpts.contains("rcvbuf 524288"))
        assertTrue(udpOpts.contains("fragment 1280"))
        assertTrue(udpOpts.contains("fast-io"))
        assertFalse(udpOpts.contains("tcp-nodelay"))
        val connCustom = udpProfile.mConnections[0].mCustomConfiguration.orEmpty()
        assertFalse("profile connection fragment must be stripped", connCustom.contains("fragment 1300"))
        assertTrue(connCustom.contains("pull-filter ignore foo"))

        val tcpProfile = baseProfile()
        OpenVpnSettings.applyToProfile(dataUtil, tcpProfile, useUdp = false)
        val tcpOpts = tcpProfile.mCustomConfigOptions.orEmpty()
        assertFalse(tcpOpts.contains("fragment 1280"))
        assertFalse(tcpOpts.contains("fast-io"))
        assertTrue(tcpOpts.contains("tcp-nodelay"))
    }

    @Test
    fun legacyCipherPresetAutoEnablesLegacyProviderAndAppliesTlsCompatSettings() {
        val prefs = newPrefs()
        val dataUtil = DataUtil(prefs)
        OpenVpnSettings.setCompatMode(dataUtil, OpenVpnSettings.COMPAT_26X)
        OpenVpnSettings.setDataCiphersPreset(dataUtil, OpenVpnSettings.DATA_CIPHERS_LEGACY_CBC)
        OpenVpnSettings.setTlsCertProfile(dataUtil, "legacy")
        OpenVpnSettings.setServerCertVerifyMode(dataUtil, OpenVpnSettings.SERVER_CERT_VERIFY_DISABLE)
        OpenVpnSettings.setConnectTimeoutSec(dataUtil, 45)
        OpenVpnSettings.setCustomDirectives(dataUtil, "reneg-sec 0\n# comment\nmute-replay-warnings")

        val profile = baseProfile()
        OpenVpnSettings.applyToProfile(dataUtil, profile, useUdp = false)

        assertEquals(20600, profile.mCompatMode)
        assertEquals("AES-256-CBC:AES-128-CBC:BF-CBC", profile.mDataCiphers)
        assertTrue(profile.mUseLegacyProvider)
        assertEquals("legacy", profile.mTlSCertProfile)
        assertFalse(profile.mExpectTLSCert)
        assertFalse(profile.mCheckRemoteCN)
        assertEquals(45, profile.mConnections[0].mConnectTimeout)
        val opts = profile.mCustomConfigOptions.orEmpty()
        assertTrue(opts.contains("reneg-sec 0"))
        assertTrue(opts.contains("mute-replay-warnings"))
        assertFalse(opts.contains("# comment"))
    }

    @Test
    fun resetDefaultsRestoresInitialState() {
        val prefs = newPrefs()
        val dataUtil = DataUtil(prefs)
        OpenVpnSettings.setTunMtu(dataUtil, 1280)
        OpenVpnSettings.setSocketBufferPreset(dataUtil, OpenVpnSettings.SOCKET_BUFFER_1MB)
        OpenVpnSettings.setFastIo(dataUtil, true)
        OpenVpnSettings.setCompatMode(dataUtil, OpenVpnSettings.COMPAT_PROFILE)
        OpenVpnSettings.setCustomDirectives(dataUtil, "reneg-sec 0")

        val reset = OpenVpnSettings.resetDefaults(dataUtil)
        assertEquals(OpenVpnSettings.DEFAULT_TUN_MTU, reset.tunMtu)
        assertEquals(OpenVpnSettings.SOCKET_BUFFER_PROFILE, reset.socketBufferPreset)
        assertFalse(reset.fastIo)
        assertEquals(OpenVpnSettings.DEFAULT_COMPAT_MODE, reset.compatMode)
        assertEquals("", reset.customDirectives)
    }
}

private class OpenVpnFakeSharedPreferences : SharedPreferences {
    private val values = LinkedHashMap<String, Any?>()

    override fun getAll(): MutableMap<String, *> = LinkedHashMap(values)
    override fun getString(key: String, defValue: String?): String? = values[key] as? String ?: defValue
    override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? =
        @Suppress("UNCHECKED_CAST")
        (values[key] as? MutableSet<String>) ?: defValues

    override fun getInt(key: String, defValue: Int): Int = values[key] as? Int ?: defValue
    override fun getLong(key: String, defValue: Long): Long = values[key] as? Long ?: defValue
    override fun getFloat(key: String, defValue: Float): Float = values[key] as? Float ?: defValue
    override fun getBoolean(key: String, defValue: Boolean): Boolean = values[key] as? Boolean ?: defValue
    override fun contains(key: String?): Boolean = values.containsKey(key)
    override fun edit(): SharedPreferences.Editor = OpenVpnFakeEditor(values)
    override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
}

private class OpenVpnFakeEditor(
    private val values: MutableMap<String, Any?>,
) : SharedPreferences.Editor {
    private val pending = LinkedHashMap<String, Any?>()
    private val removed = HashSet<String>()
    private var cleared = false

    override fun putString(key: String, value: String?): SharedPreferences.Editor {
        pending[key] = value
        return this
    }

    override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor {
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
