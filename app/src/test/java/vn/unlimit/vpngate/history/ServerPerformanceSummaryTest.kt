package vn.unlimit.vpngate.history

import org.junit.Assert.assertEquals
import org.junit.Test

class ServerPerformanceSummaryTest {

    @Test
    fun `only qualified traffic windows increment successful sessions`() {
        val empty = ServerPerformanceSummary("vpn.example", "OPENVPN_UDP", "WIFI")
        val first = empty.addSample(
            inboundBytes = 20_000L,
            outboundBytes = 2_000L,
            durationMs = 3_000L,
            trafficBps = 58_666L,
            qualifiesSession = false,
            at = 10L,
        )
        assertEquals(0, first.trafficSessionCount)

        val second = first.addSample(
            inboundBytes = 30_000L,
            outboundBytes = 3_000L,
            durationMs = 3_000L,
            trafficBps = 88_000L,
            qualifiesSession = true,
            at = 20L,
        )
        assertEquals(1, second.trafficSessionCount)
        assertEquals(55_000L, second.totalTrafficBytes)
        assertEquals(50_000L, second.totalInboundBytes)
        assertEquals(5_000L, second.totalOutboundBytes)
        assertEquals(73_333L, second.averageTrafficBps)
        assertEquals(88_000L, second.peakTrafficBps)
    }

    @Test
    fun `performance identity keeps network and protocol histories separate`() {
        val wifiOpenVpn = ServerPerformanceSummary("vpn.example", "OPENVPN_UDP", "WIFI")
        val mobileOpenVpn = ServerPerformanceSummary("vpn.example", "OPENVPN_UDP", "CELLULAR")
        val wifiSoftEther = ServerPerformanceSummary("vpn.example", "SOFTETHER_UDP", "WIFI")

        assertEquals("WIFI", wifiOpenVpn.networkType)
        assertEquals("CELLULAR", mobileOpenVpn.networkType)
        assertEquals("OPENVPN_UDP", wifiOpenVpn.protocol)
        assertEquals("SOFTETHER_UDP", wifiSoftEther.protocol)
    }
}
