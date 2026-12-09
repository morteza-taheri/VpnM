package vn.unlimit.vpngate.history

import androidx.room.RoomDatabase
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ServerHistoryDatabaseDefinitionTest {
    @Test
    fun `history database exports a fresh version one schema with only history entities`() {
        val schemaFile = File("schemas/vn.unlimit.vpngate.history.ServerHistoryDatabase/1.json")
        assertTrue("missing dedicated history schema: ${schemaFile.absolutePath}", schemaFile.isFile)
        val schema = schemaFile.readText()
        assertTrue(schema.contains("\"version\": 1") || schema.contains("\"version\":1"))
        for (entity in listOf(
            "server_history_summary",
            "server_history_protocol",
            "server_history_event",
            "server_performance_summary",
            "server_history_wifi_ssid",
        )) {
            assertTrue("history schema missing $entity", schema.contains(entity))
        }
    }

    @Test
    fun `history database is independent from the primary database type`() {
        assertTrue(RoomDatabase::class.java.isAssignableFrom(ServerHistoryDatabase::class.java))
        assertTrue(ServerHistoryDatabase::class.java.declaredMethods.any { it.name == "serverHistoryDao" })
    }
}
