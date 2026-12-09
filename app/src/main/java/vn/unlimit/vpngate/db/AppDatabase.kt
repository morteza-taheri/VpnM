package vn.unlimit.vpngate.db

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import vn.unlimit.vpngate.data.model.VpnPortSource
import vn.unlimit.vpngate.data.model.VpnProtocolDefaults
import vn.unlimit.vpngate.data.remote.EmergencySourceConfigDao
import vn.unlimit.vpngate.data.remote.EmergencySourceConfigEntity
import vn.unlimit.vpngate.data.remote.ManualServerDao
import vn.unlimit.vpngate.data.remote.ManualServerEntity
import vn.unlimit.vpngate.models.ExcludedApp
import vn.unlimit.vpngate.models.VPNGateItem

internal const val APP_DATABASE_VERSION = 18

@Database(
    entities = [
        VPNGateItem::class,
        ExcludedApp::class,
        EmergencySourceConfigEntity::class,
        ManualServerEntity::class,
    ],
    version = APP_DATABASE_VERSION,
)
abstract class AppDatabase: RoomDatabase() {
    abstract fun vpnGateItemDao() : VPNGateItemDao
    abstract fun excludedAppDao(): ExcludedAppDao
    abstract fun emergencySourceConfigDao(): EmergencySourceConfigDao

    // Z1-IMPL-D (Roadmap §12.5.2 item D): manually entered servers.
    abstract fun manualServerDao(): ManualServerDao

    // F.29: durable server history. Deliberately not reachable through
    // VPNGateItemDao — a history read must never be able to run inside the
    // same transaction as `replaceAll`'s deleteAll() and observe a deleted
    // server list (see ServerHistoryEntities.kt's header).
    abstract fun serverHistoryDao(): ServerHistoryDao
    
    companion object {
        // Migration from version 2 to 3 - adding seTcpPort and seUdpPort fields
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(database: SupportSQLiteDatabase) {
                // Add the new columns with default value 0
                database.execSQL(
                    "ALTER TABLE VPNGateItem ADD COLUMN seTcpPort INTEGER NOT NULL DEFAULT 0"
                )
                database.execSQL(
                    "ALTER TABLE VPNGateItem ADD COLUMN seUdpPort INTEGER NOT NULL DEFAULT 0"
                )
            }
        }

