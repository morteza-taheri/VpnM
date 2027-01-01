package vn.unlimit.vpngate.history

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F.29 §9 — the write path: one atomic transaction per outcome, idempotency on
 * the success record, and error containment.
 *
 * [FakeHistoryDao] implements the Room DAO interface directly, so the
 * `@Transaction` default body of `record` runs for real against in-memory maps.
 * That is the honest way to test the transaction's *semantics* on a plain JVM:
 * the Room annotation only guarantees the same body runs inside a real
 * `withTransaction`, which no JVM test can observe.
 */
class ServerHistoryRecorderTest {

    /**
     * An in-memory [ServerHistoryDao].
     *
     * Counts how many times each write ran, so a test can prove a record
     * produced exactly one summary write, at most one protocol write and
     * exactly one event — i.e. that nothing was written twice.
     */
    private class FakeHistoryDao : ServerHistoryDao {
        val summaries = mutableMapOf<String, ServerHistorySummary>()
        val protocols = mutableMapOf<Pair<String, String>, ServerProtocolSummary>()
        val events = mutableListOf<ServerHistoryEvent>()
        val performance = mutableMapOf<Triple<String, String, String>, ServerPerformanceSummary>()
        val ssidSummaries = mutableMapOf<Pair<String, String>, ServerHistoryWifiSsidSummary>()

        var summaryWrites = 0
        var protocolWrites = 0
        var eventWrites = 0
        var transactionDepth = 0
        var maxTransactionDepth = 0
        private var nextEventId = 1L

        override fun historyViews(): List<ServerHistoryView> =
            summaries.values.map { it.toView() }

        override fun throughputSamplesSince(
            networkType: String,
            since: Long,
            limit: Int,
        ): List<ServerThroughputSampleView> = emptyList()

        override fun performanceViews(networkType: String): List<ServerPerformanceView> =
            performance.values.filter { it.networkType == networkType }.map {
                ServerPerformanceView(it.hostName, it.protocol, it.networkType, it.trafficSessionCount,
                    it.totalTrafficBytes, it.averageTrafficBps, it.peakTrafficBps, it.lastTrafficAt)
            }

        override fun performanceSummary(hostName: String, protocol: String, networkType: String): ServerPerformanceSummary? =
            performance[Triple(hostName, protocol, networkType)]

        override fun countQualifiedTrafficSession(token: String): Int = events.count {
            it.attemptToken == token && it.eventType == HistoryEventType.THROUGHPUT_SAMPLE.name && it.trafficSessionQualified
        }
        override fun wifiSsidHistoryViews(ssid: String): List<ServerWifiSsidHistoryView> = emptyList()
        override fun wifiSsidSummary(hostName: String, ssid: String): ServerHistoryWifiSsidSummary? =
            ssidSummaries[hostName to ssid]
        override fun upsertWifiSsidSummary(row: ServerHistoryWifiSsidSummary) {
            ssidSummaries[row.hostName to row.wifiSsid] = row
        }
        override fun pruneWifiSsidSummaries(hostName: String) {
            val keep = ssidSummaries.values.filter { it.hostName == hostName }
                .sortedByDescending { it.lastObservedAt }.take(10).map { it.wifiSsid }.toSet()
            ssidSummaries.keys.removeAll { it.first == hostName && it.second !in keep }
        }
        override fun pruneDiagnosticEvents(hostName: String) {
            val keep = events.filter { it.hostName == hostName && it.eventType != HistoryEventType.THROUGHPUT_SAMPLE.name }
                .sortedByDescending { it.createdAt }.take(30).map { it.id }.toSet()
            events.removeAll { it.hostName == hostName && it.eventType != HistoryEventType.THROUGHPUT_SAMPLE.name && it.id !in keep }
        }
        override fun recentQualifiedSessionsForNetwork(networkType: String, limit: Int): List<NetworkProtocolSuccessView> =
            events.filter {
                it.eventType == HistoryEventType.THROUGHPUT_SAMPLE.name &&
                    it.trafficSessionQualified &&
                    it.networkType == networkType &&
                    it.protocol != null
            }.groupBy { it.hostName to it.protocol!! }
                .map { (k, rows) -> NetworkProtocolSuccessView(k.first, k.second, rows.maxOf { it.createdAt }) }
                .sortedByDescending { it.lastSuccessAt }
                .take(limit)

        override fun recentQualifiedSessionsForWifiSsid(ssid: String, limit: Int): List<NetworkProtocolSuccessView> =
            events.filter {
                it.eventType == HistoryEventType.THROUGHPUT_SAMPLE.name &&
                    it.trafficSessionQualified &&
                    it.wifiSsid == ssid &&
                    it.protocol != null
            }.groupBy { it.hostName to it.protocol!! }
                .map { (k, rows) -> NetworkProtocolSuccessView(k.first, k.second, rows.maxOf { it.createdAt }) }
                .sortedByDescending { it.lastSuccessAt }
                .take(limit)

