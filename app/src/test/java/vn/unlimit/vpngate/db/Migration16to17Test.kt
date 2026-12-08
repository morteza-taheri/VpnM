package vn.unlimit.vpngate.db

import androidx.room.Database
import androidx.sqlite.db.SupportSQLiteDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy

class Migration16to17Test {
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
    fun `database schema version is 17`() {
        assertEquals(17, AppDatabase::class.java.getAnnotation(Database::class.java).version)
    }

    @Test
    fun `migration 16 to 17 is registered with correct versions`() {
        assertEquals(16, AppDatabase.MIGRATION_16_17.startVersion)
        assertEquals(17, AppDatabase.MIGRATION_16_17.endVersion)
    }

    @Test
    fun `migration adds a covering index for the SSID history aggregate`() {
        val db = RecordingDatabase()
        AppDatabase.MIGRATION_16_17.migrate(db.asDatabase())

        assertEquals(1, db.statements.size)
        val sql = db.statements.single().replace(Regex("\\s+"), " ")
        assertTrue(sql.contains("CREATE INDEX IF NOT EXISTS"))
        assertTrue(sql.contains("ON `server_history_event` (`networkType`, `wifiSsid`, `hostName`, `createdAt`)"))
    }
}
