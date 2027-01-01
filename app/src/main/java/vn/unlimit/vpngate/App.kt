package vn.unlimit.vpngate

import android.annotation.SuppressLint
import android.app.Application
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.appcompat.app.AppCompatDelegate
import androidx.room.Room
import de.blinkt.openvpn.core.OpenVPNService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import vn.unlimit.vpngate.activities.DetailActivity
import vn.unlimit.vpngate.activities.MainActivity
import vn.unlimit.vpngate.data.remote.EmergencySourceConfigDao
import vn.unlimit.vpngate.data.remote.EmergencySourceConfigEntity
import vn.unlimit.vpngate.data.remote.ManualServerDao
import vn.unlimit.vpngate.data.remote.SourceKind
import vn.unlimit.vpngate.data.remote.SourceUrl
import vn.unlimit.vpngate.db.AppDatabase
import vn.unlimit.vpngate.db.ExcludedAppDao
import vn.unlimit.vpngate.db.VPNGateItemDao
import vn.unlimit.vpngate.history.NetworkTypeClassifier
import vn.unlimit.vpngate.history.RoomServerHistorySink
import vn.unlimit.vpngate.history.ServerHistoryDao
import vn.unlimit.vpngate.history.ServerHistorySink
import vn.unlimit.vpngate.models.ExcludedApp
import vn.unlimit.vpngate.utils.AppConfig
import vn.unlimit.vpngate.utils.DataUtil
import vn.unlimit.vpngate.utils.NotificationPolicy
import vn.unlimit.vpngate.utils.ExcludedAppsSeeder

class App : Application() {
    var dataUtil: DataUtil? = null
        private set
    internal lateinit var appDatabase: AppDatabase
    internal lateinit var serverHistoryDatabase: vn.unlimit.vpngate.history.ServerHistoryDatabase
    lateinit var vpnGateItemDao: VPNGateItemDao
    lateinit var excludedAppDao: ExcludedAppDao
    lateinit var emergencySourceConfigDao: EmergencySourceConfigDao

    // Z1-IMPL-D (Roadmap §12.5.2 item D): manually entered servers.
    lateinit var manualServerDao: ManualServerDao

    /**
     * F.29: durable server history.
     *
     * Exposed as its own field (not reached through [vpnGateItemDao]) so a
     * history read can never be folded into the same transaction as
     * `replaceAll`'s `deleteAll()`.
     */
    lateinit var serverHistoryDao: ServerHistoryDao

    /**
     * F.29: the single writer every Auto Mode run records through.
     *
     * Constructed once here so there is exactly one sink per process; a
     * second one would still be safe (the DAO transaction is the real
     * guarantee), but there is no reason for two.
     */
    lateinit var serverHistorySink: ServerHistorySink
        private set

    /**
     * v1.0.54 (§1.6.49) PART 4: servers imported from a CSV file or pasted text.
     *
     * A JSON file rather than a Room table on purpose — see
     * [vn.unlimit.vpngate.repository.ManualImportStore] for why the
     * `manual_server` schema cannot hold a CSV row and why this phase may not
     * widen it. Null only if `filesDir` is somehow unavailable, in which case
     * import is simply unavailable rather than crashing.
     */
    val manualImportStore: vn.unlimit.vpngate.repository.ManualImportStore? by lazy {
        runCatching {
            vn.unlimit.vpngate.repository.ManualImportStore(
                java.io.File(filesDir, "manual_import_servers.json"),
            )
        }.getOrNull()
    }

    /**
     * v1.0.46 (§1.6.39): process-lifetime scope for one-shot startup work.
     *
     * Same shape as `ServerListUpdateScheduler`'s private scope
     * (`CoroutineScope(SupervisorJob() + Dispatchers.IO)`). Used only for the
     * emergency-default seed, which must never block [onCreate].
     */
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Opting out removes stored SSID identifiers without deleting server events
     * or the aggregate history used by Auto Mode.
     */
    fun disableWifiSsidRecording() {
        vn.unlimit.vpngate.history.WifiSsidAccess.setEnabled(this, false)
        appScope.launch {
            runCatching {
                vn.unlimit.vpngate.history.WifiSsidAccess.withPersistenceLock {
                    serverHistoryDao.clearWifiSsidValues()
                }
            }.onFailure { logW("Could not clear stored Wi-Fi SSIDs after opt-out", it) }
        }
    }

