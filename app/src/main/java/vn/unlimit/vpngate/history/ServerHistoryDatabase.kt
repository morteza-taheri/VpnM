package vn.unlimit.vpngate.history

import androidx.room.Database
import androidx.room.RoomDatabase

/**
 * Independent, rebuildable persistence for server-performance evidence.
 *
 * This database is intentionally separate from [vn.unlimit.vpngate.db.AppDatabase]:
 * destructive schema recreation here must never affect the server list,
 * manually added servers, excluded applications, or source configuration.
 *
 * History starts from an empty v1 schema. No legacy history rows are migrated.
 */
@Database(
    entities = [
        ServerHistorySummary::class,
        ServerProtocolSummary::class,
        ServerHistoryEvent::class,
        ServerPerformanceSummary::class,
        ServerHistoryWifiSsidSummary::class,
    ],
    version = 1,
    exportSchema = true,
)
abstract class ServerHistoryDatabase : RoomDatabase() {
    abstract fun serverHistoryDao(): ServerHistoryDao
}
