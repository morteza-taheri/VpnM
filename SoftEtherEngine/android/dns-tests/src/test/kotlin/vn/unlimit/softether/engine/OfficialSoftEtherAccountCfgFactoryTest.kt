package vn.unlimit.softether.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class OfficialSoftEtherAccountCfgFactoryTest {
    private val defaults = arrayOf(
        "root", "root", "client",
        "AccountDatabase", "folder", "AccountDatabase",
        "AccountDatabase/Account0", "folder", "Account0",
        "AccountDatabase/Account0/ClientOption", "folder", "ClientOption",
        "AccountDatabase/Account0/ClientAuth", "folder", "ClientAuth",
        "AccountDatabase/Account0/AndroidOptions", "folder", "AndroidOptions"
    )

    private fun input(useIpv4: Boolean = true, useIpv6: Boolean = false) = OfficialAccountCfgInput(
        hostname = "vpn.example.test",
        port = 443,
        hubName = "VPN",
        username = "",
        password = "",
        authMethod = OfficialAccountAuthMethod.ANONYMOUS,
        checkServerCert = true,
        useIpv4 = useIpv4,
        useIpv6 = useIpv6
    )

    private open class FakeNativeApi(
        var parsed: Array<String>? = null
    ) : OfficialSoftEtherCfgNativeApi {
        var defaultName: String? = null
        var parsedText: String? = null
        var composed: Array<String>? = null
        var hashCalls = 0
        var encryptCalls = 0

        override fun nativeCfgDefault(accountName: String): String {
            defaultName = accountName
            return "OFFICIAL-DEFAULT-CFG"
        }

        override fun nativeCfgParse(cfg: String): Array<String>? {
            parsedText = cfg
            return parsed
        }

        override fun nativeCfgCompose(triples: Array<String>): String {
            composed = triples
            return "OFFICIAL-CFG-TEXT"
        }

        override fun nativeHashPassword(username: String, password: String): String {
            hashCalls++
            return "official-hash"
        }

        override fun nativeEncryptPassword(password: String): String {
            encryptCalls++
            return "official-encrypted"
        }
    }

    @Test
    fun createUsesOfficialDefaultParserMapperAndComposer() {
        val native = FakeNativeApi(defaults)
        val result = OfficialSoftEtherAccountCfgFactory(native).create("VpnM test", input())

        assertEquals("OFFICIAL-CFG-TEXT", result)
        assertEquals("VpnM test", native.defaultName)
        assertEquals("OFFICIAL-DEFAULT-CFG", native.parsedText)
        assertTrue(native.composed!!.asList().contains("vpn.example.test"))
        assertTrue(native.composed!!.asList().contains("true"))
        assertEquals(0, native.hashCalls)
        assertEquals(0, native.encryptCalls)
    }


    @Test
    fun createPreservesExplicitIpv4AndIpv6Selection() {
        val native = FakeNativeApi(defaults)
        OfficialSoftEtherAccountCfgFactory(native).create(
            "VpnM dual-stack test",
            input(useIpv4 = true, useIpv6 = true)
        )

        val triples = native.composed!!.toList().chunked(3).associate { it[0] to it[2] }
        val options = "AccountDatabase/Account0/AndroidOptions/"
        assertEquals("true", triples[options + "UseIPv4"])
        assertEquals("true", triples[options + "UseIPv6"])
    }

    @Test
    fun updateImportedParsesAndPreservesUnknownOfficialFields() {
        val imported = defaults + arrayOf(
            "AccountDatabase/Account0/VendorExtension", "string", "preserve-this"
        )
        val native = FakeNativeApi(imported)
        val result = OfficialSoftEtherAccountCfgFactory(native)
            .updateImported("IMPORTED-CFG", input())

        assertEquals("OFFICIAL-CFG-TEXT", result)
        assertEquals("IMPORTED-CFG", native.parsedText)
        val triples = native.composed!!.toList()
        val extensionIndex = triples.indexOf("AccountDatabase/Account0/VendorExtension")
        assertTrue(extensionIndex >= 0)
        assertEquals("preserve-this", triples[extensionIndex + 2])
    }

    @Test
    fun rejectsEmptyAccountNameAndFailedDefaultCreation() {
        val native = FakeNativeApi(defaults)
        val factory = OfficialSoftEtherAccountCfgFactory(native)
        assertFailsWith<IllegalArgumentException> { factory.create(" ", input()) }

        val noDefault = object : FakeNativeApi(defaults) {
            override fun nativeCfgDefault(accountName: String) = ""
        }
        assertFailsWith<IllegalArgumentException> {
            OfficialSoftEtherAccountCfgFactory(noDefault).create("account", input())
        }
    }

    @Test
    fun rejectsNullOrMalformedNativeParserOutput() {
        val nullParser = FakeNativeApi(null)
        assertFailsWith<IllegalArgumentException> {
            OfficialSoftEtherAccountCfgFactory(nullParser).create("account", input())
        }

        val malformedParser = FakeNativeApi(arrayOf("path", "type"))
        assertFailsWith<IllegalArgumentException> {
            OfficialSoftEtherAccountCfgFactory(malformedParser).create("account", input())
        }
    }

    @Test
    fun anonymousCfgUsesAuthTypeZeroAndNeverHashesAPassword() {
        val native = FakeNativeApi(defaults)
        OfficialSoftEtherAccountCfgFactory(native).create(
            "anonymous account",
            input().copy(username = "vpn", password = "")
        )

        val auth = "AccountDatabase/Account0/ClientAuth/"
        val triples = native.composed!!.toList().chunked(3).associate { it[0] to it[2] }
        assertEquals("0", triples[auth + "AuthType"])
        assertEquals("0", triples[auth + "HashedPassword"])
        assertEquals("0", triples[auth + "EncryptedPassword"])
        assertEquals("vpn", triples[auth + "Username"])
        assertEquals(0, native.hashCalls)
        assertEquals(0, native.encryptCalls)
    }

    @Test
    fun passwordCfgStillUsesOfficialHashAndAuthTypeOne() {
        val native = FakeNativeApi(defaults)
        OfficialSoftEtherAccountCfgFactory(native).create(
            "password account",
            input().copy(
                username = "test-user",
                password = "not-a-real-server-password",
                authMethod = OfficialAccountAuthMethod.PASSWORD
            )
        )

        val auth = "AccountDatabase/Account0/ClientAuth/"
        val triples = native.composed!!.toList().chunked(3).associate { it[0] to it[2] }
        assertEquals("1", triples[auth + "AuthType"])
        assertEquals("official-hash", triples[auth + "HashedPassword"])
        assertEquals("0", triples[auth + "EncryptedPassword"])
        assertEquals(1, native.hashCalls)
        assertEquals(0, native.encryptCalls)
    }
}
