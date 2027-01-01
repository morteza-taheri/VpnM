package vn.unlimit.vpngate.history

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction

/**
 * F.29 — the only writer of the server-history tables.
 *
 * The single write path is [record]: it reads the current rows, applies the pure
 * arithmetic in [HistoryCounters], upserts both summaries and appends one event,
 * **all inside one Room transaction**. A crash or a thrown error can therefore
 * never leave a counter updated without its event, or an event without its
 * counter.
 *
 * Reads are bounded on purpose (F.29 §10.3):
 *  - [historyViews] is the *only* thing Auto Mode's ranking reads, and it is one
 *    query over one row per server — never the event table;
 *  - [eventsFor] is for diagnosis, always `LIMIT`-ed.
 */
@Dao
interface ServerHistoryDao {


    // ---------------------------------------------------------------------
    // Reads used by Auto Mode's ranking — one query, narrow projection.
    // ---------------------------------------------------------------------

    /**
     * Every summary as the narrow ordering view.
     *
     * `IFNULL(lastSuccessAt, 0)` is not cosmetic: the column is nullable in the
     * schema (a server that never connected has no timestamp) while the view's
     * field is a primitive, so the query states the sentinel explicitly instead
     * of letting Room hand a NULL to a `Long`.
     */
    @Query(
        "SELECT hostName AS hostName, " +
            "successCount AS successCount, " +
            "failureCount AS failureCount, " +
            "consecutiveFailures AS consecutiveFailures, " +
            "IFNULL(lastSuccessAt, 0) AS lastSuccessAt, " +
            "wifiSuccessCount AS wifiSuccessCount, " +
            "cellularSuccessCount AS cellularSuccessCount, " +
            "unknownNetworkSuccessCount AS unknownNetworkSuccessCount, " +
            "timeoutCount AS timeoutCount, " +
            "qualityRejectionCount AS qualityRejectionCount, " +
            "wifiConsecutiveFailures AS wifiConsecutiveFailures, " +
            "cellularConsecutiveFailures AS cellularConsecutiveFailures, " +
            "unknownConsecutiveFailures AS unknownConsecutiveFailures, " +
            "lastRefreshSeenAt AS lastRefreshSeenAt, " +
            "firstListedAt AS firstListedAt, " +
            "lastSuccessProtocol AS lastSuccessProtocol, " +
            "lastAttemptAt AS lastAttemptAt, " +
            "missedRefreshCount AS missedRefreshCount, " +
            "wifiLastFailureAt AS wifiLastFailureAt, " +
            "cellularLastFailureAt AS cellularLastFailureAt, " +
            "unknownLastFailureAt AS unknownLastFailureAt " +
            "FROM server_history_summary",
    )
    fun historyViews(): List<ServerHistoryView>

    /**
     * SSID ranking reads the compact aggregate, never the diagnostic event log.
     *
     * Start from every server that has any consented SSID evidence, then use
     * correlated lookups for the current SSID and the best result on another
     * Wi-Fi network. Starting from rows matching :ssid omitted servers that
     * had only ever connected successfully on a different Wi-Fi network; those
     * servers were incorrectly classified as unexplored instead of OTHER_WIFI.
     */
    @Query(
        "SELECT hosts.hostName AS hostName, " +
            "(SELECT exact.lastQualifiedSuccessAt FROM server_history_wifi_ssid AS exact " +
            "WHERE exact.hostName = hosts.hostName AND exact.wifiSsid = :ssid LIMIT 1) AS lastQualifiedSuccessAt, " +
            "(SELECT exact.lastServerFailureAt FROM server_history_wifi_ssid AS exact " +
            "WHERE exact.hostName = hosts.hostName AND exact.wifiSsid = :ssid LIMIT 1) AS lastServerFailureAt, " +
            "(SELECT MAX(other.lastQualifiedSuccessAt) FROM server_history_wifi_ssid AS other " +
            "WHERE other.hostName = hosts.hostName AND other.wifiSsid != :ssid) AS lastOtherWifiSuccessAt " +
            "FROM (SELECT DISTINCT hostName FROM server_history_wifi_ssid) AS hosts",
    )
    fun wifiSsidHistoryViews(ssid: String): List<ServerWifiSsidHistoryView>

