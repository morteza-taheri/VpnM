package vn.unlimit.vpngate

import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import vn.unlimit.vpngate.models.ExcludedApp

@RunWith(AndroidJUnit4::class)
class ExcludeAppsTest {

    private lateinit var app: App
    private lateinit var packageManager: PackageManager

    @Before
    fun setup() {
        app = ApplicationProvider.getApplicationContext() as App
        packageManager = app.packageManager
    }

    @Test
    fun testDatabaseOperations() {
        val testApps = listOf(
            ExcludedApp("com.example.test1", "Test App 1"),
            ExcludedApp("com.example.test2", "Test App 2"),
            ExcludedApp("com.android.settings", "Settings")
        )

        app.excludedAppDao.getAllExcludedApps().forEach {
            app.excludedAppDao.deleteExcludedApp(it)
        }

        val appsToSave = testApps.take(2)
        appsToSave.forEach { app.excludedAppDao.insertExcludedApp(it) }

        val savedApps = app.excludedAppDao.getAllExcludedApps()
        assertEquals("Should have 2 saved apps", 2, savedApps.size)

        val isExcluded1 = app.excludedAppDao.isAppExcluded("com.example.test1")
        val isExcluded2 = app.excludedAppDao.isAppExcluded("com.example.test2")
        val isExcluded3 = app.excludedAppDao.isAppExcluded("com.android.settings")

        assertEquals("App should be excluded", 1, isExcluded1)
        assertEquals("App should be excluded", 1, isExcluded2)
        assertEquals("App should not be excluded", 0, isExcluded3)

        appsToSave.forEach { app.excludedAppDao.deleteExcludedApp(it) }
    }

    @Test
    fun testSystemAppListing() {
        val installedApps = packageManager.getInstalledApplications(PackageManager.GET_META_DATA)
        val systemApps = installedApps.filter { appInfo ->
            (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0 ||
                (appInfo.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
        }

        assertTrue("Should have system apps installed", systemApps.isNotEmpty())

        val systemAppPackages = systemApps.map { it.packageName }
        val hasSettings = systemAppPackages.contains("com.android.settings")
        val hasSystemUI = systemAppPackages.any { it.contains("systemui") }

        assertTrue("Should include Settings app", hasSettings || hasSystemUI)
    }

    @Test
    fun testExcludeAppsManagerButtonText() {
        val manager = vn.unlimit.vpngate.utils.ExcludeAppsManager(app)

        app.excludedAppDao.getAllExcludedApps().forEach {
            app.excludedAppDao.deleteExcludedApp(it)
        }
        val initialCount = manager.getExcludedAppsCount()
        assertEquals("Initial count should be 0", 0, initialCount)

        val testApps = listOf(
            ExcludedApp("com.example.test1", "Test App 1"),
            ExcludedApp("com.example.test2", "Test App 2")
        )
        testApps.forEach { app.excludedAppDao.insertExcludedApp(it) }

        val updatedCount = manager.getExcludedAppsCount()
        assertEquals("Updated count should be 2", 2, updatedCount)

        testApps.forEach { app.excludedAppDao.deleteExcludedApp(it) }
    }
}
