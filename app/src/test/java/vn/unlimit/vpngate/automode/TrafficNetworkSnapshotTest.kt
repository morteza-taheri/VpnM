package vn.unlimit.vpngate.automode

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import vn.unlimit.vpngate.history.NetworkType

class TrafficNetworkSnapshotTest {

    @Test
    fun `SSID and network are captured once and remain stable after network changes`() {
        var currentNetwork = NetworkType.WIFI
        var currentSsid: String? = "Factory-WiFi"
        var networkReads = 0
        var ssidReads = 0

        val snapshot = TrafficNetworkSnapshot.capture(
            networkType = { networkReads++; currentNetwork },
            wifiSsid = { ssidReads++; currentSsid },
        )

        currentNetwork = NetworkType.CELLULAR
        currentSsid = "Other-WiFi"

        assertEquals(NetworkType.WIFI, snapshot.networkType)
        assertEquals("Factory-WiFi", snapshot.wifiSsid)
        assertEquals(1, networkReads)
        assertEquals(1, ssidReads)
    }

    @Test
    fun `unknown SSID stays unknown instead of being guessed later`() {
        val snapshot = TrafficNetworkSnapshot.capture(
            networkType = { NetworkType.WIFI },
            wifiSsid = { null },
        )

        assertEquals(NetworkType.WIFI, snapshot.networkType)
        assertNull(snapshot.wifiSsid)
    }

    @Test
    fun `cellular sessions never read or store WiFi SSID`() {
        var ssidReads = 0
        val snapshot = TrafficNetworkSnapshot.capture(
            networkType = { NetworkType.CELLULAR },
            wifiSsid = { ssidReads++; "must-not-be-read" },
        )

        assertEquals(NetworkType.CELLULAR, snapshot.networkType)
        assertNull(snapshot.wifiSsid)
        assertEquals(0, ssidReads)
    }

    @Test
    fun `failed SSID read degrades to null without changing WiFi classification`() {
        val snapshot = TrafficNetworkSnapshot.capture(
            networkType = { NetworkType.WIFI },
            wifiSsid = { error("SSID permission unavailable") },
        )

        assertEquals(NetworkType.WIFI, snapshot.networkType)
        assertNull(snapshot.wifiSsid)
    }

    @Test(expected = kotlinx.coroutines.CancellationException::class)
    fun `network snapshot does not swallow coroutine cancellation`() {
        TrafficNetworkSnapshot.capture(
            networkType = { throw kotlinx.coroutines.CancellationException("cancelled") },
            wifiSsid = { null },
        )
    }

    @Test
    fun `failed network read degrades safely to unknown`() {
        val snapshot = TrafficNetworkSnapshot.capture(
            networkType = { error("network unavailable") },
            wifiSsid = { error("must-not-be-read") },
        )

        assertEquals(NetworkType.UNKNOWN, snapshot.networkType)
        assertNull(snapshot.wifiSsid)
    }
}