    @Query("SELECT * FROM server_history_wifi_ssid WHERE hostName = :hostName AND wifiSsid = :ssid")
    fun wifiSsidSummary(hostName: String, ssid: String): ServerHistoryWifiSsidSummary?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun upsertWifiSsidSummary(row: ServerHistoryWifiSsidSummary)

    /** Keep at most ten recently observed SSIDs per server. */
    @Query(
        "DELETE FROM server_history_wifi_ssid WHERE hostName = :hostName " +
            "AND wifiSsid NOT IN (SELECT wifiSsid FROM server_history_wifi_ssid " +
            "WHERE hostName = :hostName ORDER BY lastObservedAt DESC, wifiSsid ASC LIMIT 10)",
    )
    fun pruneWifiSsidSummaries(hostName: String)

    /** Latest throughput windows for one physical network; bounded to recent observations. */
    @Query(
        "SELECT hostName AS hostName, protocol AS protocol, networkType AS networkType, " +
            "qualityResult AS qualityResult, createdAt AS createdAt " +
            "FROM server_history_event WHERE eventType = 'THROUGHPUT_SAMPLE' " +
            "AND networkType = :networkType AND createdAt >= :since AND protocol IS NOT NULL " +
            "ORDER BY createdAt DESC, id DESC LIMIT :limit",
    )
    fun throughputSamplesSince(networkType: String, since: Long, limit: Int): List<ServerThroughputSampleView>

    /** Behavioural aggregates for one physical network, split by protocol. */
    @Query(
        "SELECT hostName AS hostName, protocol AS protocol, networkType AS networkType, " +
            "trafficSessionCount AS trafficSessionCount, totalTrafficBytes AS totalTrafficBytes, " +
            "averageTrafficBps AS averageTrafficBps, peakTrafficBps AS peakTrafficBps, " +
            "lastTrafficAt AS lastTrafficAt FROM server_performance_summary " +
            "WHERE networkType = :networkType",
    )
    fun performanceViews(networkType: String): List<ServerPerformanceView>

    /**
     * Most recent traffic-qualified (hostName, protocol) sessions for a physical
     * network type (e.g. CELLULAR or WIFI), ordered newest first.
     */
    @Query(
        "SELECT hostName AS hostName, protocol AS protocol, MAX(createdAt) AS lastSuccessAt " +
            "FROM server_history_event WHERE eventType = 'THROUGHPUT_SAMPLE' " +
            "AND trafficSessionQualified = 1 AND networkType = :networkType AND protocol IS NOT NULL " +
            "GROUP BY hostName, protocol ORDER BY lastSuccessAt DESC LIMIT :limit",
    )
    fun recentQualifiedSessionsForNetwork(networkType: String, limit: Int = 100): List<NetworkProtocolSuccessView>

    /**
     * Most recent traffic-qualified (hostName, protocol) sessions for one exact
     * consented Wi-Fi SSID, ordered newest first.
     */
    @Query(
        "SELECT hostName AS hostName, protocol AS protocol, MAX(createdAt) AS lastSuccessAt " +
            "FROM server_history_event WHERE eventType = 'THROUGHPUT_SAMPLE' " +
            "AND trafficSessionQualified = 1 AND networkType = 'WIFI' AND wifiSsid = :ssid " +
            "AND protocol IS NOT NULL GROUP BY hostName, protocol ORDER BY lastSuccessAt DESC LIMIT :limit",
    )
    fun recentQualifiedSessionsForWifiSsid(ssid: String, limit: Int = 100): List<NetworkProtocolSuccessView>

