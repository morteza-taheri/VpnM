package vn.unlimit.vpngate.repository

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import vn.unlimit.vpngate.data.remote.HttpFetcher
import vn.unlimit.vpngate.data.remote.HttpResponse
import vn.unlimit.vpngate.data.remote.RedirectPolicy
import vn.unlimit.vpngate.data.remote.SourceIdentity
import vn.unlimit.vpngate.data.remote.SourceKind
import vn.unlimit.vpngate.data.remote.SourceUrl

class EmergencyTunnelFirstRoutingTest {

    private val sampleValidCsv = """
        HostName,IP,Score,Ping,Speed,CountryLong,CountryShort,NumVpnSessions,Uptime,TotalUsers,TotalTraffic,LogType,Operator,Message,OpenVPN_ConfigData_Base64,schema_version,SE_TCP_Port,SE_UDP_Supported,SE_UDP_Port,OpenVPN_TCP_Port,OpenVPN_UDP_Port,L2TP_Supported,SSTP_Supported,SSTP_Hostname,SSTP_Port,Has_IPv6,FirstSeenAt,LastSeenAt,SourceTag
        vg1.opengw.net,203.0.113.10,1000,20,50000000,Japan,JP,10,100000,500,100000000,2weeks,Operator1,Welcome,,1.0,443,true,1194,443,1194,true,true,vg1.opengw.net,443,false,1700000000,1700001000,emergency
    """.trimIndent()

    private class RecordingFetcher(
        private val responseSupplier: (url: String) -> HttpResponse?,
    ) : HttpFetcher {
        val requestedUrls = mutableListOf<String>()

        override suspend fun get(url: String, redirectPolicy: RedirectPolicy?): HttpResponse? {
            requestedUrls.add(url)
            return responseSupplier(url)
        }
    }

    private fun successResponse(url: String, body: String = sampleValidCsv) = HttpResponse(
        requestedUrl = url,
        finalUrl = url,
        status = 200,
        contentType = "text/csv",
        body = body,
        redirectRejected = false,
        redirectRejectionReason = null,
    )

    private fun errorResponse(url: String, status: Int = 500) = HttpResponse(
        requestedUrl = url,
        finalUrl = url,
        status = status,
        contentType = null,
        body = null,
        redirectRejected = false,
        redirectRejectionReason = null,
    )

    // ── URL Normalization ─────────────────────────────────────────────────

    @Test
    fun `GitHub blob URL is normalized to raw githubusercontent URL`() {
        val githubBlob = "https://github.com/morteza-taheri/VpnM/blob/main/Servers.csv"
        val normalized = SourceUrl.normalizeEmergencyUrl(githubBlob)
        assertEquals(
            "https://raw.githubusercontent.com/morteza-taheri/VpnM/main/Servers.csv",
            normalized,
        )
    }

    @Test
    fun `GitHub raw URL with www is normalized to raw githubusercontent URL`() {
        val githubRaw = "https://www.github.com/morteza-taheri/VpnM/raw/main/Servers.csv"
        val normalized = SourceUrl.normalizeEmergencyUrl(githubRaw)
        assertEquals(
            "https://raw.githubusercontent.com/morteza-taheri/VpnM/main/Servers.csv",
            normalized,
        )
    }

    @Test
    fun `Direct raw githubusercontent URL is preserved unchanged`() {
        val directRaw = "https://raw.githubusercontent.com/morteza-taheri/VpnM/main/Servers.csv"
        val normalized = SourceUrl.normalizeEmergencyUrl(directRaw)
        assertEquals(directRaw, normalized)
    }

    @Test
    fun `SourceUrl parse normalizes emergency GitHub blob URL`() {
        val identity = SourceUrl.parse(
            "https://github.com/morteza-taheri/VpnM/blob/main/Servers.csv",
            SourceKind.EMERGENCY_CSV,
        )
        assertNotNull(identity)
        assertEquals("raw.githubusercontent.com", identity?.host)
        assertEquals("/morteza-taheri/VpnM/main/Servers.csv", identity?.path)
    }

    @Test
    fun `RedirectPolicy for emergency allows transition between GitHub and raw endpoints`() {
        val identity = SourceUrl.parse(
            "https://raw.githubusercontent.com/morteza-taheri/VpnM/main/Servers.csv",
            SourceKind.EMERGENCY_CSV,
        )!!
        val policy = identity.redirectPolicy()
        assertTrue(policy.allowedAuthorities.contains("raw.githubusercontent.com"))
        assertTrue(policy.allowedAuthorities.contains("github.com"))
    }

