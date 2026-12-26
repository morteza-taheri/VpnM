package vn.unlimit.vpngate.data.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SourceIdentityRedirectPolicyTest {

    @Test
    fun githubBlobUrlWithFragmentNormalizesToRawContentUrl() {
        assertEquals(
            "https://raw.githubusercontent.com/acme/vpn/main/Servers.csv",
            SourceIdentity.normalizeEmergencyUrl(
                "https://github.com/acme/vpn/blob/main/Servers.csv#L12",
            ),
        )
    }

    @Test
    fun githubUrlWithoutFilePathIsNotRewritten() {
        val url = "https://github.com/acme/vpn/blob/main/"
        assertEquals(url, SourceIdentity.normalizeEmergencyUrl(url))
    }

    @Test
    fun ordinaryEmergencyUrlIsPreserved() {
        val url = "https://example.net/servers.csv#section"
        assertEquals(url, SourceIdentity.normalizeEmergencyUrl(url))
    }

    @Test
    fun standardGithubEmergencySourceAllowsOnlyKnownGithubAliases() {
        val identity = SourceIdentity.parse(
            "https://github.com/acme/vpn/blob/main/Servers.csv",
            SourceKind.EMERGENCY_CSV,
        )
        assertNotNull(identity)
        val policy = identity!!.redirectPolicy()
        assertTrue("github.com" in policy.allowedAuthorities)
        assertTrue("www.github.com" in policy.allowedAuthorities)
        assertTrue("raw.githubusercontent.com" in policy.allowedAuthorities)
    }

    @Test
    fun nonDefaultGithubPortDoesNotGainCrossHostRedirectAliases() {
        val identity = SourceIdentity.parse(
            "https://github.com:8443/servers.csv",
            SourceKind.EMERGENCY_CSV,
        )
        assertNotNull(identity)
        val policy = identity!!.redirectPolicy()
        assertEquals(setOf("github.com:8443"), policy.allowedAuthorities)
        assertFalse(
            policy.allows(
                "https://github.com:8443/servers.csv",
                "https://raw.githubusercontent.com/acme/vpn/main/Servers.csv",
            ),
        )
    }
}