        override fun pruneThroughputSamples(hostName: String, protocol: String, networkType: String) {
            val keep = events.filter {
                it.hostName == hostName && it.protocol == protocol &&
                    it.networkType == networkType &&
                    it.eventType == HistoryEventType.THROUGHPUT_SAMPLE.name &&
                    !it.trafficSessionQualified
            }.sortedByDescending { it.createdAt }.take(5).map { it.id }.toSet()
            events.removeAll {
                it.hostName == hostName && it.protocol == protocol &&
                    it.networkType == networkType &&
                    it.eventType == HistoryEventType.THROUGHPUT_SAMPLE.name &&
                    !it.trafficSessionQualified &&
                    it.id !in keep
            }
        }
        override fun pruneQualifiedThroughputSamples(
            hostName: String,
            protocol: String,
            networkType: String,
            wifiSsid: String?,
        ) {
            val keep = events.filter {
                it.hostName == hostName && it.protocol == protocol &&
                    it.networkType == networkType &&
                    (it.wifiSsid ?: "") == (wifiSsid ?: "") &&
                    it.eventType == HistoryEventType.THROUGHPUT_SAMPLE.name &&
                    it.trafficSessionQualified
            }.sortedByDescending { it.createdAt }.take(1).map { it.id }.toSet()
            events.removeAll {
                it.hostName == hostName && it.protocol == protocol &&
                    it.networkType == networkType &&
                    (it.wifiSsid ?: "") == (wifiSsid ?: "") &&
                    it.eventType == HistoryEventType.THROUGHPUT_SAMPLE.name &&
                    it.trafficSessionQualified &&
                    it.id !in keep
            }
        }
        override fun pruneOldThroughputSamples(before: Long) = Unit

        override fun summary(hostName: String): ServerHistorySummary? = summaries[hostName]

        override fun protocols(hostName: String): List<ServerProtocolSummary> =
            protocols.filterKeys { it.first == hostName }.values.toList()

        override fun wifiNamesFor(hostName: String, limit: Int): List<String> =
            ssidSummaries.values.filter { it.hostName == hostName }
                .sortedByDescending { it.lastObservedAt }.take(limit).map { it.wifiSsid }

        override fun protocolSummary(hostName: String, protocol: String): ServerProtocolSummary? =
            protocols[hostName to protocol]

        override fun eventsFor(hostName: String, limit: Int): List<ServerHistoryEvent> =
            events.filter { it.hostName == hostName }
                .sortedByDescending { it.createdAt }
                .take(limit)

        override fun clearEventWifiSsidValues(): Int {
            val changed = events.count { it.wifiSsid != null }
            events.replaceAll { it.copy(wifiSsid = null) }
            return changed
        }
        override fun clearWifiSsidSummaries(): Int {
            val count = ssidSummaries.size
            ssidSummaries.clear()
            return count
        }
        override fun allSummaries(): List<ServerHistorySummary> = summaries.values.toList()
        override fun allProtocolSummaries(): List<ServerProtocolSummary> = protocols.values.toList()
        override fun allEvents(): List<ServerHistoryEvent> = events.toList()
        override fun allPerformanceSummaries(): List<ServerPerformanceSummary> = performance.values.toList()
        override fun allWifiSsidSummaries(): List<ServerHistoryWifiSsidSummary> = ssidSummaries.values.toList()
        override fun clearSummaries() = summaries.clear()
        override fun clearProtocolSummaries() = protocols.clear()
        override fun clearEvents() = events.clear()
        override fun clearPerformanceSummaries() = performance.clear()
        override fun insertSummaries(rows: List<ServerHistorySummary>) { rows.forEach { summaries[it.hostName] = it } }
        override fun insertProtocolSummaries(rows: List<ServerProtocolSummary>) { rows.forEach { protocols[it.hostName to it.protocol] = it } }
        override fun insertEvents(rows: List<ServerHistoryEvent>) { rows.forEach { insertEvent(it) } }
        override fun insertPerformanceSummaries(rows: List<ServerPerformanceSummary>) { rows.forEach { performance[Triple(it.hostName, it.protocol, it.networkType)] = it } }
        override fun insertWifiSsidSummaries(rows: List<ServerHistoryWifiSsidSummary>) { rows.forEach { ssidSummaries[it.hostName to it.wifiSsid] = it } }
        override fun clearWifiSsidValues(): Int = clearEventWifiSsidValues() + clearWifiSsidSummaries()

        override fun eventCount(): Long = events.size.toLong()

        override fun summaryCount(): Int = summaries.size

        override fun countToken(token: String, eventType: String): Int =
            events.count { it.attemptToken == token && it.eventType == eventType }

        override fun upsertSummary(row: ServerHistorySummary) {
            summaryWrites++
            summaries[row.hostName] = row
        }

        override fun upsertProtocol(row: ServerProtocolSummary) {
            protocolWrites++
            protocols[row.hostName to row.protocol] = row
        }

        override fun upsertPerformance(row: ServerPerformanceSummary) {
            performance[Triple(row.hostName, row.protocol, row.networkType)] = row
        }

        override fun insertEvent(row: ServerHistoryEvent) {
            eventWrites++
            events += row.copy(id = nextEventId++)
        }

        /** BLOCK v1.0.75 (D-8): mirrors the real single-UPDATE aging. */
        override fun insertMissingSummaries(rows: List<ServerHistorySummary>) {
            rows.forEach { row -> summaries.putIfAbsent(row.hostName, row) }
        }

