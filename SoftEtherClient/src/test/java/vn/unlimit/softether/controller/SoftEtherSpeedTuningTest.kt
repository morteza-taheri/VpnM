package vn.unlimit.softether.controller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import vn.unlimit.softether.model.ConnectionConfig
import vn.unlimit.softether.model.UdpAccelerationPolicy

class SoftEtherSpeedTuningTest {

    @Test
    fun connectionConfigDefaultsFavorThroughput() {
        val cfg = ConnectionConfig(
            serverHost = "vpn.example.opengw.net",
            serverPort = 443,
            username = "vpn",
            password = "vpn",
        )
        assertEquals(16, cfg.maxConnections)
        assertEquals(1400, cfg.mtu)
        assertEquals(UdpAccelerationPolicy.AUTO, cfg.udpAccelerationPolicy)
        assertNull(cfg.fullDuplex)
        assertFalse(cfg.useCompression)
        assertFalse(cfg.disableNatTraversal)
        assertTrue(cfg.noRoutingTracking)
        assertFalse(cfg.randomMacPerConnect)
        assertEquals(1, cfg.additionalConnectionIntervalSec)
        assertFalse(cfg.checkServerCert)
    }

    @Test
    fun applyTuningOptionsMapsAllFieldsAndKeepsEncryptionOn() {
        val se = org.softether.android.SeConfig()
        val cfg = ConnectionConfig(
            serverHost = "vpn.example.opengw.net",
            serverPort = 443,
            username = "vpn",
            password = "vpn",
            maxConnections = 24,
            udpAccelerationPolicy = UdpAccelerationPolicy.OFF,
            useCompression = true,
            disableNatTraversal = true,
            noRoutingTracking = false,
            randomMacPerConnect = false,
            additionalConnectionIntervalSec = 5,
        )
        OfficialSoftEtherEngine.applyTuningOptions(se, cfg, fullDuplex = false)
        assertTrue("TLS encryption must always stay enabled", se.encrypt)
        assertEquals(24, se.maxConnection)
        assertTrue(se.halfConnection)
        assertTrue(se.noUdpAcceleration)
        assertTrue(se.compress)
        assertTrue(se.disableNatTraversal)
        assertFalse(se.noRoutingTracking)
        assertFalse(se.randomMacPerConnect)
        assertEquals(5, se.additionalConnectionInterval)
        assertEquals(
            OfficialSoftEtherEngine.deriveStableMac(cfg.serverHost, cfg.serverPort),
            se.macAddress,
        )
    }

    @Test
    fun applyTuningOptionsGeneratesLocallyAdministeredRandomMacWhenEnabled() {
        val se = org.softether.android.SeConfig()
        val cfg = ConnectionConfig(
            serverHost = "vpn.example.opengw.net",
            serverPort = 443,
            username = "vpn",
            password = "vpn",
            randomMacPerConnect = true,
            additionalConnectionIntervalSec = 99,
        )
        OfficialSoftEtherEngine.applyTuningOptions(se, cfg, fullDuplex = true)
        assertTrue(se.randomMacPerConnect)
        assertTrue(se.macAddress.startsWith("5E:"))
        assertEquals(17, se.macAddress.length)
        assertEquals(30, se.additionalConnectionInterval)
        assertFalse(se.halfConnection)
    }

    @Test
    fun autoUdpPolicyRequestsAccelerationEvenOnTcpOnlyServers() {
        val tcpOnlyCfg = ConnectionConfig(
            serverHost = "vpn.example.opengw.net",
            serverPort = 443,
            username = "vpn",
            password = "vpn",
            useTcp = true,
            useUdp = false,
            udpPort = 0,
            udpOnly = false,
            udpAccelerationPolicy = UdpAccelerationPolicy.AUTO,
        )
        assertTrue(OfficialSoftEtherEngine.shouldEnableUdpAcceleration(tcpOnlyCfg))
    }

