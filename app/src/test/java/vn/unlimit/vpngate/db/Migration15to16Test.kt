package vn.unlimit.vpngate.db

import androidx.sqlite.db.SupportSQLiteDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy

class Migration15to16Test {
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
    fun migrationIsRegisteredForRoom15To16() {
        assertEquals(15, AppDatabase.MIGRATION_15_16.startVersion)
        assertEquals(16, AppDatabase.MIGRATION_15_16.endVersion)
    }

    @Test
    fun migrationAddsNullableSsidAndLookupIndexWithoutDeletingHistory() {
        val db = RecordingDatabase()
        AppDatabase.MIGRATION_15_16.migrate(db.asDatabase())

        assertEquals(2, db.statements.size)
        assertTrue(db.statements[0].contains("ADD COLUMN `wifiSsid` TEXT"))
        assertTrue(db.statements[1].contains("index_server_history_event_hostName_wifiSsid_createdAt"))
        assertTrue(db.statements[1].contains("(`hostName`, `wifiSsid`, `createdAt`)"))
        assertTrue(db.statements.none { it.contains("DROP", ignoreCase = true) })
        assertTrue(db.statements.none { it.contains("DELETE", ignoreCase = true) })
    }
}