        override fun updateSeenSummaries(hostNames: List<String>, marker: Long): Int {
            var changed = 0
            hostNames.forEach { host ->
                val current = summaries[host] ?: return@forEach
                summaries[host] = current.copy(
                    lastRefreshSeenAt = marker,
                    firstListedAt = current.firstListedAt ?: marker,
                    missedRefreshCount = 0,
                )
                changed++
            }
            return changed
        }

        override fun incrementMissedRefresh(marker: Long) {
            for ((host, row) in summaries.entries.toList()) {
                val seen = row.lastRefreshSeenAt
                if (seen == null || seen < marker) {
                    summaries[host] = row.copy(missedRefreshCount = row.missedRefreshCount + 1)
                }
            }
        }

        fun apply(record: HistoryRecord) {
            // Mirror the real transaction's body so the fake observes the same
            // call sequence the Room implementation would make.
            transactionDepth++
            maxTransactionDepth = maxOf(maxTransactionDepth, transactionDepth)
            try {
                record(record)
            } finally {
                transactionDepth--
            }
        }
    }

    private fun record(
        eventType: HistoryEventType = HistoryEventType.PROTOCOL_ATTEMPT,
        outcome: HistoryOutcome = HistoryOutcome.NEUTRAL,
        reason: String? = null,
        network: NetworkType = NetworkType.WIFI,
        protocol: String? = "openvpn_udp",
        at: Long = 1_000L,
        token: String? = null,
        host: String = "vpn.example.com",
        trafficSessionQualified: Boolean = eventType == HistoryEventType.CONNECTED,
    ) = HistoryRecord(
        hostName = host,
        ip = "1.2.3.4",
        eventType = eventType,
        outcome = outcome,
        networkType = network,
        protocol = protocol,
        token = token,
        durationMs = 250L,
        failureReason = reason,
        at = at,
        trafficSessionQualified = trafficSessionQualified,
    )

    // ---------------------------------------------------------------------
    // Atomicity — one record, one set of writes
    // ---------------------------------------------------------------------

    @Test
    fun `one record writes exactly one summary one protocol row and one event`() {
        val dao = FakeHistoryDao()
        dao.apply(record(HistoryEventType.CONNECTED, HistoryOutcome.SUCCESS, token = "run|srv|proto"))

        assertEquals(1, dao.summaryWrites)
        assertEquals(1, dao.protocolWrites)
        assertEquals(1, dao.eventWrites)
        assertEquals(1, dao.summaries.size)
        assertEquals(1, dao.protocols.size)
        assertEquals(1, dao.events.size)
    }

    @Test
    fun `a server-level event writes a summary and an event but no protocol row`() {
        val dao = FakeHistoryDao()
        dao.apply(
            record(
                HistoryEventType.SERVER_ABANDONED,
                HistoryOutcome.FAILURE,
                reason = HistoryFailureReason.SERVER_REJECTED,
                protocol = null,
            ),
        )
        assertEquals(1, dao.summaryWrites)
        assertEquals(0, dao.protocolWrites)
        assertEquals(1, dao.eventWrites)
    }

    @Test
    fun `a record with no protocol writes a summary and an event but no protocol row`() {
        val dao = FakeHistoryDao()
        dao.apply(record(HistoryEventType.PROTOCOL_ATTEMPT, protocol = null))
        assertEquals(1, dao.summaryWrites)
        assertEquals(0, dao.protocolWrites)
        assertEquals(1, dao.eventWrites)
    }

    @Test
    fun `the event row carries every field of the record`() {
        val dao = FakeHistoryDao()
        dao.apply(
            record(
                HistoryEventType.PROTOCOL_ATTEMPT,
                HistoryOutcome.FAILURE,
                reason = HistoryFailureReason.SERVER_REJECTED,
                network = NetworkType.CELLULAR,
                protocol = "softether_tcp",
                at = 4_242L,
                token = "run|srv|softether_tcp",
            ),
        )
        val event = dao.events.single()
        assertEquals("vpn.example.com", event.hostName)
        assertEquals("1.2.3.4", event.ip)
        assertEquals(HistoryEventType.PROTOCOL_ATTEMPT.name, event.eventType)
        assertEquals(HistoryOutcome.FAILURE.name, event.outcome)
        assertEquals(NetworkType.CELLULAR.name, event.networkType)
        assertEquals("softether_tcp", event.protocol)
        assertEquals("run|srv|softether_tcp", event.attemptToken)
        assertEquals(250L, event.durationMs)
        assertEquals(HistoryFailureReason.SERVER_REJECTED, event.failureReason)
        assertEquals(4_242L, event.createdAt)
        // Reserved with no producer (OD-5): always null.
        assertNull(event.qualityResult)
    }

    @Test
    fun `opt out clears SSID metadata but preserves diagnostic events`() {
        val dao = FakeHistoryDao()
        dao.apply(record().copy(wifiSsid = "Office Wi-Fi"))
        dao.apply(record(at = 2_000L).copy(wifiSsid = "Office Wi-Fi"))

        assertEquals(2, dao.clearWifiSsidValues())
        assertEquals(2, dao.eventCount())
        assertTrue(dao.events.all { it.wifiSsid == null })
        assertEquals(1, dao.summaryCount())
    }