    @Test
    fun advertisedOnlyUdpPolicyRespectsServerCapability() {
        val withoutUdp = ConnectionConfig(
            serverHost = "vpn.example.opengw.net",
            serverPort = 443,
            username = "vpn",
            password = "vpn",
            useTcp = true,
            useUdp = false,
            udpPort = 0,
            udpOnly = false,
            udpAccelerationPolicy = UdpAccelerationPolicy.ONLY_ADVERTISED_UDP,
        )
        assertFalse(OfficialSoftEtherEngine.shouldEnableUdpAcceleration(withoutUdp))

        val withUdpPort = withoutUdp.copy(udpPort = 4500)
        assertTrue(OfficialSoftEtherEngine.shouldEnableUdpAcceleration(withUdpPort))

        val withUseUdp = withoutUdp.copy(useUdp = true)
        assertTrue(OfficialSoftEtherEngine.shouldEnableUdpAcceleration(withUseUdp))
    }

    @Test
    fun offUdpPolicyAlwaysDisablesAcceleration() {
        val cfg = ConnectionConfig(
            serverHost = "vpn.example.opengw.net",
            serverPort = 443,
            username = "vpn",
            password = "vpn",
            useUdp = true,
            udpPort = 4500,
            udpOnly = true,
            udpAccelerationPolicy = UdpAccelerationPolicy.OFF,
        )
        assertFalse(OfficialSoftEtherEngine.shouldEnableUdpAcceleration(cfg))
    }

    @Test
    fun telemetryParserLeavesUnreportedFieldsNullAndParsesSelfDescribingTokens() {
        val cfg = ConnectionConfig(
            serverHost = "vpn.example.opengw.net",
            serverPort = 443,
            username = "vpn",
            password = "vpn",
            maxConnections = 16,
            mtu = 1400,
        )
        val opaque = OfficialSoftEtherEngine.parseRuntimeTelemetry(
            connInfo = arrayOf("vpn.example.opengw.net", "443", "vpngate", "AES256", "TLS1.3", "ok", "deadbeef"),
            config = cfg,
            fullDuplexApplied = true,
            engineName = "SoftEther 5.2",
        )
        assertNull(opaque.udpAccelActive)
        assertNull(opaque.activeConnections)
        assertEquals(16, opaque.requestedConnections)
        assertEquals(true, opaque.fullDuplexApplied)
        assertEquals(1400, opaque.effectiveMtu)

        val selfDescribing = OfficialSoftEtherEngine.parseRuntimeTelemetry(
            connInfo = arrayOf("udp_accel=active", "connections=12"),
            config = cfg,
            fullDuplexApplied = true,
            engineName = "SoftEther 5.2",
        )
        assertEquals(true, selfDescribing.udpAccelActive)
        assertEquals(12, selfDescribing.activeConnections)
    }

    @Test
    fun tlsCertificateVerificationDefaultsToDisabledAndPropagates() {
        val defaultSe = org.softether.android.SeConfig()
        assertFalse(defaultSe.checkServerCert)

        val parsedWithoutFlag = org.softether.android.SeConfig.fromTriples(
            arrayOf(
                "AccountDatabase/Account0/ClientOption/Hostname",
                "string",
                "vpn.example.opengw.net",
            ),
        )
        assertFalse(parsedWithoutFlag.checkServerCert)

        val se = org.softether.android.SeConfig()
        val verifyOffCfg = ConnectionConfig(
            serverHost = "vpn.example.opengw.net",
            serverPort = 443,
            username = "vpn",
            password = "vpn",
            checkServerCert = false,
        )
        OfficialSoftEtherEngine.applyTuningOptions(se, verifyOffCfg, fullDuplex = true)
        assertFalse(se.checkServerCert)

        OfficialSoftEtherEngine.applyTuningOptions(se, verifyOffCfg.copy(checkServerCert = true), fullDuplex = true)
        assertTrue(se.checkServerCert)
    }
}