    /**
     * Refresh markers are secondary ranking metadata. Persist them asynchronously
     * after the primary server-list transaction has committed.
     */
    fun recordServerListHistoryRefresh(hostNames: List<String>, marker: Long) {
        appScope.launch {
            runCatching { serverHistoryDao.markDatasetSeen(hostNames, marker) }
                .onFailure { logW("Could not update server-history refresh markers", it) }
        }
    }

    /**
     * Ensures the default emergency source has been seeded before a collector
     * decides whether the EMERGENCY rung is available.
     *
     * Startup still schedules this work in the background, but the first
     * collector refresh also awaits this same serialized operation. This
     * removes the first-launch race without blocking Application.onCreate.
     * The existing once-only flag continues to preserve an explicit user
     * deletion or disable choice.
     */
    private val emergencySeedMutex = Mutex()

    suspend fun ensureEmergencyDefaultSeeded(): Boolean {
        emergencySeedMutex.lock()
        try {
            val settings = dataUtil ?: return false
            return runCatching {
                seedEmergencyDefaultIfNeeded(
                    settings,
                    emergencySourceConfigDao,
                    getString(R.string.default_emergency_source_url),
                )
            }.onFailure { logW("Default emergency source seed failed", it) }
                .getOrDefault(false)
        } finally {
            emergencySeedMutex.unlock()
        }
    }

    override fun onCreate() {
        super.onCreate()
        de.blinkt.openvpn.core.GlobalPreferences.setInstance(false, false, false)
        appDatabase = Room.databaseBuilder(applicationContext, AppDatabase::class.java, "vpn_gate_connector")
            .addMigrations(object : androidx.room.migration.Migration(1, 2) {
                override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                    // Migration from version 1 to 2: create excluded_apps table
                    db.execSQL(
                        "CREATE TABLE IF NOT EXISTS `excluded_apps` (" +
                                "`packageName` TEXT NOT NULL, " +
                                "`appName` TEXT NOT NULL, " +
                                "PRIMARY KEY(`packageName`))"
                    )
                }
            })
            .addMigrations(AppDatabase.MIGRATION_2_3)
            .addMigrations(AppDatabase.MIGRATION_3_4)
            .addMigrations(AppDatabase.MIGRATION_4_5)
            // Z1-IMPL-B (Roadmap §12.5.2 item B): emergency server sources.
            .addMigrations(AppDatabase.MIGRATION_5_6)
            // Z1-IMPL-D (Roadmap §12.5.2 item D): manual server entry.
            .addMigrations(AppDatabase.MIGRATION_6_7)
            // RETENTION-IMPL-PHASE-1 (spec §1.6.31): version 7 -> 8 columns.
            .addMigrations(AppDatabase.MIGRATION_7_8)
            // F.29: version 8 -> 9, the three server-history tables. Purely
            // additive — see the migration's own comment.
            .addMigrations(AppDatabase.MIGRATION_8_9)
            // BLOCK v1.0.69 PART 1: version 9 -> 10, additive history columns.
            .addMigrations(AppDatabase.MIGRATION_9_10)
            .addMigrations(AppDatabase.MIGRATION_10_11)
            // Stage G-7: version 11 -> 12, the on-demand OpenVPN download
            // identifiers (`sid`/`hid`). Additive, nullable, no back-fill.
            .addMigrations(AppDatabase.MIGRATION_11_12)
            // Version 12 -> 13: the download host that belongs to those
            // identifiers. Additive and nullable for the same reason.
            .addMigrations(AppDatabase.MIGRATION_12_13)
            .addMigrations(AppDatabase.MIGRATION_13_14)
            .addMigrations(AppDatabase.MIGRATION_14_15)
            .addMigrations(AppDatabase.MIGRATION_15_16)
            .addMigrations(AppDatabase.MIGRATION_16_17)
            .addMigrations(AppDatabase.MIGRATION_17_18)
            .allowMainThreadQueries() // Allow main thread queries for VPN profile configuration
            .build()
        vpnGateItemDao = appDatabase.vpnGateItemDao()
        excludedAppDao = appDatabase.excludedAppDao()
        emergencySourceConfigDao = appDatabase.emergencySourceConfigDao()
        manualServerDao = appDatabase.manualServerDao()
        // Performance history is intentionally isolated from the primary
        // database. Its schema can be recreated without touching user servers,
        // exclusions, source configuration or other essential app data.
        serverHistoryDatabase = Room.databaseBuilder(
            applicationContext,
            vn.unlimit.vpngate.history.ServerHistoryDatabase::class.java,
            "vpn_server_history.db",
        )
            .fallbackToDestructiveMigration()
            .build()
        serverHistoryDao = serverHistoryDatabase.serverHistoryDao()
        // The sink is constructed after the DAO exists but before any Auto Mode
        // run can start, so a run can never observe a half-built sink.
        serverHistorySink = RoomServerHistorySink(
            serverHistoryDao,
            wifiSsidEnabled = { vn.unlimit.vpngate.history.WifiSsidAccess.isEnabled(this) },
        )