    @Test
    fun `qualified traffic and attributable failure update compact SSID evidence`() {
        val dao = FakeHistoryDao()
        val success = record(
            eventType = HistoryEventType.THROUGHPUT_SAMPLE,
            outcome = HistoryOutcome.NEUTRAL,
            at = 10_000L,
            token = "ssid-session",
        ).copy(
            wifiSsid = "Office Wi-Fi",
            trafficSessionQualified = true,
            inboundBytes = 10_000L,
            outboundBytes = 2_000L,
        )
        dao.apply(success)
        dao.apply(
            record(
                eventType = HistoryEventType.SERVER_ABANDONED,
                outcome = HistoryOutcome.FAILURE,
                at = 20_000L,
            ).copy(wifiSsid = "Office Wi-Fi"),
        )

        val aggregate = dao.wifiSsidSummary("vpn.example.com", "Office Wi-Fi")
        assertEquals(10_000L, aggregate?.lastQualifiedSuccessAt)
        assertEquals(20_000L, aggregate?.lastServerFailureAt)
    }

    @Test
    fun `SSID cleanup clears compact identifiers as well as diagnostic snapshots`() {
        val dao = FakeHistoryDao()
        dao.apply(record(eventType = HistoryEventType.THROUGHPUT_SAMPLE).copy(
            wifiSsid = "Office Wi-Fi",
            trafficSessionQualified = true,
        ))

        dao.clearWifiSsidValues()

        assertTrue(dao.ssidSummaries.isEmpty())
        assertTrue(dao.events.all { it.wifiSsid == null })
    }

    @Test
    fun `diagnostic events are bounded independently from ranking aggregates`() {
        val dao = FakeHistoryDao()
        repeat(45) { index ->
            dao.apply(record(
                eventType = HistoryEventType.PROTOCOL_ATTEMPT,
                at = 1_000L + index,
                token = "attempt-$index",
            ))
        }

        assertEquals(30, dao.events.count { it.eventType == HistoryEventType.PROTOCOL_ATTEMPT.name })
        assertEquals(1, dao.summaryCount())
    }

    @Test
    fun `sink does not persist a previously captured SSID after opt out`() = runBlocking {
        val dao = FakeHistoryDao()
        val sink = RoomServerHistorySink(dao, log = {}, wifiSsidEnabled = { false })

        sink.record(record().copy(wifiSsid = "Office Wi-Fi"))

        assertEquals(1, dao.eventCount())
        assertNull(dao.events.single().wifiSsid)
    }

    // ---------------------------------------------------------------------
    // Idempotency (OD-9)
    // ---------------------------------------------------------------------

    @Test
    fun `a repeated success with the same token is a no-op`() {
        val dao = FakeHistoryDao()
        dao.apply(record(HistoryEventType.CONNECTED, HistoryOutcome.SUCCESS, token = "run|srv|proto"))
        dao.apply(record(HistoryEventType.CONNECTED, HistoryOutcome.SUCCESS, token = "run|srv|proto", at = 2_000L))

        assertEquals(1, dao.eventWrites)
        assertEquals(1, dao.summaries.getValue("vpn.example.com").successCount)
    }

    @Test
    fun `a success with a different token is a second success`() {
        val dao = FakeHistoryDao()
        dao.apply(record(HistoryEventType.CONNECTED, HistoryOutcome.SUCCESS, token = "run1|srv|proto"))
        dao.apply(record(HistoryEventType.CONNECTED, HistoryOutcome.SUCCESS, token = "run2|srv|proto", at = 2_000L))

        assertEquals(2, dao.eventWrites)
        assertEquals(2, dao.summaries.getValue("vpn.example.com").successCount)
    }

    @Test
    fun `a success without a token is still written`() {
        // A null token means no idempotency check is possible; the write is not
        // silently dropped for lacking one.
        val dao = FakeHistoryDao()
        dao.apply(record(HistoryEventType.CONNECTED, HistoryOutcome.SUCCESS, token = null))
        assertEquals(1, dao.eventWrites)
    }

    @Test
    fun `only the success event is idempotency-checked`() {
        // Every other event type is emitted from a branch that runs once per
        // attempt by construction, so a duplicate is a real second fact.
        val dao = FakeHistoryDao()
        dao.apply(record(HistoryEventType.PROTOCOL_ATTEMPT, reason = HistoryFailureReason.TIMEOUT_UNATTRIBUTED, token = "t"))
        dao.apply(record(HistoryEventType.PROTOCOL_ATTEMPT, reason = HistoryFailureReason.TIMEOUT_UNATTRIBUTED, token = "t", at = 2_000L))
        assertEquals(2, dao.eventWrites)
        assertEquals(2, dao.summaries.getValue("vpn.example.com").timeoutCount)
    }

    // ---------------------------------------------------------------------
    // Identity hygiene
    // ---------------------------------------------------------------------

    @Test
    fun `a blank identity is dropped rather than written`() {
        val dao = FakeHistoryDao()
        dao.apply(record(host = "   "))
        assertEquals(0, dao.summaryWrites)
        assertEquals(0, dao.eventWrites)
        assertEquals(0, dao.summaries.size)
    }

