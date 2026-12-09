package vn.unlimit.vpngate.db

import androidx.sqlite.db.SupportSQLiteDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy

class Migration17to18Test {
    private class RecordingDatabase : InvocationHandler {
        val statements = mutableListOf<String>()
        override fun invoke(proxy: Any, method: Method, args: Array<out Any>?): Any? = when (method.name) {
            "execSQL" -> { statements += args!![0] as String; null }
            "toString" -> "RecordingDatabase"
            "hashCode" -> System.identityHashCode(proxy)
            "equals" -> proxy === args!![0]
            else -> when (method.returnType) {
                Boolean::class.javaPrimitiveType -> false
                Int::class.javaPrimitiveType -> 0
                Long::class.javaPrimitiveType -> 0L
                String::class.java -> ""
                else -> null
            }
        }

        fun asDatabase(): SupportSQLiteDatabase =
            Proxy.newProxyInstance(
                SupportSQLiteDatabase::class.java.classLoader,
                arrayOf(SupportSQLiteDatabase::class.java),
                this,
            ) as SupportSQLiteDatabase
    }

    @Test
    fun `migration is registered from version 17 to 18`() {
        assertEquals(17, AppDatabase.MIGRATION_17_18.startVersion)
        assertEquals(18, AppDatabase.MIGRATION_17_18.endVersion)
        assertEquals(18, APP_DATABASE_VERSION)
    }

    @Test
    fun `migration drops only the four legacy history tables`() {
        val db = RecordingDatabase()
        AppDatabase.MIGRATION_17_18.migrate(db.asDatabase())

        assertEquals(4, db.statements.size)
        val sql = db.statements.joinToString(" ")
        assertTrue(sql.contains("server_history_event"))
        assertTrue(sql.contains("server_performance_summary"))
        assertTrue(sql.contains("server_history_protocol"))
        assertTrue(sql.contains("server_history_summary"))
        assertTrue(db.statements.all { it.startsWith("DROP TABLE IF EXISTS") })
    }

    @Test
    fun `primary schema retains essential entities and excludes history entities`() {
        val schemaFile = File("schemas/vn.unlimit.vpngate.db.AppDatabase/18.json")
        assertTrue("missing primary v18 schema: ${schemaFile.absolutePath}", schemaFile.isFile)
        val schema = schemaFile.readText()
        assertTrue(schema.contains("\"version\": 18") || schema.contains("\"version\":18"))
        for (table in listOf("VPNGateItem", "excluded_apps", "emergency_source_config", "manual_server")) {
            assertTrue("primary schema missing $table", schema.contains(table))
        }
        assertFalse(schema.contains("server_history_summary"))
        assertFalse(schema.contains("server_history_protocol"))
        assertFalse(schema.contains("server_history_event"))
        assertFalse(schema.contains("server_performance_summary"))
        assertFalse(schema.contains("server_history_wifi_ssid"))
    }

    @Test
    fun `history dao is no longer exposed by primary database`() {
        assertFalse(AppDatabase::class.java.declaredMethods.any { it.name == "serverHistoryDao" })
    }
}
