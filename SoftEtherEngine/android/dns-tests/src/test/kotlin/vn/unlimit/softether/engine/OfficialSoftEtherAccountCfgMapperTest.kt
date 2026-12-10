package vn.unlimit.softether.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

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
                useIpv4 = false,
                useIpv6 = true,
                ipv4Mode = OfficialAccountIpMode.STATIC,
                ipv6Mode = OfficialAccountIpMode.DHCP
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
        assertEquals("false", value(triples, "AccountDatabase/Account0/AndroidOptions/UseIPv4"))
        assertEquals("true", value(triples, "AccountDatabase/Account0/AndroidOptions/UseIPv6"))
        assertEquals("static", value(triples, "AccountDatabase/Account0/AndroidOptions/IPv4Mode"))
        assertEquals("dhcp", value(triples, "AccountDatabase/Account0/AndroidOptions/IPv6Mode"))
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
}