    @Test
    fun `distinct identities never share a row`() {
        val dao = FakeHistoryDao()
        dao.apply(record(HistoryEventType.CONNECTED, HistoryOutcome.SUCCESS, host = "a.example.com", token = "t1"))
        dao.apply(record(HistoryEventType.CONNECTED, HistoryOutcome.SUCCESS, host = "b.example.com", token = "t2", at = 2_000L))
        assertEquals(2, dao.summaries.size)
        assertEquals(1, dao.summaries.getValue("a.example.com").successCount)
        assertEquals(1, dao.summaries.getValue("b.example.com").successCount)
    }

    // ---------------------------------------------------------------------
    // Error containment (F.29 §17)
    // ---------------------------------------------------------------------

    @Test
    fun `a throwing sink is contained and reported`() {
        var logged: String? = null
        val sink = RoomServerHistorySink(
            dao = ThrowingDao(),
            log = { logged = it },
        )
        // A fake that throws on the very first read inside record().
        runBlocking {
            sink.record(record(HistoryEventType.CONNECTED, HistoryOutcome.SUCCESS, token = "t"))
        }
        assertTrue("a failure must be logged, got: $logged", logged?.contains("History write failed") == true)
    }

    @Test
    fun `a sink failure never rethrows`() {
        val sink = RoomServerHistorySink(
            dao = ThrowingDao(),
            log = { },
        )
        runBlocking {
            // Must return normally rather than propagate.
            sink.record(record(HistoryEventType.CONNECTED, HistoryOutcome.SUCCESS, token = "t"))
        }
    }

    @Test
    fun `a blank identity never reaches the dao`() {
        val dao = FakeHistoryDao()
        val sink = RoomServerHistorySink(dao = dao, log = { })
        runBlocking { sink.record(record(host = "  ")) }
        assertEquals(0, dao.summaryWrites)
        assertEquals(0, dao.eventWrites)
    }

    @Test
    fun `a cancelled sink write is rethrown rather than reported as a failure`() {
        val sink = RoomServerHistorySink(
            dao = CancellingDao(),
            log = { error("a cancellation must not be logged as a write failure") },
        )
        var rethrown = false
        runBlocking {
            try {
                sink.record(record(HistoryEventType.CONNECTED, HistoryOutcome.SUCCESS, token = "t"))
            } catch (e: CancellationException) {
                rethrown = true
            }
        }
        // Swallowing a CancellationException would turn a cancelled write into
        // "the write succeeded" and break the caller's structured concurrency.
        assertTrue("the cancellation must survive the sink", rethrown)
    }

    @Test
    fun `a database error is not reported as a cancellation`() {
        val sink = RoomServerHistorySink(
            dao = ThrowingDao(),
            log = { },
        )
        var rethrown = false
        runBlocking {
            try {
                sink.record(record(HistoryEventType.CONNECTED, HistoryOutcome.SUCCESS, token = "t"))
            } catch (e: CancellationException) {
                rethrown = true
            }
        }
        assertFalse(rethrown)
    }

    @Test
    fun `throughput samples are event-only and do not alter health summaries`() {
        val dao = FakeHistoryDao()
        dao.apply(
            record(
                eventType = HistoryEventType.THROUGHPUT_SAMPLE,
                outcome = HistoryOutcome.NEUTRAL,
            ).copy(qualityResult = "12500000"),
        )

        assertEquals(0, dao.summaryWrites)
        assertEquals(0, dao.protocolWrites)
        assertEquals(1, dao.eventWrites)
        assertEquals("12500000", dao.events.single().qualityResult)
    }

    @Test
    fun `traffic-qualified samples update success and performance once per session token`() {
        val dao = FakeHistoryDao()
        val sample = record(
            eventType = HistoryEventType.THROUGHPUT_SAMPLE,
            outcome = HistoryOutcome.NEUTRAL,
            token = "traffic-session-1",
        ).copy(
            inboundBytes = 20_000L,
            outboundBytes = 2_000L,
            qualityResult = "58_666",
            trafficSessionQualified = true,
        )

        dao.apply(sample)
        dao.apply(sample.copy(at = sample.at + 3_000L))

        assertEquals(1, dao.summaries["vpn.example.com"]?.successCount)
        assertEquals(1, dao.protocols["vpn.example.com" to "openvpn_udp"]?.successCount)
        val performance = dao.performance[Triple("vpn.example.com", "openvpn_udp", "WIFI")]
        assertEquals(1, performance?.trafficSessionCount)
        assertEquals(44_000L, performance?.totalTrafficBytes)
    }

