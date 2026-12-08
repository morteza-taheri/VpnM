package vn.unlimit.vpngate.history

import org.junit.Assert.assertEquals
import org.junit.Test

class WifiSsidHistoryMappingTest {

    @Test
    fun wifiSsidIsPersistedOnWifiEvents() {
        val record = HistoryRecord(
            hostName = "relay.example",
            ip = "192.0.2.10",
            eventType = HistoryEventType.CONNECTED,
            outcome = HistoryOutcome.SUCCESS,
            networkType = NetworkType.WIFI,
            protocol = "SOFTETHER_TCP",
            token = "attempt-1",
            durationMs = 12_000L,
            failureReason = null,
            at = 1_000L,
            wifiSsid = "Office Wi-Fi",
        )

        assertEquals("Office Wi-Fi", ServerHistoryEvent.fromRecord(record).wifiSsid)
    }

    @Test
    fun ssidIsNeverPersistedForCellularOrUnknownNetworks() {
        val base = HistoryRecord(
            hostName = "relay.example",
            ip = null,
            eventType = HistoryEventType.PROTOCOL_ATTEMPT,
            outcome = HistoryOutcome.FAILURE,
            networkType = NetworkType.CELLULAR,
            protocol = "MS_SSTP",
            token = "attempt-2",
            durationMs = null,
            failureReason = HistoryFailureReason.SERVER_REJECTED,
            at = 2_000L,
            wifiSsid = "Must not leak",
        )

        assertEquals(null, ServerHistoryEvent.fromRecord(base).wifiSsid)
        assertEquals(
            null,
            ServerHistoryEvent.fromRecord(base.copy(networkType = NetworkType.UNKNOWN)).wifiSsid,
        )
    }
}
