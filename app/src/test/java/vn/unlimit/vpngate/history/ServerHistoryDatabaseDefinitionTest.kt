package vn.unlimit.vpngate.history

import androidx.room.Database
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerHistoryDatabaseDefinitionTest {
    @Test
    fun `history database starts at version one with only rebuildable history entities`() {
        val schema = ServerHistoryDatabase::class.java.getAnnotation(Database::class.java)
        assertEquals(1, schema.version)
        val entities = schema.entities.toSet()
        assertTrue(entities.contains(ServerHistorySummary::class))
        assertTrue(entities.contains(ServerProtocolSummary::class))
        assertTrue(entities.contains(ServerHistoryEvent::class))
        assertTrue(entities.contains(ServerPerformanceSummary::class))
        assertTrue(entities.contains(ServerHistoryWifiSsidSummary::class))
        assertEquals(5, entities.size)
    }

    @Test
    fun `history database is a separate Room database type`() {
        assertTrue(androidx.room.RoomDatabase::class.java.isAssignableFrom(ServerHistoryDatabase::class.java))
    }
}