    @Test
    fun `the sink runs the dao write off the calling thread`() = runBlocking {
        val inner = FakeHistoryDao()
        val callerThread = Thread.currentThread().name
        var daoThread: String? = null
        // A concrete wrapper rather than `by` delegation: delegation would route
        // the default `record` body to the INNER dao's own insertEvent, so the
        // override would never run and the test would prove nothing.
        val spied = object : ServerHistoryDao {
            override fun insertEvent(row: ServerHistoryEvent) {
                daoThread = Thread.currentThread().name
                inner.insertEvent(row)
            }
            override fun historyViews(): List<ServerHistoryView> = inner.historyViews()
            override fun throughputSamplesSince(
                networkType: String,
                since: Long,
                limit: Int,
            ): List<ServerThroughputSampleView> = inner.throughputSamplesSince(networkType, since, limit)
            override fun performanceViews(networkType: String): List<ServerPerformanceView> = inner.performanceViews(networkType)
            override fun performanceSummary(hostName: String, protocol: String, networkType: String): ServerPerformanceSummary? =
                inner.performanceSummary(hostName, protocol, networkType)
            override fun countQualifiedTrafficSession(token: String): Int = inner.countQualifiedTrafficSession(token)
            override fun wifiSsidHistoryViews(ssid: String): List<ServerWifiSsidHistoryView> = inner.wifiSsidHistoryViews(ssid)
            override fun wifiSsidSummary(hostName: String, ssid: String): ServerHistoryWifiSsidSummary? = inner.wifiSsidSummary(hostName, ssid)
            override fun upsertWifiSsidSummary(row: ServerHistoryWifiSsidSummary) = inner.upsertWifiSsidSummary(row)
            override fun pruneWifiSsidSummaries(hostName: String) = inner.pruneWifiSsidSummaries(hostName)
            override fun pruneDiagnosticEvents(hostName: String) = inner.pruneDiagnosticEvents(hostName)
            override fun recentQualifiedSessionsForNetwork(networkType: String, limit: Int): List<NetworkProtocolSuccessView> =
                inner.recentQualifiedSessionsForNetwork(networkType, limit)
            override fun recentQualifiedSessionsForWifiSsid(ssid: String, limit: Int): List<NetworkProtocolSuccessView> =
                inner.recentQualifiedSessionsForWifiSsid(ssid, limit)
            override fun pruneThroughputSamples(hostName: String, protocol: String, networkType: String) =
                inner.pruneThroughputSamples(hostName, protocol, networkType)
            override fun pruneQualifiedThroughputSamples(hostName: String, protocol: String, networkType: String, wifiSsid: String?) =
                inner.pruneQualifiedThroughputSamples(hostName, protocol, networkType, wifiSsid)
            override fun pruneOldThroughputSamples(before: Long) = inner.pruneOldThroughputSamples(before)
            override fun summary(hostName: String): ServerHistorySummary? = inner.summary(hostName)
            override fun protocols(hostName: String): List<ServerProtocolSummary> = inner.protocols(hostName)
            override fun wifiNamesFor(hostName: String, limit: Int): List<String> = inner.wifiNamesFor(hostName, limit)
            override fun protocolSummary(hostName: String, protocol: String): ServerProtocolSummary? =
                inner.protocolSummary(hostName, protocol)
            override fun eventsFor(hostName: String, limit: Int): List<ServerHistoryEvent> =
                inner.eventsFor(hostName, limit)
            override fun clearEventWifiSsidValues(): Int = inner.clearEventWifiSsidValues()
            override fun clearWifiSsidSummaries(): Int = inner.clearWifiSsidSummaries()
            override fun clearWifiSsidValues(): Int = inner.clearWifiSsidValues()
            override fun eventCount(): Long = inner.eventCount()
            override fun summaryCount(): Int = inner.summaryCount()
            override fun countToken(token: String, eventType: String): Int = inner.countToken(token, eventType)
            override fun upsertSummary(row: ServerHistorySummary) = inner.upsertSummary(row)
            override fun upsertProtocol(row: ServerProtocolSummary) = inner.upsertProtocol(row)
            override fun upsertPerformance(row: ServerPerformanceSummary) = inner.upsertPerformance(row)
            override fun insertMissingSummaries(rows: List<ServerHistorySummary>) = inner.insertMissingSummaries(rows)
            override fun updateSeenSummaries(hostNames: List<String>, marker: Long): Int =
                inner.updateSeenSummaries(hostNames, marker)
            override fun incrementMissedRefresh(marker: Long) = inner.incrementMissedRefresh(marker)
            override fun allSummaries(): List<ServerHistorySummary> = inner.allSummaries()
            override fun allProtocolSummaries(): List<ServerProtocolSummary> = inner.allProtocolSummaries()
            override fun allEvents(): List<ServerHistoryEvent> = inner.allEvents()
            override fun allPerformanceSummaries(): List<ServerPerformanceSummary> = inner.allPerformanceSummaries()
            override fun allWifiSsidSummaries(): List<ServerHistoryWifiSsidSummary> = inner.allWifiSsidSummaries()
            override fun clearSummaries() = inner.clearSummaries()
            override fun clearProtocolSummaries() = inner.clearProtocolSummaries()
            override fun clearEvents() = inner.clearEvents()
            override fun clearPerformanceSummaries() = inner.clearPerformanceSummaries()
            override fun insertSummaries(rows: List<ServerHistorySummary>) = inner.insertSummaries(rows)
            override fun insertProtocolSummaries(rows: List<ServerProtocolSummary>) = inner.insertProtocolSummaries(rows)
            override fun insertEvents(rows: List<ServerHistoryEvent>) = inner.insertEvents(rows)
            override fun insertPerformanceSummaries(rows: List<ServerPerformanceSummary>) = inner.insertPerformanceSummaries(rows)
            override fun insertWifiSsidSummaries(rows: List<ServerHistoryWifiSsidSummary>) = inner.insertWifiSsidSummaries(rows)
        }
        val spiedSink = RoomServerHistorySink(dao = spied, log = { })
        withContext(Dispatchers.Default) {
            spiedSink.record(record(HistoryEventType.CONNECTED, HistoryOutcome.SUCCESS, token = "t"))
        }
        assertTrue("the DAO must be written from another thread", daoThread != null && daoThread != callerThread)
    }

