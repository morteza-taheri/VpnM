package vn.unlimit.vpngate.backup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import vn.unlimit.vpngate.data.model.VpnPortSource
import vn.unlimit.vpngate.data.remote.EmergencySourceConfigEntity
import vn.unlimit.vpngate.data.remote.ManualServerEntity
import vn.unlimit.vpngate.history.ServerHistoryEvent
import vn.unlimit.vpngate.history.ServerHistorySummary
import vn.unlimit.vpngate.history.ServerHistoryWifiSsidSummary
import vn.unlimit.vpngate.history.ServerPerformanceSummary
import vn.unlimit.vpngate.history.ServerProtocolSummary
import vn.unlimit.vpngate.models.ExcludedApp
import vn.unlimit.vpngate.models.VPNGateItem

class AppBackupCodecTest {

    @Test
    fun roundTripPreservesAllDataStoresAndTypes() {
        val server = VPNGateItem(
            hostName = "vpn123.opengw.net",
            ip = "203.0.113.10",
            score = 987654,
            ping = 21,
            speed = 150_000_000,
            countryLong = "Japan",
            countryShort = "JP",
            numVpnSession = 42,
            uptime = 86400,
            totalUser = 1000,
            totalTraffic = 9876543210L,
            logType = "2weeks",
            operator = "op",
            message = "hello",
            openVpnConfigData = "client\ndev tun\n",
            tcpPort = 443,
            udpPort = 1194,
            isL2TPSupport = true,
            isSSTPSupport = true,
            sstpPort = 995,
            sstpPortSource = VpnPortSource.EXPLICIT,
            seTcpPort = 5555,
            seUdpPort = 1194,
            seUdpSupported = true,
            firstSeenAt = 1000L,
            lastSeenAt = 2000L,
            openVpnDownloadSid = "sid-1",
            openVpnDownloadHid = "hid-2",
            openVpnDownloadHost = "host-3",
        )
        val manual = ManualServerEntity(
            id = 7L,
            host = "198.51.100.5",
            port = 443,
            protocol = "SSTP",
            label = "Home",
            notes = "backup node",
            enabled = true,
            createdAt = 111L,
            updatedAt = 222L,
        )
        val source = EmergencySourceConfigEntity(
            id = 3,
            url = "https://example.com/list.csv",
            label = "Mirror",
            enabled = true,
            createdAt = 333L,
            updatedAt = 444L,
        )
        val excluded = ExcludedApp(packageName = "com.example.bank", appName = "Bank")
        val summary = ServerHistorySummary(
            hostName = "vpn123.opengw.net",
            firstObservedAt = 10L,
            lastAttemptAt = 20L,
            lastSuccessAt = 20L,
            lastFailureAt = null,
            lastTimeoutAt = null,
            successCount = 5,
            failureCount = 1,
            timeoutCount = 0,
            consecutiveFailures = 0,
            lastSuccessProtocol = "SSTP",
            lastSuccessNetwork = "WIFI",
            lastFailureReason = null,
            wifiSuccessCount = 5,
            wifiFailureCount = 0,
            cellularSuccessCount = 0,
            cellularFailureCount = 1,
            unknownNetworkSuccessCount = 0,
            unknownNetworkFailureCount = 0,
            qualityRejectionCount = 0,
            lastRefreshSeenAt = 25L,
            firstListedAt = 10L,
            wifiConsecutiveFailures = 0,
            cellularConsecutiveFailures = 1,
            unknownConsecutiveFailures = 0,
            missedRefreshCount = 0,
            wifiLastFailureAt = null,
            cellularLastFailureAt = 15L,
            unknownLastFailureAt = null,
        )
        val protocolSummary = ServerProtocolSummary(
            hostName = "vpn123.opengw.net",
            protocol = "SSTP",
            successCount = 4,
            failureCount = 1,
            timeoutCount = 0,
            lastSuccessAt = 20L,
            lastFailureAt = 15L,
            lastOutcome = "SUCCESS",
        )
        val event = ServerHistoryEvent(
            id = 99L,
            hostName = "vpn123.opengw.net",
            ip = "203.0.113.10",
            eventType = "CONNECT",
            outcome = "SUCCESS",
            networkType = "WIFI",
            protocol = "SSTP",
            attemptToken = "tok-1",
            durationMs = 1500L,
            failureReason = null,
            qualityResult = "OK",
            inboundBytes = 1024L,
            outboundBytes = 512L,
            trafficSessionQualified = true,
            wifiSsid = "OfficeWifi",
            createdAt = 20L,
        )
        val perf = ServerPerformanceSummary(
            hostName = "vpn123.opengw.net",
            protocol = "SSTP",
            networkType = "WIFI",
            trafficSessionCount = 2,
            totalInboundBytes = 2048L,
            totalOutboundBytes = 1024L,
            totalTrafficBytes = 3072L,
            measuredDurationMs = 5000L,
            averageTrafficBps = 614L,
            peakTrafficBps = 1200L,
            lastTrafficAt = 20L,
        )
        val ssid = ServerHistoryWifiSsidSummary(
            hostName = "vpn123.opengw.net",
            wifiSsid = "OfficeWifi",
            lastQualifiedSuccessAt = 20L,
            lastServerFailureAt = null,
            lastObservedAt = 20L,
        )

        val prefs = mapOf(
            "vpn_setting_data_pro" to mapOf(
                "flag" to BackupPrefEntry.fromRawValue(true)!!,
                "count" to BackupPrefEntry.fromRawValue(1500)!!,
                "stamp" to BackupPrefEntry.fromRawValue(1234567890123L)!!,
                "ratio" to BackupPrefEntry.fromRawValue(1.5f)!!,
                "name" to BackupPrefEntry.fromRawValue("vpnm")!!,
                "set" to BackupPrefEntry.fromRawValue(setOf("DE", "JP"))!!,
            ),
        )

        val original = AppBackupPayload(
            exportedAt = 1_700_000_000_000L,
            appVersionName = "1.0.99",
            appVersionCode = 99L,
            languageTag = "fa",
            preferences = prefs,
            servers = listOf(BackupServerDto.from(server)),
            manualImportServers = listOf(BackupServerDto.from(server.copy(hostName = "imp.example"))),
            manualServers = listOf(BackupManualServerDto.from(manual)),
            emergencySources = listOf(BackupEmergencySourceDto.from(source)),
            excludedApps = listOf(BackupExcludedAppDto.from(excluded)),
            favourites = listOf("vpn123.opengw.net"),
            deletedServers = listOf("dead.example"),
            history = BackupHistoryDto(
                summaries = listOf(BackupHistorySummaryDto.from(summary)),
                protocols = listOf(BackupProtocolSummaryDto.from(protocolSummary)),
                events = listOf(BackupHistoryEventDto.from(event)),
                performance = listOf(BackupPerformanceSummaryDto.from(perf)),
                wifiSsids = listOf(BackupWifiSsidSummaryDto.from(ssid)),
            ),
        )

        val json = AppBackupCodec.encode(original)
        val decoded = AppBackupCodec.decode(json)

        assertTrue(decoded is BackupDecodeResult.Valid)
        val valid = decoded as BackupDecodeResult.Valid
        assertEquals(1, valid.summary.serverCount)
        assertEquals(1, valid.summary.manualServerCount)
        assertEquals(1, valid.summary.importedServerCount)
        assertEquals(1, valid.summary.emergencySourceCount)
        assertEquals(1, valid.summary.excludedAppCount)
        assertEquals(1, valid.summary.favouriteCount)
        assertEquals(1, valid.summary.historySummaryCount)
        assertEquals(1, valid.summary.historyEventCount)
        assertEquals(1, valid.summary.historyPerformanceCount)
        assertEquals("fa", valid.payload.languageTag)

        val restoredPrefs = valid.payload.preferences.getValue("vpn_setting_data_pro")
        assertEquals(true, restoredPrefs.getValue("flag").toRawValue())
        assertEquals(1500, restoredPrefs.getValue("count").toRawValue())
        assertEquals(1234567890123L, restoredPrefs.getValue("stamp").toRawValue())
        assertEquals(1.5f, restoredPrefs.getValue("ratio").toRawValue())
        assertEquals("vpnm", restoredPrefs.getValue("name").toRawValue())
        assertEquals(setOf("DE", "JP"), restoredPrefs.getValue("set").toRawValue())

        val restoredServer = valid.payload.servers.single().toEntity()
        assertEquals(server, restoredServer)

        val restoredManual = valid.payload.manualServers.single().toEntity()
        assertNotNull(restoredManual)
        assertEquals(0L, restoredManual!!.id)
        assertEquals("198.51.100.5", restoredManual.host)
        assertEquals(443, restoredManual.port)

        val restoredSource = valid.payload.emergencySources.single().toEntity()
        assertNotNull(restoredSource)
        assertEquals("https://example.com/list.csv", restoredSource!!.url)

        assertNull(
            BackupExcludedAppDto("com.self.app", "Self").toEntity(selfPackage = "com.self.app"),
        )
        assertEquals(excluded, valid.payload.excludedApps.single().toEntity(selfPackage = "com.self.app"))

        assertEquals(summary, valid.payload.history.summaries.single().toEntity())
        assertEquals(protocolSummary, valid.payload.history.protocols.single().toEntity())
        val restoredEvent = valid.payload.history.events.single().toEntity()
        assertNotNull(restoredEvent)
        assertEquals(0L, restoredEvent!!.id)
        assertEquals("OfficeWifi", restoredEvent.wifiSsid)
        assertEquals(perf, valid.payload.history.performance.single().toEntity())
        assertEquals(ssid, valid.payload.history.wifiSsids.single().toEntity())
    }

