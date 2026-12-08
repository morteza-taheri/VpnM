package vn.unlimit.vpngate.history

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * F.29 — durable server history and behavioural performance tables.
 *
 * ## Why these are separate tables and not columns on `VPNGateItem`
 *
 * `VPNGateItemDao.replaceAll` is `deleteAll()` + `insertAll()` inside a
 * transaction, and **both** server-list write paths end there — the network
 * merge rebuilds the list in memory, and the snapshot fallback passes the
 * incoming list straight through with no previous-row read
 * (`ServerListUpdates.kt:301-305`). A history column on that entity would
 * therefore be zeroed by any refresh served from a snapshot, which is precisely
 * the "a refresh must not reset history" rule F.29 forbids breaking.
 *
 * ## Why there is no foreign key
 *
 * A `FOREIGN KEY(hostName) REFERENCES VPNGateItem(hostName) ON DELETE CASCADE`
 * would delete every event the moment `replaceAll` ran its `deleteAll()`. There
 * is no FK here on purpose. An orphaned summary row — a server that has left
 * every source — is harmless: it is never matched, and it is the record of a
 * server that once worked. Referential integrity is maintained by the
 * application, in one direction, by construction: a summary is only ever
 * written for an identity that Auto Mode actually attempted.
 */

/**
 * One row per stable server identity (`hostName`, the Room primary key).
 *
 * **A missing row means "no history", never "bad server".** That distinction is
 * load-bearing: the ordering pass treats absence as *unknown* and leaves the
 * candidate where quality put it.
 *
 * Timestamps are nullable rather than `0`-sentinel: "never connected" and "connected
 * at the Unix epoch" are different facts, and only one of them is real.
 */
@Entity(tableName = "server_history_summary")
data class ServerHistorySummary(
    @PrimaryKey val hostName: String,

    /** First time the history layer saw this identity. */
    val firstObservedAt: Long? = null,

    /** Last protocol attempt of any kind, successful or not. */
    val lastAttemptAt: Long? = null,

    /** Last session that passed the sustained real-traffic qualification. */
    val lastSuccessAt: Long? = null,

    /** Last server-attributable failure. Never set by a timeout. */
    val lastFailureAt: Long? = null,

    /** Last timeout with no verdict. */
    val lastTimeoutAt: Long? = null,

    val successCount: Int = 0,

    /** Server-attributable failures only (F.29 §8.2). */
    val failureCount: Int = 0,

    /** Timeouts with no verdict (F.29 §8.3) — never folded into [failureCount]. */
    val timeoutCount: Int = 0,

    /** Server-attributable failures since the last traffic-qualified session. */
    val consecutiveFailures: Int = 0,

    val lastSuccessProtocol: String? = null,
    val lastSuccessNetwork: String? = null,
    val lastFailureReason: String? = null,

    val wifiSuccessCount: Int = 0,
    val wifiFailureCount: Int = 0,
    val cellularSuccessCount: Int = 0,
    val cellularFailureCount: Int = 0,
    val unknownNetworkSuccessCount: Int = 0,
    val unknownNetworkFailureCount: Int = 0,

    /**
     * Reserved (F.29 §2.4 / OD-5): the application has no post-connect quality
     * rejection, so nothing increments this. It exists so a future criterion has
     * a home and so no caller can silently invent one.
     */
    val qualityRejectionCount: Int = 0,

    // ── BLOCK v1.0.69 PART 1 (Room 9→10, additive) ──────────────────────

    /**
     * Marker (refresh start time, epoch ms) of the most recent accepted refresh
     * that contained this host. `null` until the host is seen in a refresh.
     */
    val lastRefreshSeenAt: Long? = null,

    /**
     * The refresh marker at which this host was FIRST listed. Written once and
     * never moved, so "new in this refresh" == `firstListedAt == currentMarker`.
     */
    val firstListedAt: Long? = null,

    /** Consecutive server-attributable failures observed while on Wi-Fi. */
    @ColumnInfo(defaultValue = "0")
    val wifiConsecutiveFailures: Int = 0,

    /** Consecutive server-attributable failures observed while on cellular. */
    @ColumnInfo(defaultValue = "0")
    val cellularConsecutiveFailures: Int = 0,

    /** Consecutive server-attributable failures observed on an unknown network. */
    @ColumnInfo(defaultValue = "0")
    val unknownConsecutiveFailures: Int = 0,

    // ── BLOCK v1.0.75 PART C (folded into Room 10 — v10 never shipped) ──

    /**
     * BLOCK v1.0.75 (D-8): how many consecutive ACCEPTED FRESH refreshes did
     * not list this host. Reset to 0 by [ServerHistoryDao.markSeen]; one UPDATE
     * increments it for rows a fresh refresh did not list. A server with
     * `missedRefreshCount >= MISSED_REFRESH_DEMOTE_AFTER` and no recent success
     * on the current network is DEMOTED, never deleted.
     */
    @ColumnInfo(defaultValue = "0")
    val missedRefreshCount: Int = 0,

    /**
     * BLOCK v1.0.75 (D-7): when the last server-attributable failure happened
     * ON THIS NETWORK — the cooldown clock. A success on the same network
     * clears its own stamp.
     */
    val wifiLastFailureAt: Long? = null,
    val cellularLastFailureAt: Long? = null,
    val unknownLastFailureAt: Long? = null,
) {
    /** The narrow read model the ordering pass consumes. */
    fun toView(): ServerHistoryView = ServerHistoryView(
        hostName = hostName,
        successCount = successCount,
        failureCount = failureCount,
        consecutiveFailures = consecutiveFailures,
        lastSuccessAt = lastSuccessAt ?: 0L,
        wifiSuccessCount = wifiSuccessCount,
        cellularSuccessCount = cellularSuccessCount,
        unknownNetworkSuccessCount = unknownNetworkSuccessCount,
        // v1.0.69 PART 1 additions (read by the scorer):
        timeoutCount = timeoutCount,
        qualityRejectionCount = qualityRejectionCount,
        wifiConsecutiveFailures = wifiConsecutiveFailures,
        cellularConsecutiveFailures = cellularConsecutiveFailures,
        unknownConsecutiveFailures = unknownConsecutiveFailures,
        lastRefreshSeenAt = lastRefreshSeenAt,
        firstListedAt = firstListedAt,
        // BLOCK v1.0.75 PART C additions:
        lastSuccessProtocol = lastSuccessProtocol,
        lastAttemptAt = lastAttemptAt,
        missedRefreshCount = missedRefreshCount,
        wifiLastFailureAt = wifiLastFailureAt,
        cellularLastFailureAt = cellularLastFailureAt,
        unknownLastFailureAt = unknownLastFailureAt,
    )
}