    // ── Tunnel-First Routing ──────────────────────────────────────────────

    @Test
    fun `fetches via app tunnel first when tunnel is available and succeeds`() = runBlocking {
        val inputUrl = "https://github.com/morteza-taheri/VpnM/blob/main/Servers.csv"
        val normalizedUrl = "https://raw.githubusercontent.com/morteza-taheri/VpnM/main/Servers.csv"

        val tunnelFetcher = RecordingFetcher { url -> successResponse(url) }
        val openFetcher = RecordingFetcher { url -> successResponse(url) }

        val (records, error) = ServerListUpdates.fetchEmergencyFromUrls(
            urls = listOf(inputUrl),
            tunnelFetcherProvider = { tunnelFetcher },
            openFetcherProvider = { openFetcher },
        )

        assertNull("Fetch should succeed with no error", error)
        assertEquals(1, records.size)
        assertEquals("203.0.113.10", vn.unlimit.vpngate.data.model.VpnRecords.identity(records.first())["ip"])

        // Tunnel fetcher was queried with normalized URL
        assertEquals(listOf(normalizedUrl), tunnelFetcher.requestedUrls)
        // Open fetcher was never touched because tunnel succeeded
        assertEquals(emptyList<String>(), openFetcher.requestedUrls)
    }

    // ── Intelligent Open Path Fallback ────────────────────────────────────

    @Test
    fun `falls back to open path when tunnel fetcher returns error`() = runBlocking {
        val inputUrl = "https://github.com/morteza-taheri/VpnM/blob/main/Servers.csv"
        val normalizedUrl = "https://raw.githubusercontent.com/morteza-taheri/VpnM/main/Servers.csv"

        // Tunnel fails with HTTP 503
        val tunnelFetcher = RecordingFetcher { url -> errorResponse(url, status = 503) }
        // Open path succeeds
        val openFetcher = RecordingFetcher { url -> successResponse(url) }

        val (records, error) = ServerListUpdates.fetchEmergencyFromUrls(
            urls = listOf(inputUrl),
            tunnelFetcherProvider = { tunnelFetcher },
            openFetcherProvider = { openFetcher },
        )

        assertNull("Fallback to open path should succeed without error", error)
        assertEquals(1, records.size)
        assertEquals("203.0.113.10", vn.unlimit.vpngate.data.model.VpnRecords.identity(records.first())["ip"])

        // Tunnel fetcher was attempted first (with its retries)
        assertTrue(tunnelFetcher.requestedUrls.isNotEmpty())
        assertEquals(normalizedUrl, tunnelFetcher.requestedUrls.first())

        // Open fetcher was used as the smart fallback
        assertEquals(listOf(normalizedUrl), openFetcher.requestedUrls)
    }

    @Test
    fun `falls back to open path when tunnel fetcher throws network exception`() = runBlocking {
        val inputUrl = "https://raw.githubusercontent.com/morteza-taheri/VpnM/main/Servers.csv"

        val throwingTunnelFetcher = object : HttpFetcher {
            override suspend fun get(url: String, redirectPolicy: RedirectPolicy?): HttpResponse? {
                throw java.io.IOException("Socket closed in tunnel")
            }
        }
        val openFetcher = RecordingFetcher { url -> successResponse(url) }

        val (records, error) = ServerListUpdates.fetchEmergencyFromUrls(
            urls = listOf(inputUrl),
            tunnelFetcherProvider = { throwingTunnelFetcher },
            openFetcherProvider = { openFetcher },
        )

        assertNull("Fallback should succeed", error)
        assertEquals(1, records.size)
        assertEquals(listOf(inputUrl), openFetcher.requestedUrls)
    }

    @Test
    fun `uses open path directly when no tunnel is available`() = runBlocking {
        val inputUrl = "https://raw.githubusercontent.com/morteza-taheri/VpnM/main/Servers.csv"

        val openFetcher = RecordingFetcher { url -> successResponse(url) }

        val (records, error) = ServerListUpdates.fetchEmergencyFromUrls(
            urls = listOf(inputUrl),
            tunnelFetcherProvider = { null },
            openFetcherProvider = { openFetcher },
        )

        assertNull(error)
        assertEquals(1, records.size)
        assertEquals(listOf(inputUrl), openFetcher.requestedUrls)
    }
}
