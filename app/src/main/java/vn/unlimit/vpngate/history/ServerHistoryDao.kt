package vn.unlimit.vpngate.history

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction

/**
 * F.29 — the only writer of the three history tables.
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

    /** Exact-SSID evidence from sustained real-traffic sessions. */
    @Query(
        "SELECT hostName AS hostName, " +
            "MAX(CASE WHEN eventType = 'THROUGHPUT_SAMPLE' AND trafficSessionQualified = 1 " +
            "AND wifiSsid = :ssid THEN createdAt ELSE NULL END) AS lastQualifiedSuccessAt, " +
            "MAX(CASE WHEN eventType = 'SERVER_ABANDONED' " +
            "AND outcome = 'FAILURE' AND wifiSsid = :ssid THEN createdAt ELSE NULL END) AS lastServerFailureAt, " +
            "MAX(CASE WHEN eventType = 'THROUGHPUT_SAMPLE' AND trafficSessionQualified = 1 " +
            "AND wifiSsid IS NOT NULL AND wifiSsid != :ssid THEN createdAt ELSE NULL END) AS lastOtherWifiSuccessAt " +
            "FROM server_history_event WHERE networkType = 'WIFI' AND wifiSsid IS NOT NULL " +
            "GROUP BY hostName",
    )
    fun wifiSsidHistoryViews(ssid: String): List<ServerWifiSsidHistoryView>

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

    /** Most recently observed distinct Wi-Fi names for one server, bounded by the requested limit. */
    @Query(
        "SELECT wifiSsid FROM server_history_event WHERE hostName = :hostName " +
            "AND networkType = 'WIFI' AND wifiSsid IS NOT NULL " +
            "GROUP BY wifiSsid ORDER BY MAX(createdAt) DESC LIMIT :limit",
    )
    fun wifiNamesFor(hostName: String, limit: Int): List<String>

    /** Remove identifying Wi-Fi names while preserving every diagnostic event. */
    @Query("UPDATE server_history_event SET wifiSsid = NULL WHERE wifiSsid IS NOT NULL")
    fun clearWifiSsidValues(): Int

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

    /** Keep only the latest five throughput windows for one server/protocol/network tuple. */
    @Query(
        "DELETE FROM server_history_event WHERE eventType = 'THROUGHPUT_SAMPLE' " +
            "AND hostName = :hostName AND protocol = :protocol AND networkType = :networkType " +
            "AND wifiSsid IS :wifiSsid " +
            "AND id NOT IN (SELECT id FROM server_history_event WHERE eventType = 'THROUGHPUT_SAMPLE' " +
            "AND hostName = :hostName AND protocol = :protocol AND networkType = :networkType " +
            "AND wifiSsid IS :wifiSsid ORDER BY createdAt DESC, id DESC LIMIT 5)",
    )
    fun pruneThroughputSamples(hostName: String, protocol: String, networkType: String, wifiSsid: String?)

    // Keep qualified sessions as the durable per-SSID success evidence; only
    // unqualified diagnostic windows age out after the short retention window.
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
            pruneThroughputSamples(record.hostName, protocol, record.networkType.name, record.wifiSsid)
            pruneOldThroughputSamples(record.at - 7L * 24L * 60L * 60L * 1000L)
            return
        }

        upsertSummary(HistoryCounters.nextSummary(summary(record.hostName), record))

        val existingProtocol = record.protocol?.let { protocolSummary(record.hostName, it) }
        HistoryCounters.nextProtocol(existingProtocol, record)?.let { upsertProtocol(it) }

        insertEvent(ServerHistoryEvent.fromRecord(record))
    }

    /**
     * BLOCK v1.0.69 PART 1B — idempotent refresh-marker update for the accepted
     * dataset, called inside the shared server-list transaction. Creates a
     * zero-attempt summary row for a newly listed host (OD-6: zero attempts is
     * "no history", never "bad") and stamps `firstListedAt` only when absent;
     * always advances `lastRefreshSeenAt`. Never touches any counter.
     */
    @Transaction
    fun markSeen(hostNames: List<String>, marker: Long) {
        for (raw in hostNames) {
            val host = raw.trim()
            if (host.isEmpty()) continue
            val current = summary(host)
            if (current == null) {
                upsertSummary(
                    ServerHistorySummary(
                        hostName = host,
                        firstListedAt = marker,
                        lastRefreshSeenAt = marker,
                    ),
                )
            } else if (current.lastRefreshSeenAt != marker) {
                upsertSummary(
                    current.copy(
                        lastRefreshSeenAt = marker,
                        firstListedAt = current.firstListedAt ?: marker,
                        // BLOCK v1.0.75 (D-8): being listed by an accepted fresh
                        // refresh resets the absence counter.
                        missedRefreshCount = 0,
                    ),
                )
            }
        }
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
}