        // Migration from version 3 to 4 - SoftEther UDP may be
        // supported with an unknown port (§6/§9: nothing invented);
        // seUdpSupported marks that state for the UI.
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL(
                    "ALTER TABLE VPNGateItem ADD COLUMN seUdpSupported INTEGER NOT NULL DEFAULT 0"
                )
            }
        }

        // Migration from version 4 to 5 - MS-SSTP now carries its own port
        // and that port's provenance.
        //
        // Stage 2F-A (L-2): a row that already advertised SSTP confirmed the
        // capability, so the protocol default applies and the row must become
        // connectable. It used to be migrated to 0 / UNKNOWN instead, which
        // left every pre-upgrade SSTP server permanently unconnectable while
        // still showing its SSTP badge in the UI — and which contradicts both
        // the record layer (normalizeServer promotes a confirmed capability to
        // DEFAULT) and the legacy CSV path (VPNGateConnection.fromCsv).
        //
        // This is a DEFAULT, never EXPLICIT: the version 4 schema had no SSTP
        // port column at all, so there is no published port to preserve and
        // nothing that could be recorded as source evidence. Rows without SSTP
        // keep 0 / UNKNOWN, which means "no SSTP port known" and never lets
        // another protocol's port stand in for it.
        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL(
                    "ALTER TABLE VPNGateItem ADD COLUMN sstpPort INTEGER NOT NULL DEFAULT 0"
                )
                database.execSQL(
                    "ALTER TABLE VPNGateItem ADD COLUMN sstpPortSource TEXT NOT NULL " +
                        "DEFAULT '${VpnPortSource.UNKNOWN}'"
                )
                database.execSQL(
                    "UPDATE VPNGateItem SET sstpPort = ${VpnProtocolDefaults.SSTP_PORT}, " +
                        "sstpPortSource = '${VpnPortSource.DEFAULT}' WHERE isSSTPSupport = 1"
                )
            }
        }

        // Migration from version 5 to 6 — Z1-IMPL-B (Roadmap §12.5.2 item B):
        // user-configured emergency server sources. Purely additive: the new
        // table is self-contained (no foreign keys), so every stored server
        // and excluded app survives the upgrade untouched. The DDL matches
        // EmergencySourceConfigEntity exactly, including the SQL DEFAULT of 1
        // on `enabled`, so Room's schema check passes and a row that predates
        // any toggle is enabled rather than ambiguous.
        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL(
                    "CREATE TABLE IF NOT EXISTS `emergency_source_config` (" +
                            "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                            "`url` TEXT NOT NULL, " +
                            "`label` TEXT, " +
                            "`enabled` INTEGER NOT NULL DEFAULT 1, " +
                            "`createdAt` INTEGER NOT NULL, " +
                            "`updatedAt` INTEGER NOT NULL)"
                )
            }
        }

        // Migration from version 6 to 7 — Z1-IMPL-D (Roadmap §12.5.2 item D):
        // manually entered servers. Same shape as 5 -> 6 and for the same
        // reason: the new table is self-contained (no foreign keys), so every
        // stored server, excluded app and emergency source survives the
        // upgrade untouched. The DDL matches ManualServerEntity column for
        // column, including the SQL DEFAULT of 1 on `enabled`, so Room's
        // schema check passes and a manual row that predates any toggle is
        // enabled rather than ambiguous.
        //
        // The unique index is the second statement and is as much a part of
        // the schema as the table: it is what makes `(host, port, protocol)`
        // a set of user decisions instead of a log of taps, and
        // ManualServerStore.add relies on it to update an existing entry
        // rather than silently fail on a duplicate.
        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL(
                    "CREATE TABLE IF NOT EXISTS `manual_server` (" +
                            "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                            "`host` TEXT NOT NULL, " +
                            "`port` INTEGER NOT NULL, " +
                            "`protocol` TEXT NOT NULL, " +
                            "`label` TEXT, " +
                            "`notes` TEXT, " +
                            "`enabled` INTEGER NOT NULL DEFAULT 1, " +
                            "`createdAt` INTEGER NOT NULL, " +
                            "`updatedAt` INTEGER NOT NULL)"
                )
                database.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS " +
                            "`index_manual_server_host_port_protocol` " +
                            "ON `manual_server` (`host`, `port`, `protocol`)"
                )
            }
        }

        // Migration from version 7 to 8 — RETENTION-IMPL-PHASE-1 (spec
        // §1.6.31 / ROADMAP §12.5.2 item G, phase 1): three additive columns
        // for Cumulative Server Retention (SERVER_SOURCE_ARCHITECTURE.md §9.2).
        // Each new column is NOT NULL DEFAULT 0, so every existing row and
        // every pre-existing table survive the upgrade untouched and Room's
        // schema validation passes against the KSP-exported version 8 schema.
        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL(
                    "ALTER TABLE VPNGateItem ADD COLUMN firstSeenAt INTEGER NOT NULL DEFAULT 0"
                )
                database.execSQL(
                    "ALTER TABLE VPNGateItem ADD COLUMN lastSeenAt INTEGER NOT NULL DEFAULT 0"
                )
                database.execSQL(
                    "ALTER TABLE VPNGateItem ADD COLUMN healthScore INTEGER NOT NULL DEFAULT 0"
                )
            }
        }

        // Migration from version 8 to 9 — F.29: durable server history.
        //
        // Three new tables, no column changes, no backfill, and no foreign
        // keys. Every statement is purely additive, so every stored server,
        // excluded app, emergency source and manual server survives the
        // upgrade byte for byte; the history layer simply starts empty, which
        // is exactly the "unknown, not bad" state the ordering pass expects
        // for a server with no history row.
        //
        // Why no FK: `VPNGateItemDao.replaceAll` is `deleteAll()` +
        // `insertAll()`, and a cascade on `VPNGateItem.hostName` would delete
        // the entire history on every refresh. The tables are intentionally
        // orphans; see ServerHistoryEntities.kt's header.
        //
        // Why no SQL DEFAULT clauses on the counters: Room derives NOT NULL
        // from Kotlin nullability, and a Kotlin `= 0` default is applied by
        // the constructor, not by SQLite. Adding a SQL DEFAULT would make the
        // DDL disagree with the KSP-exported 9.json and fail validation.
        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL(
                    "CREATE TABLE IF NOT EXISTS `server_history_summary` (" +
                            "`hostName` TEXT NOT NULL, " +
                            "`firstObservedAt` INTEGER, " +
                            "`lastAttemptAt` INTEGER, " +
                            "`lastSuccessAt` INTEGER, " +
                            "`lastFailureAt` INTEGER, " +
                            "`lastTimeoutAt` INTEGER, " +
                            "`successCount` INTEGER NOT NULL, " +
                            "`failureCount` INTEGER NOT NULL, " +
                            "`timeoutCount` INTEGER NOT NULL, " +
                            "`consecutiveFailures` INTEGER NOT NULL, " +
                            "`lastSuccessProtocol` TEXT, " +
                            "`lastSuccessNetwork` TEXT, " +
                            "`lastFailureReason` TEXT, " +
                            "`wifiSuccessCount` INTEGER NOT NULL, " +
                            "`wifiFailureCount` INTEGER NOT NULL, " +
                            "`cellularSuccessCount` INTEGER NOT NULL, " +
                            "`cellularFailureCount` INTEGER NOT NULL, " +
                            "`unknownNetworkSuccessCount` INTEGER NOT NULL, " +
                            "`unknownNetworkFailureCount` INTEGER NOT NULL, " +
                            "`qualityRejectionCount` INTEGER NOT NULL, " +
                            "PRIMARY KEY(`hostName`))"
                )
                database.execSQL(
                    "CREATE TABLE IF NOT EXISTS `server_history_protocol` (" +
                            "`hostName` TEXT NOT NULL, " +
                            "`protocol` TEXT NOT NULL, " +
                            "`successCount` INTEGER NOT NULL, " +
                            "`failureCount` INTEGER NOT NULL, " +
                            "`timeoutCount` INTEGER NOT NULL, " +
                            "`lastSuccessAt` INTEGER, " +
                            "`lastFailureAt` INTEGER, " +
                            "`lastOutcome` TEXT, " +
                            "PRIMARY KEY(`hostName`, `protocol`))"
                )
                database.execSQL(
                    "CREATE TABLE IF NOT EXISTS `server_history_event` (" +
                            "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                            "`hostName` TEXT NOT NULL, " +
                            "`ip` TEXT, " +
                            "`eventType` TEXT NOT NULL, " +
                            "`outcome` TEXT NOT NULL, " +
                            "`networkType` TEXT NOT NULL, " +
                            "`protocol` TEXT, " +
                            "`attemptToken` TEXT, " +
                            "`durationMs` INTEGER, " +
                            "`failureReason` TEXT, " +
                            "`qualityResult` TEXT, " +
                            "`createdAt` INTEGER NOT NULL)"
                )
                // The four indexes are part of the schema, not an optimisation
                // bolted on afterwards: the DAO's only ranking read and the
                // success-idempotency check are both lookups these back.
                database.execSQL(
                    "CREATE INDEX IF NOT EXISTS " +
                            "`index_server_history_event_hostName_createdAt` " +
                            "ON `server_history_event` (`hostName`, `createdAt`)"
                )
                database.execSQL(
                    "CREATE INDEX IF NOT EXISTS " +
                            "`index_server_history_event_hostName_protocol_createdAt` " +
                            "ON `server_history_event` (`hostName`, `protocol`, `createdAt`)"
                )
                database.execSQL(
                    "CREATE INDEX IF NOT EXISTS " +
                            "`index_server_history_event_eventType_createdAt` " +
                            "ON `server_history_event` (`eventType`, `createdAt`)"
                )
                database.execSQL(
                    "CREATE INDEX IF NOT EXISTS " +
                            "`index_server_history_event_attemptToken_eventType` " +
                            "ON `server_history_event` (`attemptToken`, `eventType`)"
                )
            }
        }

        // Migration from version 9 to 10 — BLOCK v1.0.69 PART 1: additive history
        // columns. All five are additive; the three NOT NULL counters carry
        // DEFAULT 0 so every existing row survives untouched, and the two
        // nullable timestamps start NULL. No destructive fallback, no backfill.
        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL(
                    "ALTER TABLE `server_history_summary` ADD COLUMN `lastRefreshSeenAt` INTEGER"
                )
                database.execSQL(
                    "ALTER TABLE `server_history_summary` ADD COLUMN `firstListedAt` INTEGER"
                )
                database.execSQL(
                    "ALTER TABLE `server_history_summary` ADD COLUMN " +
                        "`wifiConsecutiveFailures` INTEGER NOT NULL DEFAULT 0"
                )
                database.execSQL(
                    "ALTER TABLE `server_history_summary` ADD COLUMN " +
                        "`cellularConsecutiveFailures` INTEGER NOT NULL DEFAULT 0"
                )
                database.execSQL(
                    "ALTER TABLE `server_history_summary` ADD COLUMN " +
                        "`unknownConsecutiveFailures` INTEGER NOT NULL DEFAULT 0"
                )
            }
        }

        /**
         * BLOCK v1.0.75 PART C (D-7/D-8) — Room 10 → 11.
         *
         * v10 DID ship: the live device database on 2026-10-27 reports
         * `user_version = 10` (pulled read-only before installing anything),
         * even though the older saved copy `dv61/final.db` is still at 9. The
         * additive columns therefore get their own migration instead of being
         * folded into 10 — folding would make Room's identity check fail on
         * every already-upgraded device.
         */
        val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL(
                    "ALTER TABLE `server_history_summary` ADD COLUMN " +
                        "`missedRefreshCount` INTEGER NOT NULL DEFAULT 0"
                )
                database.execSQL(
                    "ALTER TABLE `server_history_summary` ADD COLUMN `wifiLastFailureAt` INTEGER"
                )
                database.execSQL(
                    "ALTER TABLE `server_history_summary` ADD COLUMN `cellularLastFailureAt` INTEGER"
                )
                database.execSQL(
                    "ALTER TABLE `server_history_summary` ADD COLUMN `unknownLastFailureAt` INTEGER"
                )
            }
        }

        /**
         * Stage G-7 — Room 11 → 12.
         *
         * Two nullable TEXT columns on `VPNGateItem` holding the `sid`/`hid`
         * pair VPN Gate prints on each server's `do_openvpn.aspx` link. They
         * address that server's `.ovpn` download endpoint, which is what lets
         * the profile be fetched on demand rather than carried in every
         * refresh.
         *
         * Purely additive and nullable: an existing row keeps NULL, which is
         * the same state as "the source never published them", so nothing has
         * to be back-filled and no reader has to special-case the old rows.
         */
        val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE `VPNGateItem` ADD COLUMN `openVpnSid` TEXT")
                database.execSQL("ALTER TABLE `VPNGateItem` ADD COLUMN `openVpnHid` TEXT")
            }
        }

        /**
         * Room 12 → 13 — the host half of the download descriptor.
         *
         * Version 12 shipped the two identifiers but not the host they belong
         * to, so a downloaded profile could only be requested from whatever
         * authority the caller guessed. This adds the host the link actually
         * names (`host`/`fqdn` query parameter) as one more nullable column.
         *
         * Additive and nullable, same reasoning as 11 → 12: NULL means "the
         * source did not publish it", which is a state every reader already
         * has to handle for API-only rows.
         */
        val MIGRATION_12_13 = object : Migration(12, 13) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE `VPNGateItem` ADD COLUMN `openVpnDownloadHost` TEXT")
            }
        }

        /** Room 13 → 14: remove the unreliable collector-derived healthScore. */
        val MIGRATION_13_14 = object : Migration(13, 14) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL(
                    "CREATE TABLE IF NOT EXISTS `VPNGateItem_new` (" +
                        "`hostName` TEXT NOT NULL, `ip` TEXT, `score` INTEGER NOT NULL, " +
                        "`ping` INTEGER NOT NULL, `speed` INTEGER NOT NULL, " +
                        "`countryLong` TEXT, `countryShort` TEXT, " +
                        "`numVpnSession` INTEGER NOT NULL, `uptime` INTEGER NOT NULL, " +
                        "`totalUser` INTEGER NOT NULL, `totalTraffic` INTEGER NOT NULL, " +
                        "`logType` TEXT, `operator` TEXT, `message` TEXT, " +
                        "`openVpnConfigData` TEXT, `tcpPort` INTEGER NOT NULL, " +
                        "`udpPort` INTEGER NOT NULL, `isL2TPSupport` INTEGER NOT NULL, " +
                        "`isSSTPSupport` INTEGER NOT NULL, `sstpPort` INTEGER NOT NULL, " +
                        "`sstpPortSource` TEXT NOT NULL, `seTcpPort` INTEGER NOT NULL, " +
                        "`seUdpPort` INTEGER NOT NULL, `seUdpSupported` INTEGER NOT NULL, " +
                        "`firstSeenAt` INTEGER NOT NULL DEFAULT 0, `lastSeenAt` INTEGER NOT NULL DEFAULT 0, " +
                        "`openVpnSid` TEXT, `openVpnHid` TEXT, `openVpnDownloadHost` TEXT, " +
                        "PRIMARY KEY(`hostName`))"
                )
                database.execSQL(
                    "INSERT INTO `VPNGateItem_new` SELECT " +
                        "`hostName`, `ip`, `score`, `ping`, `speed`, `countryLong`, " +
                        "`countryShort`, `numVpnSession`, `uptime`, `totalUser`, " +
                        "`totalTraffic`, `logType`, `operator`, `message`, " +
                        "`openVpnConfigData`, `tcpPort`, `udpPort`, `isL2TPSupport`, " +
                        "`isSSTPSupport`, `sstpPort`, `sstpPortSource`, `seTcpPort`, " +
                        "`seUdpPort`, `seUdpSupported`, `firstSeenAt`, `lastSeenAt`, " +
                        "`openVpnSid`, `openVpnHid`, `openVpnDownloadHost` FROM `VPNGateItem`"
                )
                database.execSQL("DROP TABLE `VPNGateItem`")
                database.execSQL("ALTER TABLE `VPNGateItem_new` RENAME TO `VPNGateItem`")
            }
        }

        /**
         * Room 14 -> 15: durable, per-network/per-protocol behavioural performance.
         * Old CSV/HTML-derived values are deliberately NOT backfilled: they are
         * untrusted and must not masquerade as observations made by this app.
         */
        val MIGRATION_14_15 = object : Migration(14, 15) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE `server_history_event` ADD COLUMN `inboundBytes` INTEGER NOT NULL DEFAULT 0")
                database.execSQL("ALTER TABLE `server_history_event` ADD COLUMN `outboundBytes` INTEGER NOT NULL DEFAULT 0")
                database.execSQL("ALTER TABLE `server_history_event` ADD COLUMN `trafficSessionQualified` INTEGER NOT NULL DEFAULT 0")
                // Pre-v15 success counters meant "handshake completed", not
                // "sustained real traffic". Do not let those legacy successes
                // influence known-good promotion or history tie-breaks.
                database.execSQL(
                    "UPDATE `server_history_summary` SET successCount = 0, lastSuccessAt = NULL, " +
                        "lastSuccessProtocol = NULL, lastSuccessNetwork = NULL, wifiSuccessCount = 0, " +
                        "cellularSuccessCount = 0, unknownNetworkSuccessCount = 0, qualityRejectionCount = 0",
                )
                database.execSQL(
                    "UPDATE `server_history_protocol` SET successCount = 0, lastSuccessAt = NULL",
                )
                database.execSQL(
                    "CREATE TABLE IF NOT EXISTS `server_performance_summary` (" +
                        "`hostName` TEXT NOT NULL, `protocol` TEXT NOT NULL, `networkType` TEXT NOT NULL, " +
                        "`trafficSessionCount` INTEGER NOT NULL, `totalInboundBytes` INTEGER NOT NULL, " +
                        "`totalOutboundBytes` INTEGER NOT NULL, `totalTrafficBytes` INTEGER NOT NULL, " +
                        "`measuredDurationMs` INTEGER NOT NULL, `averageTrafficBps` INTEGER NOT NULL, " +
                        "`peakTrafficBps` INTEGER NOT NULL, `lastTrafficAt` INTEGER, " +
                        "PRIMARY KEY(`hostName`, `protocol`, `networkType`))"
                )
            }
        }

        /** Room 15 -> 16: opt-in SSID snapshot on each server-history event. */
        val MIGRATION_15_16 = object : Migration(15, 16) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE `server_history_event` ADD COLUMN `wifiSsid` TEXT")
                database.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_server_history_event_hostName_wifiSsid_createdAt` " +
                        "ON `server_history_event` (`hostName`, `wifiSsid`, `createdAt`)"
                )
            }
        }

        /** Room 16 -> 17: cover the Wi-Fi SSID ranking aggregate. */
        val MIGRATION_16_17 = object : Migration(16, 17) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_server_history_event_networkType_wifiSsid_hostName_createdAt` " +
                        "ON `server_history_event` (`networkType`, `wifiSsid`, `hostName`, `createdAt`)"
                )
            }
        }

        /**
         * Room 17 -> 18: history has its own database now. Drop only legacy
         * history tables; all primary application tables and their rows remain.
         */
        val MIGRATION_17_18 = object : Migration(17, 18) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("DROP TABLE IF EXISTS `server_history_event`")
                database.execSQL("DROP TABLE IF EXISTS `server_performance_summary`")
                database.execSQL("DROP TABLE IF EXISTS `server_history_protocol`")
                database.execSQL("DROP TABLE IF EXISTS `server_history_summary`")
            }
        }
    }
}
