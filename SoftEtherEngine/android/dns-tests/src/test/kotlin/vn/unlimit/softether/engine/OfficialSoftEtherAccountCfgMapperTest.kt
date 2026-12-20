package vn.unlimit.softether.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class OfficialSoftEtherAccountCfgMapperTest {
    private val host = "vpn.example.test"
    private val hub = "VPN"
    private val user = "vpn"
    private val password = "secret"

    private fun defaults(vararg extra: String): Array<String> = arrayOf(
        "root", "root", "client",
        "AccountDatabase", "folder", "AccountDatabase",
        "AccountDatabase/Account0", "folder", "Account0",
        "AccountDatabase/Account0/ClientOption", "folder", "ClientOption",
        "AccountDatabase/Account0/ClientAuth", "folder", "ClientAuth",
        "AccountDatabase/Account0/AndroidOptions", "folder", "AndroidOptions",
        *extra
    )

    private fun map(
        method: OfficialAccountAuthMethod,
        password: String = this.password,
        triples: Array<String> = defaults()
    ): List<String> {
        var hashCalls = 0
        var encryptCalls = 0
        val cfg = OfficialSoftEtherAccountCfgMapper.compose(
            defaultTriples = triples,
            input = OfficialAccountCfgInput(
                hostname = host,
                port = 443,
                hubName = hub,
                username = user,
                password = password,
                authMethod = method,
                checkServerCert = true,
                useEncrypt = true,
                useCompress = false,
                useIpv4 = true,
                useIpv6 = true
            ),
            hashPassword = { u, p ->
                hashCalls++
                assertEquals(user, u)
                assertEquals(password, p)
                "hashed-value"
            },
            encryptPassword = { p ->
                encryptCalls++
                assertEquals(password, p)
                "encrypted-value"
            },
            composeCfg = { it.joinToString("|") }
        )
        assertEquals(
            method == OfficialAccountAuthMethod.PASSWORD ||
                (method == OfficialAccountAuthMethod.AUTO && password.isNotEmpty()),
            hashCalls == 1
        )
        assertEquals(method == OfficialAccountAuthMethod.PLAIN_PASSWORD, encryptCalls == 1)
        return cfg.split("|")
    }

    private fun value(triples: List<String>, path: String): String {
        val i = triples.indices.step(3).first { triples[it] == path }
        return triples[i + 2]
    }

    @Test fun mapsAnonymousAuthenticationAndClearsOldPasswordBytes() {
        val triples = map(
            OfficialAccountAuthMethod.ANONYMOUS,
            password = "",
            triples = defaults(
                "AccountDatabase/Account0/ClientAuth/HashedPassword", "byte", "old-hash",
                "AccountDatabase/Account0/ClientAuth/EncryptedPassword", "byte", "old-encrypted"
            )
        )
        assertEquals("0", value(triples, "AccountDatabase/Account0/ClientAuth/AuthType"))
        assertEquals("0", value(triples, "AccountDatabase/Account0/ClientAuth/HashedPassword"))
        assertEquals("0", value(triples, "AccountDatabase/Account0/ClientAuth/EncryptedPassword"))
    }

    @Test fun autoSelectsAnonymousForEmptyPasswordAndHashedForNonEmptyPassword() {
        val anonymous = map(OfficialAccountAuthMethod.AUTO, password = "")
        val passwordAuth = map(OfficialAccountAuthMethod.AUTO, password = password)
        assertEquals("0", value(anonymous, "AccountDatabase/Account0/ClientAuth/AuthType"))
        assertEquals("1", value(passwordAuth, "AccountDatabase/Account0/ClientAuth/AuthType"))
    }

    @Test fun preservesAndroidNativeDefaultCaPolicyWhenEnablingCertificateChecks() {
        val triples = map(
            OfficialAccountAuthMethod.PASSWORD,
            triples = defaults(
                "AccountDatabase/Account0/AddDefaultCA", "bool", "false"
            )
        )
        assertEquals("true", value(triples, "AccountDatabase/Account0/CheckServerCert"))
        assertEquals("false", value(triples, "AccountDatabase/Account0/AddDefaultCA"))
    }

    @Test fun mapsHashedPasswordAuthentication() {
        val triples = map(OfficialAccountAuthMethod.PASSWORD)
        assertEquals("1", value(triples, "AccountDatabase/Account0/ClientAuth/AuthType"))
        assertEquals("hashed-value", value(triples, "AccountDatabase/Account0/ClientAuth/HashedPassword"))
        assertEquals("0", value(triples, "AccountDatabase/Account0/ClientAuth/EncryptedPassword"))
    }

    @Test fun mapsPlainPasswordAuthentication() {
        val triples = map(OfficialAccountAuthMethod.PLAIN_PASSWORD)
        assertEquals("2", value(triples, "AccountDatabase/Account0/ClientAuth/AuthType"))
        assertEquals("0", value(triples, "AccountDatabase/Account0/ClientAuth/HashedPassword"))
        assertEquals("encrypted-value", value(triples, "AccountDatabase/Account0/ClientAuth/EncryptedPassword"))
    }

    @Test fun preservesUnknownTriplesAndCollapsesOwnedDuplicateKeys() {
        val unknownPath = "AccountDatabase/Account0/CustomExtension"
        val hostPath = "AccountDatabase/Account0/ClientOption/Hostname"
        val triples = map(
            OfficialAccountAuthMethod.PASSWORD,
            triples = defaults(
                unknownPath, "string", "keep-me",
                hostPath, "string", "stale.example.test"
            )
        )
        assertEquals("keep-me", value(triples, unknownPath))
        assertEquals(host, value(triples, hostPath))
        assertEquals(1, triples.indices.step(3).count { triples[it] == hostPath })
    }

    @Test fun rejectsCertificateMaterialInsteadOfDowngradingAuthentication() {
        val withCertificate = defaults(
            "AccountDatabase/Account0/ClientAuth/ClientCert", "byte", "certificate-bytes"
        )
        assertFailsWith<IllegalArgumentException> {
            map(OfficialAccountAuthMethod.AUTO, password = "", triples = withCertificate)
        }
    }

    @Test fun rejectsInvalidEndpointAndMissingPasswordCredentials() {
        val base = OfficialAccountCfgInput(
            hostname = host,
            port = 443,
            hubName = hub,
            username = user,
            password = password,
            authMethod = OfficialAccountAuthMethod.PASSWORD,
            checkServerCert = true
        )
        fun compose(input: OfficialAccountCfgInput) = OfficialSoftEtherAccountCfgMapper.compose(
            defaults(),
            input,
            hashPassword = { _, _ -> "hash" },
            encryptPassword = { "encrypted" },
            composeCfg = { it.joinToString("|") }
        )

        assertFailsWith<IllegalArgumentException> { compose(base.copy(hostname = " ")) }
        assertFailsWith<IllegalArgumentException> { compose(base.copy(port = 0)) }
        assertFailsWith<IllegalArgumentException> { compose(base.copy(hubName = "")) }
        assertFailsWith<IllegalArgumentException> { compose(base.copy(username = "")) }
        assertFailsWith<IllegalArgumentException> { compose(base.copy(password = "")) }
    }

    @Test fun mapsEncryptionCompressionAndIpFamilyOptions() {
        val triples = OfficialSoftEtherAccountCfgMapper.compose(
            defaults(),
            OfficialAccountCfgInput(
                hostname = host,
                port = 992,
                hubName = "MY-HUB",
                username = user,
                password = "",
                authMethod = OfficialAccountAuthMethod.ANONYMOUS,
                checkServerCert = false,
                useEncrypt = false,
                useCompress = true,
                useIpv4 = true,
                useIpv6 = true,
                ipv4Mode = OfficialAccountIpv4Mode.STATIC,
                ipv6Mode = OfficialAccountIpv6Mode.ROUTER_ADVERTISEMENT,
                staticIpv4Address = "192.0.2.10",
                staticIpv4Mask = "255.255.255.0",
                staticIpv4Gateway = "192.0.2.1",
                staticIpv4Dns1 = "192.0.2.53",
                staticIpv6Address = "",
                staticIpv6PrefixLength = 64
            ),
            hashPassword = { _, _ -> error("hash must not be called") },
            encryptPassword = { error("encrypt must not be called") },
            composeCfg = { it.toList().joinToString("|") }
        ).split("|")
        assertEquals("false", value(triples, "AccountDatabase/Account0/CheckServerCert"))
        assertEquals("vpn.example.test", value(triples, "AccountDatabase/Account0/ClientOption/Hostname"))
        assertEquals("992", value(triples, "AccountDatabase/Account0/ClientOption/Port"))
        assertEquals("MY-HUB", value(triples, "AccountDatabase/Account0/ClientOption/HubName"))
        assertEquals("false", value(triples, "AccountDatabase/Account0/ClientOption/UseEncrypt"))
        assertEquals("true", value(triples, "AccountDatabase/Account0/ClientOption/UseCompress"))
        assertEquals("true", value(triples, "AccountDatabase/Account0/AndroidOptions/UseIPv4"))
        assertEquals("true", value(triples, "AccountDatabase/Account0/AndroidOptions/UseIPv6"))
        assertEquals("static", value(triples, "AccountDatabase/Account0/AndroidOptions/IPv4Mode"))
        assertEquals("ra", value(triples, "AccountDatabase/Account0/AndroidOptions/IPv6Mode"))
        assertEquals("192.0.2.10", value(triples, "AccountDatabase/Account0/AndroidOptions/StaticIp"))
        assertEquals("255.255.255.0", value(triples, "AccountDatabase/Account0/AndroidOptions/StaticMask"))
        assertEquals("192.0.2.1", value(triples, "AccountDatabase/Account0/AndroidOptions/StaticGw"))
        assertEquals("192.0.2.53", value(triples, "AccountDatabase/Account0/AndroidOptions/Dns1"))
    }

    @Test fun staticAddressModesRequireTheirEssentialValues() {
        val base = OfficialAccountCfgInput(
            hostname = host,
            port = 443,
            hubName = hub,
            username = user,
            password = "",
            authMethod = OfficialAccountAuthMethod.ANONYMOUS,
            checkServerCert = true
        )
        fun compose(input: OfficialAccountCfgInput) = OfficialSoftEtherAccountCfgMapper.compose(
            defaults(),
            input,
            hashPassword = { _, _ -> "hash" },
            encryptPassword = { "encrypted" },
            composeCfg = { it.joinToString("|") }
        )

        assertFailsWith<IllegalArgumentException> {
            compose(base.copy(ipv4Mode = OfficialAccountIpv4Mode.STATIC))
        }
        assertFailsWith<IllegalArgumentException> {
            compose(base.copy(
                ipv6Mode = OfficialAccountIpv6Mode.STATIC,
                staticIpv6Address = "2001:db8::10",
                staticIpv6PrefixLength = 129
            ))
        }
        val valid = compose(base.copy(
            useIpv6 = true,
            ipv6Mode = OfficialAccountIpv6Mode.STATIC,
            staticIpv6Address = "2001:db8::10",
            staticIpv6PrefixLength = 64
        ))
        assertTrue(valid.isNotBlank())
    }

    @Test fun rejectsMalformedDefaultTripleListAndFailedCompose() {
        val input = OfficialAccountCfgInput(
            hostname = host,
            port = 443,
            hubName = hub,
            username = user,
            password = "",
            authMethod = OfficialAccountAuthMethod.ANONYMOUS,
            checkServerCert = true
        )
        assertFailsWith<IllegalArgumentException> {
            OfficialSoftEtherAccountCfgMapper.compose(
                arrayOf("path", "type"),
                input,
                hashPassword = { _, _ -> "hash" },
                encryptPassword = { "encrypted" },
                composeCfg = { "cfg" }
            )
        }
        assertFailsWith<IllegalArgumentException> {
            OfficialSoftEtherAccountCfgMapper.compose(
                defaults(),
                input,
                hashPassword = { _, _ -> "hash" },
                encryptPassword = { "encrypted" },
                composeCfg = { "" }
            )
        }
    }

    @Test fun rejectsMalformedIpv4AddressAndNonContiguousSubnetMask() {
        val base = OfficialAccountCfgInput(
            hostname = host,
            port = 443,
            hubName = hub,
            username = user,
            password = "",
            authMethod = OfficialAccountAuthMethod.ANONYMOUS,
            checkServerCert = true,
            ipv4Mode = OfficialAccountIpv4Mode.STATIC,
            staticIpv4Address = "192.0.2.10",
            staticIpv4Mask = "255.255.255.0"
        )
        fun compose(input: OfficialAccountCfgInput) = OfficialSoftEtherAccountCfgMapper.compose(
            defaults(), input,
            hashPassword = { _, _ -> error("unused") },
            encryptPassword = { error("unused") },
            composeCfg = { it.joinToString("|") }
        )

        assertFailsWith<IllegalArgumentException> {
            compose(base.copy(staticIpv4Address = "192.0.2.999"))
        }
        assertFailsWith<IllegalArgumentException> {
            compose(base.copy(staticIpv4Address = "192.000.2.10"))
        }
        assertFailsWith<IllegalArgumentException> {
            compose(base.copy(staticIpv4Mask = "255.0.255.0"))
        }
        assertFailsWith<IllegalArgumentException> {
            compose(base.copy(staticIpv4Gateway = "gateway.local"))
        }
        assertFailsWith<IllegalArgumentException> {
            compose(base.copy(staticIpv4Dns1 = "1.1.1"))
        }
    }

    @Test fun rejectsMalformedIpv6AddressGatewayDnsAndZoneIdentifier() {
        val base = OfficialAccountCfgInput(
            hostname = host,
            port = 443,
            hubName = hub,
            username = user,
            password = "",
            authMethod = OfficialAccountAuthMethod.ANONYMOUS,
            checkServerCert = true,
            useIpv6 = true,
            ipv6Mode = OfficialAccountIpv6Mode.STATIC,
            staticIpv6Address = "2001:db8::10",
            staticIpv6PrefixLength = 64
        )
        fun compose(input: OfficialAccountCfgInput) = OfficialSoftEtherAccountCfgMapper.compose(
            defaults(), input,
            hashPassword = { _, _ -> error("unused") },
            encryptPassword = { error("unused") },
            composeCfg = { it.joinToString("|") }
        )

        assertFailsWith<IllegalArgumentException> {
            compose(base.copy(staticIpv6Address = "2001:db8:::10"))
        }
        assertFailsWith<IllegalArgumentException> {
            compose(base.copy(staticIpv6Address = "fe80::1%wlan0"))
        }
        assertFailsWith<IllegalArgumentException> {
            compose(base.copy(staticIpv6Gateway = "2001:db8::zz"))
        }
        assertFailsWith<IllegalArgumentException> {
            compose(base.copy(staticIpv6Dns = "dns.example.test"))
        }
        assertFailsWith<IllegalArgumentException> {
            compose(base.copy(useIpv6 = false))
        }
    }

    @Test fun rejectsMalformedEndpointAndIncompatibleStaticAddressFamilies() {
        val base = OfficialAccountCfgInput(
            hostname = host,
            port = 443,
            hubName = hub,
            username = user,
            password = "",
            authMethod = OfficialAccountAuthMethod.ANONYMOUS,
            checkServerCert = true
        )
        fun compose(input: OfficialAccountCfgInput) = OfficialSoftEtherAccountCfgMapper.compose(
            defaults(), input,
            hashPassword = { _, _ -> error("unused") },
            encryptPassword = { error("unused") },
            composeCfg = { it.joinToString("|") }
        )

        assertFailsWith<IllegalArgumentException> { compose(base.copy(hostname = "bad host.example")) }
        assertFailsWith<IllegalArgumentException> { compose(base.copy(hostname = "999.999.1.1")) }
        assertFailsWith<IllegalArgumentException> { compose(base.copy(hostname = "2001:db8:::1")) }
        assertFailsWith<IllegalArgumentException> {
            compose(base.copy(
                ipv4Mode = OfficialAccountIpv4Mode.STATIC,
                useIpv4 = false,
                staticIpv4Address = "192.0.2.10",
                staticIpv4Mask = "255.255.255.0"
            ))
        }
    }

}