    /** A DAO that throws on every call, for the containment tests. */
    private class ThrowingDao : ServerHistoryDao {
        override fun historyViews(): List<ServerHistoryView> = throw IllegalStateException("locked")
        override fun throughputSamplesSince(networkType: String, since: Long, limit: Int): List<ServerThroughputSampleView> =
            throw IllegalStateException("locked")
        override fun performanceViews(networkType: String): List<ServerPerformanceView> = throw IllegalStateException("locked")
        override fun performanceSummary(hostName: String, protocol: String, networkType: String): ServerPerformanceSummary? =
            throw IllegalStateException("locked")
        override fun countQualifiedTrafficSession(token: String): Int = throw IllegalStateException("locked")
        override fun wifiSsidHistoryViews(ssid: String): List<ServerWifiSsidHistoryView> = throw IllegalStateException("locked")
        override fun wifiSsidSummary(hostName: String, ssid: String): ServerHistoryWifiSsidSummary? = throw IllegalStateException("locked")
        override fun upsertWifiSsidSummary(row: ServerHistoryWifiSsidSummary) = throw IllegalStateException("locked")
        override fun pruneWifiSsidSummaries(hostName: String) = throw IllegalStateException("locked")
        override fun pruneDiagnosticEvents(hostName: String) = throw IllegalStateException("locked")
        override fun recentQualifiedSessionsForNetwork(networkType: String, limit: Int): List<NetworkProtocolSuccessView> =
            throw IllegalStateException("locked")
        override fun recentQualifiedSessionsForWifiSsid(ssid: String, limit: Int): List<NetworkProtocolSuccessView> =
            throw IllegalStateException("locked")
        override fun pruneThroughputSamples(hostName: String, protocol: String, networkType: String) =
            throw IllegalStateException("locked")
        override fun pruneQualifiedThroughputSamples(hostName: String, protocol: String, networkType: String, wifiSsid: String?) =
            throw IllegalStateException("locked")
        override fun pruneOldThroughputSamples(before: Long) = throw IllegalStateException("locked")
        override fun summary(hostName: String): ServerHistorySummary? = throw IllegalStateException("locked")
        override fun protocols(hostName: String): List<ServerProtocolSummary> = throw IllegalStateException("locked")
        override fun wifiNamesFor(hostName: String, limit: Int): List<String> = throw IllegalStateException("locked")
        override fun protocolSummary(hostName: String, protocol: String): ServerProtocolSummary? =
            throw IllegalStateException("locked")
        override fun eventsFor(hostName: String, limit: Int): List<ServerHistoryEvent> =
            throw IllegalStateException("locked")
        override fun clearEventWifiSsidValues(): Int = throw IllegalStateException("locked")
        override fun clearWifiSsidSummaries(): Int = throw IllegalStateException("locked")
        override fun clearWifiSsidValues(): Int = throw IllegalStateException("locked")
        override fun eventCount(): Long = throw IllegalStateException("locked")
        override fun summaryCount(): Int = throw IllegalStateException("locked")
        override fun countToken(token: String, eventType: String): Int = throw IllegalStateException("locked")
        override fun upsertSummary(row: ServerHistorySummary) = throw IllegalStateException("locked")
        override fun upsertProtocol(row: ServerProtocolSummary) = throw IllegalStateException("locked")
        override fun upsertPerformance(row: ServerPerformanceSummary) = throw IllegalStateException("locked")
        override fun insertMissingSummaries(rows: List<ServerHistorySummary>) = throw IllegalStateException("locked")
        override fun updateSeenSummaries(hostNames: List<String>, marker: Long): Int = throw IllegalStateException("locked")
        override fun incrementMissedRefresh(marker: Long) = throw IllegalStateException("locked")
        override fun insertEvent(row: ServerHistoryEvent) = throw IllegalStateException("locked")
        override fun allSummaries(): List<ServerHistorySummary> = throw IllegalStateException("locked")
        override fun allProtocolSummaries(): List<ServerProtocolSummary> = throw IllegalStateException("locked")
        override fun allEvents(): List<ServerHistoryEvent> = throw IllegalStateException("locked")
        override fun allPerformanceSummaries(): List<ServerPerformanceSummary> = throw IllegalStateException("locked")
        override fun allWifiSsidSummaries(): List<ServerHistoryWifiSsidSummary> = throw IllegalStateException("locked")
        override fun clearSummaries() = throw IllegalStateException("locked")
        override fun clearProtocolSummaries() = throw IllegalStateException("locked")
        override fun clearEvents() = throw IllegalStateException("locked")
        override fun clearPerformanceSummaries() = throw IllegalStateException("locked")
        override fun insertSummaries(rows: List<ServerHistorySummary>) = throw IllegalStateException("locked")
        override fun insertProtocolSummaries(rows: List<ServerProtocolSummary>) = throw IllegalStateException("locked")
        override fun insertEvents(rows: List<ServerHistoryEvent>) = throw IllegalStateException("locked")
        override fun insertPerformanceSummaries(rows: List<ServerPerformanceSummary>) = throw IllegalStateException("locked")
        override fun insertWifiSsidSummaries(rows: List<ServerHistoryWifiSsidSummary>) = throw IllegalStateException("locked")
    }

