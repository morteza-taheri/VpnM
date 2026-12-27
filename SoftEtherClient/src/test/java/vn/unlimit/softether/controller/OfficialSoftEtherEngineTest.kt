package vn.unlimit.softether.controller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.softether.android.SeConfig
import org.softether.android.SeNative
import vn.unlimit.softether.model.ConnectionConfig
import vn.unlimit.softether.model.ConnectionState
import vn.unlimit.softether.model.Route

class OfficialSoftEtherEngineTest {

    @Test
    fun seNativeDoesNotThrowOnJvmWithoutNativeLibs() {
        assertFalse(SeNative.isAvailable())
    }

    @Test
    fun officialEngineRequiresExplicitCaValidationBecauseTofuRunsAfterAuthentication() {
        assertFalse(OfficialSoftEtherEngine.shouldUseOfficialEngine(checkServerCert = false, nativeAvailable = true))
        assertFalse(OfficialSoftEtherEngine.shouldUseOfficialEngine(checkServerCert = true, nativeAvailable = false))
        assertTrue(OfficialSoftEtherEngine.shouldUseOfficialEngine(checkServerCert = true, nativeAvailable = true))
    }

    @Test
    fun prefixFromMaskConvertsStandardMasks() {
        assertEquals(24, OfficialSoftEtherEngine.prefixFromMask("255.255.255.0"))
        assertEquals(16, OfficialSoftEtherEngine.prefixFromMask("255.255.0.0"))
        assertEquals(32, OfficialSoftEtherEngine.prefixFromMask("255.255.255.255"))
        assertEquals(22, OfficialSoftEtherEngine.prefixFromMask("255.255.252.0"))
        assertEquals(24, OfficialSoftEtherEngine.prefixFromMask("invalid"))
    }

    @Test
    fun parseOption121RoutesParsesValidEntries() {
        val routes = OfficialSoftEtherEngine.parseOption121Routes(
            "10.10.0.0/16@10.21.0.1;172.16.0.0/12@;bad/entry;0.0.0.0/0@10.21.0.1"
        )
        assertEquals(
            listOf(Route("10.10.0.0", 16), Route("172.16.0.0", 12)),
            routes,
        )
    }

    @Test
    fun deriveStableMacIsUnicastLocallyAdministeredAndDeterministic() {
        val mac1 = OfficialSoftEtherEngine.deriveStableMac("198.51.100.10", 443)
        val mac2 = OfficialSoftEtherEngine.deriveStableMac("198.51.100.10", 443)
        val mac3 = OfficialSoftEtherEngine.deriveStableMac("198.51.100.11", 443)

        assertEquals(mac1, mac2)
        assertTrue(mac1.startsWith("5E:"))
        assertEquals(17, mac1.length)
        assertTrue(mac1 != mac3)
    }

    @Test
    fun buildEffectiveTunConfigAppliesDhcpAndBypassesServerIp() {
        val base = ConnectionConfig(
            serverHost = "203.0.113.42",
            serverPort = 443,
            username = "vpn",
            password = "vpn",
            splitRoutingEnabled = false,
            bypassRoutes = listOf(Route("192.168.1.0", 24)),
        )
        val bypass = OfficialSoftEtherEngine.resolveServerBypassRoutes(base.serverHost)
        val effective = OfficialSoftEtherEngine.buildEffectiveTunConfig(
            baseConfig = base,
            info4 = arrayOf("10.240.10.55", "255.255.0.0", "10.240.0.1", "10.240.254.254", "", "192.168.50.0/24@10.240.0.1;"),
            serverBypassRoutes = bypass,
        )

        assertEquals("10.240.10.55", effective.localAddress)
        assertEquals(16, effective.prefixLength)
        // App DNS preserved rather than overriding with SecureNAT relay
        assertEquals("8.8.8.8", effective.dnsServer)
        assertEquals("8.8.4.4", effective.secondaryDnsServer)
        assertTrue(effective.splitRoutingEnabled)
        assertTrue(effective.bypassRoutes.contains(Route("203.0.113.42", 32)))
        // User bypassRoutes were disabled (splitRoutingEnabled=false) so only server bypass applies
        assertFalse(effective.bypassRoutes.contains(Route("192.168.1.0", 24)))
        assertTrue(effective.routes.contains(Route("192.168.50.0", 24)))
    }

    @Test
    fun tlsCertificateVerificationDefaultsToDisabledAndCanBeEnabledExplicitly() {
        assertFalse(ConnectionConfig(
            serverHost = "vpn.example.net",
            username = "vpn",
            password = "vpn",
        ).checkServerCert)
        assertFalse(SeConfig().checkServerCert)

        val parsedWithoutFlag = SeConfig.fromTriples(arrayOf(
            "AccountDatabase/Account0/ClientOption/Hostname", "string", "vpn.example.net",
        ))
        assertFalse(parsedWithoutFlag.checkServerCert)

        val nativeConfig = SeConfig()
        OfficialSoftEtherEngine.applyTuningOptions(
            nativeConfig,
            ConnectionConfig(
                serverHost = "vpn.example.net",
                username = "vpn",
                password = "vpn",
                checkServerCert = false,
            ),
            fullDuplex = true,
        )
        assertFalse(nativeConfig.checkServerCert)

        OfficialSoftEtherEngine.applyTuningOptions(
            nativeConfig,
            ConnectionConfig(
                serverHost = "vpn.example.net",
                username = "vpn",
                password = "vpn",
                checkServerCert = true,
            ),
            fullDuplex = true,
        )
        assertTrue(nativeConfig.checkServerCert)
    }

    @Test
    fun mapStatusTextToStateMapsExpectedPhases() {
        assertEquals(
            ConnectionState.PROTOCOL_HANDSHAKE,
            OfficialSoftEtherEngine.mapStatusTextToState("Negotiating with the server..."),
        )
        assertEquals(
            ConnectionState.AUTHENTICATING,
            OfficialSoftEtherEngine.mapStatusTextToState("Authenticating..."),
        )
        assertEquals(
            ConnectionState.SESSION_SETUP,
            OfficialSoftEtherEngine.mapStatusTextToState("Applying IPv4 configuration..."),
        )
    }

    @Test
    fun seConfigFromTriplesParsesOfficialKeys() {
        val triples = arrayOf(
            "AccountDatabase/Account0/ClientOption/Hostname", "string", "vpn.example.net",
            "AccountDatabase/Account0/ClientOption/Port", "uint", "5555",
            "AccountDatabase/Account0/ClientOption/HubName", "string", "VPNGATE",
            "AccountDatabase/Account0/ClientOption/MaxConnection", "uint", "16",
            "AccountDatabase/Account0/ClientOption/HalfConnection", "bool", "false",
            "AccountDatabase/Account0/ClientAuth/Username", "string", "vpn",
        )
        val cfg = SeConfig.fromTriples(triples)
        assertEquals("vpn.example.net", cfg.host)
        assertEquals(5555, cfg.port)
        assertEquals("VPNGATE", cfg.hub)
        assertEquals(16, cfg.maxConnection)
        assertFalse(cfg.halfConnection)
        assertEquals("vpn", cfg.user)
    }
}