        instance = this
        dataUtil = DataUtil(this)

        // Route collector logs to logcat, gated by Developer Mode: when the
        // user turns it off, all collector/auto-mode log lines become no-ops
        // for speed (Settings > Developer Mode).
        vn.unlimit.vpngate.data.model.CollectorLog.sink = { Log.d("VpnGateCollector", it) }
        vn.unlimit.vpngate.data.model.CollectorLog.enabled = dataUtil!!.getDeveloperMode()
        vn.unlimit.vpngate.automode.AutoModeLogStore.setUiCoalesceIntervalMs(180L)
        vn.unlimit.vpngate.automode.AutoModeLogStore.setPaused(!dataUtil!!.getDeveloperMode())
        // Initialize global VPN connection state tracker before any background network jobs
        vn.unlimit.vpngate.state.GlobalVpnTracker.init(this)
        vn.unlimit.vpngate.automode.TunnelStateWatcher.attach(this)

        // Permission revocation is not broadcast to apps. Re-check whenever
        // any VpnM screen returns to the foreground so the opt-in never remains
        // enabled after Android has withdrawn the required permission.
        registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            private var startedActivities = 0

            override fun onActivityCreated(activity: android.app.Activity, state: android.os.Bundle?) = Unit
            override fun onActivityStarted(activity: android.app.Activity) {
                startedActivities++
                vn.unlimit.vpngate.automode.AutoModeModuleLogTap.setForegroundActive(startedActivities > 0)
            }
            override fun onActivityPaused(activity: android.app.Activity) = Unit
            override fun onActivityStopped(activity: android.app.Activity) {
                startedActivities = (startedActivities - 1).coerceAtLeast(0)
                vn.unlimit.vpngate.automode.AutoModeModuleLogTap.setForegroundActive(startedActivities > 0)
            }
            override fun onActivitySaveInstanceState(activity: android.app.Activity, state: android.os.Bundle) = Unit
            override fun onActivityDestroyed(activity: android.app.Activity) = Unit
            override fun onActivityResumed(activity: android.app.Activity) {
                if (vn.unlimit.vpngate.history.WifiSsidAccess.isEnabled(this@App) &&
                    !vn.unlimit.vpngate.history.WifiSsidAccess.hasPermission(this@App)
                ) {
                    disableWifiSsidRecording()
                }
            }
        })

        // Split-routing first-run bootstrap must not depend on the user opening
        // Settings. Download the Iranian IPv4/IPv6 snapshot off the main thread
        // when the feature is enabled and no validated last-known-good cache
        // exists. Failure is non-fatal and never blocks VPN startup.
        appScope.launch {
            val settings = dataUtil ?: return@launch
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                settings.getBooleanSetting(DataUtil.SETTING_SPLIT_ROUTING_ENABLED, false) &&
                settings.getBooleanSetting(DataUtil.SETTING_SPLIT_ROUTING_USE_IRAN_IPS, true)
            ) {
                val repository = vn.unlimit.vpngate.utils.IranIpRulesRepository(this@App)
                if (repository.loadCachedSnapshot() == null) {
                    runCatching { repository.refresh() }
                        .onFailure { logW("Initial Iranian IP rules download failed; VPN remains available", it) }
                }
            }
        }
        // Restore notification preferences before any VPN service can be
        // recreated by Android after process death.
        NotificationPolicy.applyNotificationPreferences(dataUtil!!, this)
        isImportToOpenVPN = AppConfig.getBoolean("vpn_import_open_vpn")

        // v1.0.46 (§1.6.39) CHANGE A: seed the default emergency source from
        // R.string.default_emergency_source_url (written by
        // emergency_csv_publisher.py). Fire-and-forget on IO so startup is
        // never blocked, and wrapped so a seed failure cannot prevent the app
        // from starting. The "once only" decision lives inside
        // [seedEmergencyDefaultIfNeeded]; this block only supplies the inputs.
        appScope.launch {
            ensureEmergencyDefaultSeeded()
            // On first launch (or whenever the local server list is completely empty),
            // automatically pull the emergency server list immediately so users are not
            // left with an empty list regardless of startup screen.
            vn.unlimit.vpngate.repository.ServerListUpdates.forAcquisition(this@App).update()
        }

        // v1.0.54 (§1.6.50) PART 5: seed the default Excluded Apps list, once
        // per install, from assets/default_excluded_apps.
        //
        // Same fire-and-forget shape as the emergency seed above, for the same
        // reason: `getInstalledApplications` on a device with a few hundred
        // packages is tens of milliseconds, and blocking onCreate for it would
        // slow every cold start. The one-shot rule, the installed-only rule and
        // the "empty asset does not burn the flag" rule all live inside
        // [ExcludedAppsSeeder.seedOnce], which is why this block is only the
        // wiring.
        appScope.launch {
            runCatching {
                initializeDefaultExcludedApps()
                ExcludedAppsSeeder.runIfNeeded(this@App)
            }.onFailure { logW("Default excluded apps seed failed", it) }
        }

        // BLOCK v1.0.76 — APP UPDATE CHECKER (D-10): the automatic weekly
        // check. Same fire-and-forget shape as the seeds above; the interval
        // decision, the fail-closed parsing and the once-per-version
        // notification rule live in [AppUpdateWeeklyCheck.runIfNeeded]. A
        // failed check is invisible to the user — the manual button in
        // Settings always works.
        appScope.launch {
            runCatching {
                vn.unlimit.vpngate.update.AppUpdateWeeklyCheck.runIfNeeded(
                    context = this@App,
                    dataUtil = dataUtil!!,
                    log = { logD(it) },
                )
            }.onFailure { logW("App update check failed", it) }
        }

        // Apply the user-selected appearance (System / Light / Dark) before any
        // activity is created so the whole app follows Theme.Material3.DayNight.
        // Default theme is Dark (2).
        val themeMode = when (dataUtil!!.getIntSetting(DataUtil.SETTING_THEME, 2)) {
            1 -> AppCompatDelegate.MODE_NIGHT_NO
            0 -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
            else -> AppCompatDelegate.MODE_NIGHT_YES
        }
        AppCompatDelegate.setDefaultNightMode(themeMode)

        // Scheduled server list refresh. isDue() is a cheap persisted check, so
        // calling it on every app start can never produce more than one download
        // per configured interval, and a manual Update press racing this is
        // rejected by the updater's own concurrency guard.
        vn.unlimit.vpngate.repository.ServerListUpdateScheduler.runIfDue()

        // Make notification open DetailActivity
        OpenVPNService.setNotificationActivityClass(
            if (dataUtil!!.getIntSetting(
                    DataUtil.SETTING_STARTUP_SCREEN,
                    0
                ) == 0
            ) DetailActivity::class.java else MainActivity::class.java
        )
        // BLOCK v1.0.81: load the starred servers before any list is drawn.
        vn.unlimit.vpngate.favourites.FavouriteServers.initialise(this)
    }

    private fun initializeDefaultExcludedApps() {
        // v1.0.88 — the app must NOT exclude itself from its own tunnel.
        //
        // The previous code seeded `packageName` into `excluded_apps` with the
        // comment "always exclude self, hidden from user, cannot be removed".
        // That silently disabled the one mechanism that makes the server list
        // updatable on a censored network, and only for ONE protocol.
        //
        // `vpnLib` (OpenVPN) applies the exclusion list in
        // `OpenVPNService.newVPNBuilder` (`addDisallowedApplication`), so the
        // device's VPN `TransportInfo` listed UIDs `…-10342, 10345-…` — our own
        // UID 10344 was absent. Every collector request bound to that network
        // was therefore sent into a tunnel that does not carry this app's
        // traffic, and failed with `Connection reset`; the ladder, correctly,
        // never fell back to PHYSICAL while a "usable, bound" tunnel existed,
        // so the refresh failed outright. Reproduced on device 2026-11-25 with
        // OpenVPN connected.
        //
        // SSTP never read the list, which is why the same build refreshed
        // perfectly over MS-SSTP and not over OpenVPN.
        //
        // Excluding self buys nothing: every stack protects its own transport
        // socket with `VpnService.protect()`, so the tunnel's control
        // connection cannot loop through the tunnel it establishes. Users can
        // still exclude any OTHER app.
        //
        // The row is deleted rather than merely not seeded, because every
        // existing install already has it.
        try {
            excludedAppDao.deleteByPackageName(packageName)
        } catch (e: Exception) {
            Log.e(TAG, "Error removing self from the excluded-apps list", e)
        }

        // Add Android Auto as default excluded app
        val androidAuto = ExcludedApp(
            packageName = "com.google.android.projection.gearhead",
            appName = "Android Auto"
        )

        // Check if Android Auto is already added
        try {
            val existing = excludedAppDao.isAppExcluded(androidAuto.packageName)
            if (existing == 0) {
                // First time - add synchronously to ensure it's available immediately
                excludedAppDao.insertExcludedApp(androidAuto)
                Log.d(TAG, "Added Android Auto as default excluded app")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error initializing default excluded apps", e)
            // Try to add on background thread as fallback
            Thread {
                try {
                    val existing = excludedAppDao.isAppExcluded(androidAuto.packageName)
                    if (existing == 0) {
                        excludedAppDao.insertExcludedApp(androidAuto)
                        Log.d(TAG, "Added Android Auto as default excluded app (fallback)")
                    }
                } catch (e2: Exception) {
                    Log.e(TAG, "Error in fallback initialization", e2)
                }
            }.start()
        }
    }

    companion object {
        private const val TAG = "VpnGateApp"

        @JvmStatic
        var instance: App? = null
            private set
        var isImportToOpenVPN: Boolean = false
            private set

        fun getResourceString(resId: Int): String {
            return instance!!.getString(resId)
        }

        /**
         * v1.0.46 (§1.6.39) — seed the default emergency source exactly once.
         *
         * The publisher writes the URL into
         * `R.string.default_emergency_source_url`, but before this phase no
         * Kotlin code read it, so a fresh install had an empty
         * `emergency_source_config` table and `ServerListUpdates`'s
         * `emergencyDataset()` (which calls `dao.listEnabled()`) never had a
         * source to fetch.
         *
         * Operator decision (2026-11-28): the seeded row is **enabled**, not
         * disabled. The emergency list is the app's last-resort dataset on a
         * censored link, and a fallback the user has to switch on after the
         * refresh has already failed is not a fallback. The user can still turn
         * it off in Settings, and that choice is never overridden.
         *
         * Contract:
         *  - **Once only.** Guarded by
         *    [DataUtil.hasSeededEmergencyDefault]. A user who deletes the
         *    seeded row has made an explicit choice, so an empty table after
         *    the flag is set is NOT re-seeded.
         *  - **Non-destructive.** If the table already holds any row (enabled
         *    or not — a user may have disabled their own source), nothing is
         *    inserted and only the flag is set.
         *  - **Upgrade-safe.** A row seeded by an older build still points at
         *    the retired `emergency-sources/servers.csv` URL; it is rewritten
         *    in place to the current URL (and enabled) exactly once, so an
         *    upgraded install ends up with the same state as a fresh one.
         *  - **Idempotent.** Re-running with the flag set is a no-op, so a
         *    duplicate row can never be created.
         *  - **Non-fatal.** Never throws; a failure leaves the flag unset so
         *    the next start retries.
         *
         * Deliberately takes its three collaborators as parameters so a plain
         * JVM test can drive it with a fake DAO and the in-memory preference
         * seam, without an `Application`, a `Context` or Room.
         *
         * @return true only when this call inserted the row.
         */
        internal suspend fun seedEmergencyDefaultIfNeeded(
            dataUtil: DataUtil,
            dao: EmergencySourceConfigDao,
            url: String,
            now: Long = System.currentTimeMillis(),
        ): Boolean = try {
            if (dataUtil.hasSeededEmergencyDefault()) {
                // Upgrade path: an older build seeded the retired URL. Fix it in
                // place so the row the user already has keeps working.
                migrateSeededEmergencyUrl(dao, url, now)
                false
            } else {
                val candidate = url.trim()
                when {
                    candidate.isEmpty() -> {
                        // Publisher has not run yet, or the resource was cleared.
                        false
                    }
                    SourceUrl.parse(candidate, SourceKind.EMERGENCY_CSV) == null -> {
                        logW("Default emergency URL is not valid; skipping seed")
                        false
                    }
                    else -> {
                        val existing = dao.observeAll().first()
                        if (existing.isNotEmpty()) {
                            // The user already has a source; never overwrite it.
                            dataUtil.markEmergencyDefaultSeeded()
                            logD("Emergency source already configured; default not seeded")
                            false
                        } else {
                            dao.upsert(
                                EmergencySourceConfigEntity(
                                    url = candidate,
                                    label = DEFAULT_EMERGENCY_LABEL,
                                    enabled = true,
                                    createdAt = now,
                                    updatedAt = now,
                                ),
                            )
                            dataUtil.markEmergencyDefaultSeeded()
                            logD("Seeded default emergency source enabled by default")
                            true
                        }
                    }
                }
            }
        } catch (e: Exception) {
            // Never let a seed failure stop the app from starting.
            logW("Default emergency source seed failed", e)
            false
        }

        /**
         * 2026-11-28 — rewrite a row seeded with the retired URL.
         *
         * The published list moved from `emergency-sources/servers.csv` to
         * `Servers.csv` at the repository root. Every install that has already
         * run the old seeder holds the old URL and `enabled = 0`, so on upgrade
         * it would keep polling a path that no longer exists — and the user
         * would have to fix it by hand. This moves that one row to the current
         * URL and enables it.
         *
         * Deliberately narrow: it only ever touches a row whose URL is EXACTLY
         * [LEGACY_DEFAULT_EMERGENCY_URL], i.e. a row this app created. A
         * user-added source, a user-disabled row with the current URL, and an
         * empty table (the user deleted the row) are all left alone.
         *
         * @return true when a row was migrated.
         */
        internal suspend fun migrateSeededEmergencyUrl(
            dao: EmergencySourceConfigDao,
            url: String,
            now: Long = System.currentTimeMillis(),
        ): Boolean = try {
            val candidate = url.trim()
            if (candidate.isEmpty() || candidate == LEGACY_DEFAULT_EMERGENCY_URL) {
                false
            } else {
                val legacy = dao.getByUrl(LEGACY_DEFAULT_EMERGENCY_URL)
                when {
                    legacy == null -> false
                    dao.getByUrl(candidate) != null -> {
                        // Both rows exist: keep the current one untouched and
                        // drop only the retired duplicate.
                        dao.deleteByUrl(LEGACY_DEFAULT_EMERGENCY_URL)
                        logD("Removed the retired emergency source URL")
                        true
                    }
                    else -> {
                        dao.upsert(legacy.copy(url = candidate, enabled = true, updatedAt = now))
                        logD("Migrated the seeded emergency source to the current URL (enabled)")
                        true
                    }
                }
            }
        } catch (e: Exception) {
            logW("Emergency source migration failed", e)
            false
        }

        /** Label written on the seeded row, so the UI can tell it from user rows. */
        internal const val DEFAULT_EMERGENCY_LABEL: String = "Default"

        /**
         * The URL older builds seeded (the retired `emergency-sources/` folder).
         * Kept only so [migrateSeededEmergencyUrl] can recognise that row.
         */
        internal const val LEGACY_DEFAULT_EMERGENCY_URL: String =
            "https://raw.githubusercontent.com/morteza-taheri/VpnM/main/emergency-sources/servers.csv"

        /**
         * `android.util.Log` is a throwing stub on a plain JVM (this module's
         * unit tests have no `returnDefaultValues`), so every log call in the
         * seeder is wrapped: a diagnostic must never change the outcome.
         */
        private fun logD(message: String) {
            runCatching { Log.d(TAG, message) }
        }

        private fun logW(message: String, error: Throwable? = null) {
            runCatching { if (error != null) Log.w(TAG, message, error) else Log.w(TAG, message) }
        }
        // Default VpnProfileCompat mode for openvpn2.4.x compatibility with softether vpn server
        const val VPN_PROFILE_COMPAT_MODE_24X = 20400
    }
}