    /** A DAO whose write is cancelled, for the cancellation test. */
    private class CancellingDao : ServerHistoryDao {
        override fun historyViews(): List<ServerHistoryView> = emptyList()
        override fun throughputSamplesSince(networkType: String, since: Long, limit: Int): List<ServerThroughputSampleView> =
            emptyList()
        override fun performanceViews(networkType: String): List<ServerPerformanceView> = emptyList()
        override fun performanceSummary(hostName: String, protocol: String, networkType: String): ServerPerformanceSummary? = null
        override fun countQualifiedTrafficSession(token: String): Int = 0
        override fun wifiSsidHistoryViews(ssid: String): List<ServerWifiSsidHistoryView> = emptyList()
        override fun wifiSsidSummary(hostName: String, ssid: String): ServerHistoryWifiSsidSummary? = null
        override fun upsertWifiSsidSummary(row: ServerHistoryWifiSsidSummary) = Unit
        override fun pruneWifiSsidSummaries(hostName: String) = Unit
        override fun pruneDiagnosticEvents(hostName: String) = Unit
        override fun recentQualifiedSessionsForNetwork(networkType: String, limit: Int): List<NetworkProtocolSuccessView> =
            emptyList()
        override fun recentQualifiedSessionsForWifiSsid(ssid: String, limit: Int): List<NetworkProtocolSuccessView> =
            emptyList()
        override fun pruneThroughputSamples(hostName: String, protocol: String, networkType: String) = Unit
        override fun pruneQualifiedThroughputSamples(hostName: String, protocol: String, networkType: String, wifiSsid: String?) = Unit
        override fun pruneOldThroughputSamples(before: Long) = Unit
        override fun summary(hostName: String): ServerHistorySummary? = null
        override fun protocols(hostName: String): List<ServerProtocolSummary> = emptyList()
        override fun wifiNamesFor(hostName: String, limit: Int): List<String> = emptyList()
        override fun protocolSummary(hostName: String, protocol: String): ServerProtocolSummary? = null
        override fun eventsFor(hostName: String, limit: Int): List<ServerHistoryEvent> = emptyList()
        override fun clearEventWifiSsidValues(): Int = 0
        override fun clearWifiSsidSummaries(): Int = 0
        override fun clearWifiSsidValues(): Int = 0
        override fun eventCount(): Long = 0L
        override fun summaryCount(): Int = 0
        override fun countToken(token: String, eventType: String): Int = 0
        override fun upsertSummary(row: ServerHistorySummary) = Unit
        override fun upsertProtocol(row: ServerProtocolSummary) = Unit
        override fun upsertPerformance(row: ServerPerformanceSummary) = Unit
        override fun insertMissingSummaries(rows: List<ServerHistorySummary>) = Unit
        override fun updateSeenSummaries(hostNames: List<String>, marker: Long): Int = 0
        override fun incrementMissedRefresh(marker: Long) = Unit
        override fun insertEvent(row: ServerHistoryEvent) = throw CancellationException("cancelled")
        override fun allSummaries(): List<ServerHistorySummary> = emptyList()
        override fun allProtocolSummaries(): List<ServerProtocolSummary> = emptyList()
        override fun allEvents(): List<ServerHistoryEvent> = emptyList()
        override fun allPerformanceSummaries(): List<ServerPerformanceSummary> = emptyList()
        override fun allWifiSsidSummaries(): List<ServerHistoryWifiSsidSummary> = emptyList()
        override fun clearSummaries() = Unit
        override fun clearProtocolSummaries() = Unit
        override fun clearEvents() = Unit
        override fun clearPerformanceSummaries() = Unit
        override fun insertSummaries(rows: List<ServerHistorySummary>) = Unit
        override fun insertProtocolSummaries(rows: List<ServerProtocolSummary>) = Unit
        override fun insertEvents(rows: List<ServerHistoryEvent>) = Unit
        override fun insertPerformanceSummaries(rows: List<ServerPerformanceSummary>) = Unit
        override fun insertWifiSsidSummaries(rows: List<ServerHistoryWifiSsidSummary>) = Unit
    }
    @Test
    fun `an unqualified handshake is persisted without counting success`() {
        val dao = FakeHistoryDao()
        dao.apply(
            record(
                HistoryEventType.CONNECTED,
                HistoryOutcome.SUCCESS,
                token = "handshake-only",
                trafficSessionQualified = false,
            ),
        )
        assertEquals(0, dao.summaries.getValue("vpn.example.com").successCount)
        assertNull(dao.summaries.getValue("vpn.example.com").lastSuccessAt)
        assertTrue(dao.events.any { it.eventType == HistoryEventType.CONNECTED.name })
        assertTrue(dao.protocols.isEmpty())
    }

}
