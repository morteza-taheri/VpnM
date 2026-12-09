package vn.unlimit.vpngate.automode

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class AutoModeCountryFilterTest {
    private fun candidate(host: String, country: String?) = AutoModeCandidate(
        hostname = host,
        ip = "192.0.2.$host".replace(Regex("[^0-9.]"), "1"),
        speed = 1L,
        ping = 10,
        sessions = 1,
        score = 1,
        sources = 1,
        seTcpPort = 443,
        seUdpPort = 0,
        seUdpSupported = false,
        openVpnTcpPort = 0,
        openVpnUdpPort = 0,
        l2tpSupported = false,
        sstpSupported = false,
        countryShort = country,
    )

    @Test
    fun randomSelectionKeepsEveryCandidateAndOriginalOrder() {
        val us = candidate("us", "US")
        val de = candidate("de", "DE")
        val input = listOf(us, de)

        val result = AutoModeEngine.filterCandidatesByCountry(input, AutoModeEngine.COUNTRY_RANDOM)

        assertEquals(2, result.size)
        assertSame(us, result[0])
        assertSame(de, result[1])
    }

    @Test
    fun selectedCountryKeepsOnlyMatchingCandidatesWithoutReordering() {
        val firstUs = candidate("us1", "US")
        val germany = candidate("de", "DE")
        val secondUs = candidate("us2", "us")

        val result = AutoModeEngine.filterCandidatesByCountry(
            listOf(firstUs, germany, secondUs),
            "US",
        )

        assertEquals(listOf(firstUs, secondUs), result)
    }

    @Test
    fun countryWithNoServersReturnsEmptyList() {
        val result = AutoModeEngine.filterCandidatesByCountry(
            listOf(candidate("us", "US")),
            "JP",
        )

        assertEquals(emptyList<AutoModeCandidate>(), result)
    }
}