    // ---------------------------------------------------------------------
    // Reads used by the recorder and by diagnosis.
    // ---------------------------------------------------------------------

    @Query("SELECT * FROM server_history_summary WHERE hostName = :hostName")
    fun summary(hostName: String): ServerHistorySummary?

    @Query("SELECT * FROM server_history_protocol WHERE hostName = :hostName")
    fun protocols(hostName: String): List<ServerProtocolSummary>

    @Query("SELECT * FROM server_history_protocol WHERE hostName = :hostName AND protocol = :protocol")
    fun protocolSummary(hostName: String, protocol: String): ServerProtocolSummary?

    @Query(
        "SELECT * FROM server_performance_summary WHERE hostName = :hostName " +
            "AND protocol = :protocol AND networkType = :networkType",
    )
    fun performanceSummary(hostName: String, protocol: String, networkType: String): ServerPerformanceSummary?

    @Query(
        "SELECT * FROM server_history_event WHERE hostName = :hostName " +
            "ORDER BY createdAt DESC, id DESC LIMIT :limit",
    )
    fun eventsFor(hostName: String, limit: Int): List<ServerHistoryEvent>

    /** Most recently observed distinct Wi-Fi names from the bounded aggregate. */
    @Query(
        "SELECT wifiSsid FROM server_history_wifi_ssid WHERE hostName = :hostName " +
            "ORDER BY lastObservedAt DESC LIMIT :limit",
    )
    fun wifiNamesFor(hostName: String, limit: Int): List<String>

    @Query("UPDATE server_history_event SET wifiSsid = NULL WHERE wifiSsid IS NOT NULL")
    fun clearEventWifiSsidValues(): Int

    @Query("DELETE FROM server_history_wifi_ssid")
    fun clearWifiSsidSummaries(): Int

    /** Remove all SSID identifiers from both the diagnostic and aggregate stores. */
    @Transaction
    fun clearWifiSsidValues(): Int =
        clearEventWifiSsidValues() + clearWifiSsidSummaries()

    @Query(
        "DELETE FROM server_history_event WHERE hostName = :hostName " +
            "AND eventType != 'THROUGHPUT_SAMPLE' AND id NOT IN (" +
            "SELECT id FROM server_history_event WHERE hostName = :hostName " +
            "AND eventType != 'THROUGHPUT_SAMPLE' ORDER BY createdAt DESC, id DESC LIMIT 30)",
    )
    fun pruneDiagnosticEvents(hostName: String)

    @Query("SELECT COUNT(*) FROM server_history_event")
    fun eventCount(): Long

    @Query("SELECT COUNT(*) FROM server_history_summary")
    fun summaryCount(): Int

    @Query("SELECT COUNT(*) FROM server_history_event WHERE attemptToken = :token AND eventType = :eventType")
    fun countToken(token: String, eventType: String): Int

    @Query(
        "SELECT COUNT(*) FROM server_history_event WHERE attemptToken = :token " +
            "AND eventType = 'THROUGHPUT_SAMPLE' AND trafficSessionQualified = 1",
    )
    fun countQualifiedTrafficSession(token: String): Int

    /** Keep only the latest five unqualified throughput windows per server/protocol/network, across SSIDs. */
    @Query(
        "DELETE FROM server_history_event WHERE eventType = 'THROUGHPUT_SAMPLE' " +
            "AND trafficSessionQualified = 0 " +
            "AND hostName = :hostName AND protocol = :protocol AND networkType = :networkType " +
            "AND id NOT IN (SELECT id FROM server_history_event WHERE eventType = 'THROUGHPUT_SAMPLE' " +
            "AND trafficSessionQualified = 0 " +
            "AND hostName = :hostName AND protocol = :protocol AND networkType = :networkType " +
            "ORDER BY createdAt DESC, id DESC LIMIT 5)",
    )
    fun pruneThroughputSamples(hostName: String, protocol: String, networkType: String)

