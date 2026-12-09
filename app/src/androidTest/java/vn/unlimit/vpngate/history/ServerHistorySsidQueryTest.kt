package vn.unlimit.vpngate.history

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ServerHistorySsidQueryTest {
    private lateinit var database: ServerHistoryDatabase

    @Before
    fun createDatabase() {
        database = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            ServerHistoryDatabase::class.java,
        ).allowMainThreadQueries().build()
    }

    @After
    fun closeDatabase() {
        database.close()
    }

    @Test
    fun includesServersWhoseOnlyEvidenceIsFromAnotherWifiSsid() {
        val dao = database.serverHistoryDao()
        dao.upsertWifiSsidSummary(
            ServerHistoryWifiSsidSummary(
                hostName = "other-only.example",
                wifiSsid = "Cafe Wi-Fi",
                lastQualifiedSuccessAt = 700L,
                lastObservedAt = 700L,
            ),
        )
        dao.upsertWifiSsidSummary(
            ServerHistoryWifiSsidSummary(
                hostName = "exact.example",
                wifiSsid = "Home Wi-Fi",
                lastQualifiedSuccessAt = 900L,
                lastObservedAt = 900L,
            ),
        )
        dao.upsertWifiSsidSummary(
            ServerHistoryWifiSsidSummary(
                hostName = "exact.example",
                wifiSsid = "Office Wi-Fi",
                lastQualifiedSuccessAt = 800L,
                lastObservedAt = 800L,
            ),
        )
        dao.upsertWifiSsidSummary(
            ServerHistoryWifiSsidSummary(
                hostName = "failed-here.example",
                wifiSsid = "Home Wi-Fi",
                lastServerFailureAt = 1_000L,
                lastObservedAt = 1_000L,
            ),
        )

        val result = dao.wifiSsidHistoryViews("Home Wi-Fi").associateBy { it.hostName }

        val otherOnly = result["other-only.example"]
        assertNotNull("other-Wi-Fi-only server must be returned", otherOnly)
        assertNull(otherOnly?.lastQualifiedSuccessAt)
        assertNull(otherOnly?.lastServerFailureAt)
        assertEquals(700L, otherOnly?.lastOtherWifiSuccessAt)

        val exact = result["exact.example"]
        assertNotNull(exact)
        assertEquals(900L, exact?.lastQualifiedSuccessAt)
        assertEquals(800L, exact?.lastOtherWifiSuccessAt)

        val failedHere = result["failed-here.example"]
        assertNotNull(failedHere)
        assertNull(failedHere?.lastQualifiedSuccessAt)
        assertEquals(1_000L, failedHere?.lastServerFailureAt)
    }
}
