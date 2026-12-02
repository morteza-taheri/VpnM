package vn.unlimit.vpngate.db

import androidx.sqlite.db.SupportSQLiteDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy

class Migration14to15Test {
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
    fun `migration 14 to 15 is registered with correct versions`() {
        assertEquals(14, AppDatabase.MIGRATION_14_15.startVersion)
        assertEquals(15, AppDatabase.MIGRATION_14_15.endVersion)
    }

    @Test
    fun `migration adds actual traffic columns and an isolated performance table`() {
        val db = RecordingDatabase()
        AppDatabase.MIGRATION_14_15.migrate(db.asDatabase())
        val sql = db.statements.joinToString(" ").replace(Regex("\\s+"), " ")
        assertEquals(6, db.statements.size)
        assertTrue(sql.contains("ADD COLUMN `inboundBytes` INTEGER NOT NULL DEFAULT 0"))
        assertTrue(sql.contains("ADD COLUMN `outboundBytes` INTEGER NOT NULL DEFAULT 0"))
        assertTrue(sql.contains("ADD COLUMN `trafficSessionQualified` INTEGER NOT NULL DEFAULT 0"))
        assertTrue(sql.contains("UPDATE `server_history_summary` SET successCount = 0"))
        assertTrue(sql.contains("qualityRejectionCount = 0"))
        assertFalse(sql.contains("consecutiveFailures = 0"))
        assertTrue(sql.contains("UPDATE `server_history_protocol` SET successCount = 0"))
        assertTrue(sql.contains("CREATE TABLE IF NOT EXISTS `server_performance_summary`"))
        assertTrue(sql.contains("`hostName`, `protocol`, `networkType`"))
        assertTrue(db.statements.none { it.contains("DROP", ignoreCase = true) })
        assertTrue(db.statements.none { it.contains("DELETE", ignoreCase = true) })
    }
}