    /** Keep only the single newest qualified marker per (server, protocol, network, ssid). */
    @Query(
        "DELETE FROM server_history_event WHERE eventType = 'THROUGHPUT_SAMPLE' " +
            "AND trafficSessionQualified = 1 " +
            "AND hostName = :hostName AND protocol = :protocol AND networkType = :networkType " +
            "AND IFNULL(wifiSsid, '') = IFNULL(:wifiSsid, '') " +
            "AND id NOT IN (SELECT id FROM server_history_event WHERE eventType = 'THROUGHPUT_SAMPLE' " +
            "AND trafficSessionQualified = 1 " +
            "AND hostName = :hostName AND protocol = :protocol AND networkType = :networkType " +
            "AND IFNULL(wifiSsid, '') = IFNULL(:wifiSsid, '') " +
            "ORDER BY createdAt DESC, id DESC LIMIT 1)",
    )
    fun pruneQualifiedThroughputSamples(hostName: String, protocol: String, networkType: String, wifiSsid: String?)

    // Qualified SSID evidence is stored in server_history_wifi_ssid and retained
    // as one latest qualified marker per (host, protocol, network, ssid) above.
    // Old unqualified samples expire after the short retention window.
    @Query("DELETE FROM server_history_event WHERE eventType = 'THROUGHPUT_SAMPLE' AND trafficSessionQualified = 0 AND createdAt < :before")
    fun pruneOldThroughputSamples(before: Long)

    // ---------------------------------------------------------------------
    // Writes
    // ---------------------------------------------------------------------

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun upsertSummary(row: ServerHistorySummary)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun upsertProtocol(row: ServerProtocolSummary)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun upsertPerformance(row: ServerPerformanceSummary)

    @Insert
    fun insertEvent(row: ServerHistoryEvent)

    /**
     * The one atomic write.
     *
     * Traffic-qualified success is idempotent on the monitor's session token.
     * The qualification flag is written on the second consecutive valid traffic
     * window; the token check prevents a repeated sample from counting the same
     * tunnel twice. The synthetic CONNECTED record updates summary counters in
     * this same transaction as the performance aggregate.
     *
     * A blank identity is dropped rather than written: a row all blank hostnames
     * would share would merge unrelated servers into one history.
     */
    @Transaction
    fun record(record: HistoryRecord) {
        if (record.hostName.isBlank()) return
        if (record.eventType == HistoryEventType.CONNECTED &&
            record.token != null &&
            countToken(record.token, record.eventType.name) > 0
        ) {
            return
        }

        if (record.eventType == HistoryEventType.THROUGHPUT_SAMPLE) {
            val protocol = record.protocol ?: return
            // The monitor qualifies only after a 60-second-lived tunnel and two
            // consecutive real bidirectional traffic windows.
            // Update behavioural success counters in this same transaction as
            // the traffic aggregate, once per monitor session token.
            val alreadyQualified = record.token?.let(::countQualifiedTrafficSession) ?: 0
            if (record.trafficSessionQualified && alreadyQualified == 0) {
                val success = record.copy(
                    eventType = HistoryEventType.CONNECTED,
                    outcome = HistoryOutcome.SUCCESS,
                    failureReason = null,
                )
                upsertSummary(HistoryCounters.nextSummary(summary(record.hostName), success))
                val previousProtocol = protocolSummary(record.hostName, protocol)
                HistoryCounters.nextProtocol(previousProtocol, success)?.let { upsertProtocol(it) }
            }
            updateWifiSsidEvidence(record)
            insertEvent(ServerHistoryEvent.fromRecord(record))
            val current = performanceSummary(record.hostName, protocol, record.networkType.name)
                ?: ServerPerformanceSummary(
                    hostName = record.hostName,
                    protocol = protocol,
                    networkType = record.networkType.name,
                )
            upsertPerformance(
                current.addSample(
                    inboundBytes = record.inboundBytes,
                    outboundBytes = record.outboundBytes,
                    durationMs = record.durationMs ?: 0L,
                    trafficBps = record.qualityResult?.toLongOrNull() ?: 0L,
                    qualifiesSession = record.trafficSessionQualified && alreadyQualified == 0,
                    at = record.at,
                ),
            )
            pruneThroughputSamples(record.hostName, protocol, record.networkType.name)
            if (record.trafficSessionQualified) {
                pruneQualifiedThroughputSamples(
                    record.hostName,
                    protocol,
                    record.networkType.name,
                    record.wifiSsid?.takeIf { record.networkType == NetworkType.WIFI },
                )
            }
            pruneOldThroughputSamples(record.at - 7L * 24L * 60L * 60L * 1000L)
            pruneDiagnosticEvents(record.hostName)
            return
        }

        upsertSummary(HistoryCounters.nextSummary(summary(record.hostName), record))

        val existingProtocol = record.protocol?.let { protocolSummary(record.hostName, it) }
        HistoryCounters.nextProtocol(existingProtocol, record)?.let { upsertProtocol(it) }

        updateWifiSsidEvidence(record)
        insertEvent(ServerHistoryEvent.fromRecord(record))
        pruneDiagnosticEvents(record.hostName)
    }