    @Test
    fun decodeRejectsMalformedAndUnsupportedPayloads() {
        assertEquals(
            BackupDecodeResult.Reason.EMPTY_OR_CORRUPT,
            (AppBackupCodec.decode("   ") as BackupDecodeResult.Invalid).reason,
        )
        assertEquals(
            BackupDecodeResult.Reason.INVALID_JSON,
            (AppBackupCodec.decode("{not-json") as BackupDecodeResult.Invalid).reason,
        )
        assertEquals(
            BackupDecodeResult.Reason.INVALID_JSON,
            (AppBackupCodec.decode("[1,2,3]") as BackupDecodeResult.Invalid).reason,
        )
        assertEquals(
            BackupDecodeResult.Reason.WRONG_FORMAT,
            (AppBackupCodec.decode("""{"format":"other","schemaVersion":1}""") as BackupDecodeResult.Invalid).reason,
        )
        assertEquals(
            BackupDecodeResult.Reason.UNSUPPORTED_SCHEMA,
            (AppBackupCodec.decode("""{"format":"vpnm-full-backup","schemaVersion":99}""") as BackupDecodeResult.Invalid).reason,
        )
    }

    @Test
    fun filterDefaultPrefsStripsEphemeralSessionKeys() {
        val input = linkedMapOf(
            "ROOT_STATE" to BackupPrefEntry.fromRawValue(true)!!,
            "HOME_CONNECTED_IP" to BackupPrefEntry.fromRawValue("1.2.3.4")!!,
            "HOME_CONNECTOR" to BackupPrefEntry.fromRawValue("host")!!,
            "HOME_STATUS" to BackupPrefEntry.fromRawValue("CONNECTED")!!,
            "RECONNECTION_LIFE" to BackupPrefEntry.fromRawValue(3)!!,
            "HOME_HOSTNAME" to BackupPrefEntry.fromRawValue("kept.example")!!,
            "record_wifi_ssid" to BackupPrefEntry.fromRawValue(true)!!,
        )

        val filtered = AppBackupCodec.filterDefaultPrefsForRestore(input)

        assertFalse(filtered.containsKey("ROOT_STATE"))
        assertFalse(filtered.containsKey("HOME_CONNECTED_IP"))
        assertFalse(filtered.containsKey("HOME_CONNECTOR"))
        assertFalse(filtered.containsKey("HOME_STATUS"))
        assertFalse(filtered.containsKey("RECONNECTION_LIFE"))
        assertEquals("kept.example", filtered.getValue("HOME_HOSTNAME").toRawValue())
        assertEquals(true, filtered.getValue("record_wifi_ssid").toRawValue())
    }
}
