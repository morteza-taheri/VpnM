package vn.unlimit.softether.controller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.softether.android.SeConfig
import vn.unlimit.softether.model.ConnectionConfig
import vn.unlimit.softether.model.UdpAccelerationPolicy

class SoftEtherSpeedTuningTest {

    @Test
    fun defaultsRemainConservativeAndSecure() {
        val cfg = config()
        assertEquals(8, cfg.maxConnections)
        assertEquals(1400, cfg.mtu)
        assertEquals(UdpAccelerationPolicy.ONLY_ADVERTISED_UDP, cfg.udpAccelerationPolicy)
        assertTrue(cfg.noRoutingTracking)
        assertFalse(cfg.useCompression)
        assertFalse(cfg.disableNatTraversal)
        assertFalse(cfg.randomMacPerConnect)
        assertEquals(1, cfg.additionalConnectionIntervalSec)
        assertTrue(cfg.checkServerCert)
    }

    @Test
    fun tuningOptionsMapIntoOfficialSoftEtherConfig() {
        val cfg = config(
            maxConnections = 24,
            udpAccelerationPolicy = UdpAccelerationPolicy.OFF,
            useCompression = true,
            disableNatTraversal = true,
            noRoutingTracking = false,
            randomMacPerConnect = false,
            additionalConnectionIntervalSec = 5,
        )
        val se = SeConfig()
        OfficialSoftEtherEngine.applyTuningOptions(se, cfg, fullDuplex = false)
        assertTrue(se.encrypt)
        assertTrue(se.checkServerCert)
        assertEquals(24, se.maxConnection)
        assertTrue(se.halfConnection)
        assertTrue(se.noUdpAcceleration)
        assertTrue(se.compress)
        assertTrue(se.disableNatTraversal)
        assertFalse(se.noRoutingTracking)
        assertFalse(se.randomMacPerConnect)
        assertEquals(5, se.additionalConnectionInterval)
        assertEquals(OfficialSoftEtherEngine.deriveStableMac(cfg.serverHost, cfg.serverPort), se.macAddress)
    }

    @Test
    fun randomMacIsLocallyAdministeredAndIntervalIsClamped() {
        val cfg = config(randomMacPerConnect = true, additionalConnectionIntervalSec = 99)
        val se = SeConfig()
        OfficialSoftEtherEngine.applyTuningOptions(se, cfg, fullDuplex = true)
        assertTrue(se.randomMacPerConnect)
        assertTrue(se.macAddress.startsWith("5E:"))
        assertEquals(17, se.macAddress.length)
        assertEquals(30, se.additionalConnectionInterval)
        assertFalse(se.halfConnection)
    }

    @Test
    fun advertisedOnlyPolicyPreservesExistingTransportBehavior() {
        val tcpOnly = config(useTcp = true, useUdp = false, udpPort = 0, udpOnly = false)
        assertFalse(OfficialSoftEtherEngine.shouldEnableUdpAcceleration(tcpOnly))
        assertTrue(OfficialSoftEtherEngine.shouldEnableUdpAcceleration(tcpOnly.copy(udpPort = 4500)))
        assertTrue(OfficialSoftEtherEngine.shouldEnableUdpAcceleration(tcpOnly.copy(useUdp = true)))
    }

    @Test
    fun autoAndOffPoliciesAreAppliedExplicitly() {
        val tcpOnly = config(useTcp = true, useUdp = false, udpPort = 0, udpOnly = false)
        assertTrue(OfficialSoftEtherEngine.shouldEnableUdpAcceleration(
            tcpOnly.copy(udpAccelerationPolicy = UdpAccelerationPolicy.AUTO),
        ))
        assertFalse(OfficialSoftEtherEngine.shouldEnableUdpAcceleration(
            tcpOnly.copy(udpAccelerationPolicy = UdpAccelerationPolicy.OFF, udpPort = 4500),
        ))
    }

    @Test
    fun tlsCertificateValidationCanOnlyChangeThroughExplicitConfig() {
        val se = SeConfig()
        OfficialSoftEtherEngine.applyTuningOptions(se, config(checkServerCert = false), fullDuplex = true)
        assertFalse(se.checkServerCert)
        OfficialSoftEtherEngine.applyTuningOptions(se, config(checkServerCert = true), fullDuplex = true)
        assertTrue(se.checkServerCert)
    }

    private fun config(
        maxConnections: Int = 8,
        udpAccelerationPolicy: UdpAccelerationPolicy = UdpAccelerationPolicy.ONLY_ADVERTISED_UDP,
        useCompression: Boolean = false,
        disableNatTraversal: Boolean = false,
        noRoutingTracking: Boolean = true,
        randomMacPerConnect: Boolean = false,
        additionalConnectionIntervalSec: Int = 1,
        useTcp: Boolean = true,
        useUdp: Boolean = false,
        udpPort: Int = 0,
        udpOnly: Boolean = false,
        checkServerCert: Boolean = true,
    ) = ConnectionConfig(
        serverHost = "vpn.example.opengw.net",
        serverPort = 443,
        username = "vpn",
        password = "vpn",
        maxConnections = maxConnections,
        udpAccelerationPolicy = udpAccelerationPolicy,
        useCompression = useCompression,
        disableNatTraversal = disableNatTraversal,
        noRoutingTracking = noRoutingTracking,
        randomMacPerConnect = randomMacPerConnect,
        additionalConnectionIntervalSec = additionalConnectionIntervalSec,
        useTcp = useTcp,
        useUdp = useUdp,
        udpPort = udpPort,
        udpOnly = udpOnly,
        checkServerCert = checkServerCert,
    )
}