/**
 * One row per `(serverIdentity, protocol)`.
 *
 * Answers the operator's "how often did each protocol pass traffic qualification or fail" without
 * widening the summary, and **never** reorders protocol attempts: the user's
 * Protocol Priority profile remains the only authority on attempt order
 * (F.29 §2 / OD-4). This table is diagnostic.
 */
@Entity(
    tableName = "server_history_protocol",
    primaryKeys = ["hostName", "protocol"],
)
data class ServerProtocolSummary(
    val hostName: String,
    /** `AutoModeProtocol.id` — the same identifier the settings store. */
    val protocol: String,

    val successCount: Int = 0,
    val failureCount: Int = 0,
    val timeoutCount: Int = 0,

    val lastSuccessAt: Long? = null,
    val lastFailureAt: Long? = null,

    /** Last classified outcome for this protocol, e.g. `SERVER_REJECTED`. */
    val lastOutcome: String? = null,
)

/**
 * The append-only event log.
 *
 * Indexes cover the three queries that actually exist: "this server's events,
 * newest first", "this server's events for this protocol", and "events of this
 * type over time". No index is added for a query nobody writes.
 */
@Entity(
    tableName = "server_history_event",
    indices = [
        Index(value = ["hostName", "createdAt"]),
        Index(value = ["hostName", "protocol", "createdAt"]),
        Index(value = ["eventType", "createdAt"]),
        // The traffic-qualified sample is idempotent on its monitor-session token;
        // this index keeps that check a lookup rather than a scan.
        Index(value = ["attemptToken", "eventType"]),
        Index(value = ["hostName", "wifiSsid", "createdAt"]),
        // The Auto Mode SSID aggregate filters WIFI + non-null SSID, then groups by host.
        Index(value = ["networkType", "wifiSsid", "hostName", "createdAt"]),
    ],
)
data class ServerHistoryEvent(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,

    /** The stable identity. **Not** a foreign key — see this file's header. */
    val hostName: String,

    /** The endpoint as observed at the time. Provenance, never identity. */
    val ip: String? = null,

    val eventType: String,
    val outcome: String,
    val networkType: String,

    val protocol: String? = null,
    val attemptToken: String? = null,
    val durationMs: Long? = null,
    val failureReason: String? = null,

    /** Numeric combined bidirectional traffic rate in bits/second for THROUGHPUT_SAMPLE. */
    val qualityResult: String? = null,
    @ColumnInfo(defaultValue = "0") val inboundBytes: Long = 0L,
    @ColumnInfo(defaultValue = "0") val outboundBytes: Long = 0L,
    @ColumnInfo(defaultValue = "0") val trafficSessionQualified: Boolean = false,

    /** Optional user-consented Wi-Fi name captured with this event. */
    val wifiSsid: String? = null,

    val createdAt: Long,
) {
    companion object {
        /** The single mapping from the pure record to the persisted row. */
        fun fromRecord(record: HistoryRecord): ServerHistoryEvent = ServerHistoryEvent(
            hostName = record.hostName,
            ip = record.ip,
            eventType = record.eventType.name,
            outcome = record.outcome.name,
            networkType = record.networkType.name,
            protocol = record.protocol,
            attemptToken = record.token,
            durationMs = record.durationMs,
            failureReason = record.failureReason,
            qualityResult = record.qualityResult,
            inboundBytes = record.inboundBytes,
            outboundBytes = record.outboundBytes,
            trafficSessionQualified = record.trafficSessionQualified,
            wifiSsid = record.wifiSsid?.takeIf { record.networkType == NetworkType.WIFI },
            createdAt = record.at,
        )
    }
}