    /**
     * Persist the small amount of SSID evidence needed for ranking before the
     * corresponding diagnostic event is eligible for pruning.
     */
    private fun updateWifiSsidEvidence(record: HistoryRecord) {
        val ssid = record.wifiSsid?.takeIf { record.networkType == NetworkType.WIFI } ?: return
        val qualifies = record.eventType == HistoryEventType.THROUGHPUT_SAMPLE &&
            record.trafficSessionQualified
        val isFailure = record.eventType == HistoryEventType.SERVER_ABANDONED &&
            record.outcome == HistoryOutcome.FAILURE
        if (!qualifies && !isFailure) return
        val current = wifiSsidSummary(record.hostName, ssid)
        upsertWifiSsidSummary(
            ServerHistoryWifiSsidSummary(
                hostName = record.hostName,
                wifiSsid = ssid,
                lastQualifiedSuccessAt = if (qualifies) maxOf(current?.lastQualifiedSuccessAt ?: 0L, record.at) else current?.lastQualifiedSuccessAt,
                lastServerFailureAt = if (isFailure) maxOf(current?.lastServerFailureAt ?: 0L, record.at) else current?.lastServerFailureAt,
                lastObservedAt = maxOf(current?.lastObservedAt ?: 0L, record.at),
            ),
        )
        pruneWifiSsidSummaries(record.hostName)
    }

    /**
     * BLOCK v1.0.69 PART 1B — idempotent refresh-marker update for the accepted
     * dataset, called by markDatasetSeen inside the history-database
     * transaction. Creates a zero-attempt summary row for a newly listed host
     * (OD-6: zero attempts is
     * "no history", never "bad") and stamps `firstListedAt` only when absent;
     * always advances `lastRefreshSeenAt`. Never touches any counter.
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insertMissingSummaries(rows: List<ServerHistorySummary>)

    @Query(
        "UPDATE server_history_summary SET lastRefreshSeenAt = :marker, " +
            "firstListedAt = IFNULL(firstListedAt, :marker), missedRefreshCount = 0 " +
            "WHERE hostName IN (:hostNames)",
    )
    fun updateSeenSummaries(hostNames: List<String>, marker: Long): Int

    fun markSeen(hostNames: List<String>, marker: Long) {
        val hosts = hostNames.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (hosts.isEmpty()) return
        // One bulk INSERT + one bulk UPDATE replaces the previous per-host
        // read/upsert loop. Refreshing a large server list stays bounded.
        insertMissingSummaries(
            hosts.map { host ->
                ServerHistorySummary(
                    hostName = host,
                    firstListedAt = marker,
                    lastRefreshSeenAt = marker,
                )
            },
        )
        updateSeenSummaries(hosts, marker)
    }

    /**
     * BLOCK v1.0.75 (D-8) — one UPDATE that increments the absence counter for
     * every row an ACCEPTED FRESH refresh did not list. Never called for an
     * emergency/cache dataset (the caller owns that distinction). Never
     * deletes anything: an absent server is demoted, not removed.
     */
    @Query(
        "UPDATE server_history_summary SET missedRefreshCount = missedRefreshCount + 1 " +
            "WHERE lastRefreshSeenAt IS NULL OR lastRefreshSeenAt < :marker",
    )
    fun incrementMissedRefresh(marker: Long)

    /**
     * One atomic history-database transaction for accepted fresh server-list
     * observations. This is deliberately independent of the primary server
     * list transaction now that history has its own database.
     */
    @Transaction
    fun markDatasetSeen(hostNames: List<String>, marker: Long) {
        markSeen(hostNames, marker)
        incrementMissedRefresh(marker)
    }

    // ---------------------------------------------------------------------
    // Full backup export / restore helpers.
    // ---------------------------------------------------------------------

    @Query("SELECT * FROM server_history_summary")
    fun allSummaries(): List<ServerHistorySummary>

    @Query("SELECT * FROM server_history_protocol")
    fun allProtocolSummaries(): List<ServerProtocolSummary>

    @Query("SELECT * FROM server_history_event ORDER BY createdAt ASC, id ASC")
    fun allEvents(): List<ServerHistoryEvent>

    @Query("SELECT * FROM server_performance_summary")
    fun allPerformanceSummaries(): List<ServerPerformanceSummary>

    @Query("SELECT * FROM server_history_wifi_ssid")
    fun allWifiSsidSummaries(): List<ServerHistoryWifiSsidSummary>

    @Query("DELETE FROM server_history_summary")
    fun clearSummaries()

    @Query("DELETE FROM server_history_protocol")
    fun clearProtocolSummaries()

    @Query("DELETE FROM server_history_event")
    fun clearEvents()

    @Query("DELETE FROM server_performance_summary")
    fun clearPerformanceSummaries()

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertSummaries(rows: List<ServerHistorySummary>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertProtocolSummaries(rows: List<ServerProtocolSummary>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertEvents(rows: List<ServerHistoryEvent>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertPerformanceSummaries(rows: List<ServerPerformanceSummary>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertWifiSsidSummaries(rows: List<ServerHistoryWifiSsidSummary>)

    /** Reset every persisted connection-history table atomically. */
    @Transaction
    @Transaction
    fun clearAllHistory() {
        clearSummaries()
        clearProtocolSummaries()
        clearEvents()
        clearPerformanceSummaries()
        clearWifiSsidSummaries()
    }

    @Transaction
    fun replaceAllHistory(
        summaries: List<ServerHistorySummary>,
        protocols: List<ServerProtocolSummary>,
        events: List<ServerHistoryEvent>,
        performance: List<ServerPerformanceSummary>,
        wifiSsids: List<ServerHistoryWifiSsidSummary>,
    ) {
        clearSummaries()
        clearProtocolSummaries()
        clearEvents()
        clearPerformanceSummaries()
        clearWifiSsidSummaries()
        if (summaries.isNotEmpty()) insertSummaries(summaries)
        if (protocols.isNotEmpty()) insertProtocolSummaries(protocols)
        if (events.isNotEmpty()) insertEvents(events)
        if (performance.isNotEmpty()) insertPerformanceSummaries(performance)
        if (wifiSsids.isNotEmpty()) insertWifiSsidSummaries(wifiSsids)
    }
}

/** Narrow read model for recent traffic-qualified (host, protocol) successes on a network source. */
data class NetworkProtocolSuccessView(
    val hostName: String,
    val protocol: String,
    val lastSuccessAt: Long,
)
