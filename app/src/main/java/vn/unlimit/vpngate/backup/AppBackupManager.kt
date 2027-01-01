package vn.unlimit.vpngate.backup

import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import androidx.preference.PreferenceManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import vn.unlimit.vpngate.App
import vn.unlimit.vpngate.automode.AutoModeLogStore
import vn.unlimit.vpngate.data.model.CollectorLog
import vn.unlimit.vpngate.favourites.FavouriteServers
import vn.unlimit.vpngate.models.VPNGateItem
import vn.unlimit.vpngate.repository.DeletedServers
import vn.unlimit.vpngate.utils.DataUtil
import vn.unlimit.vpngate.utils.NotificationPolicy
import vn.unlimit.vpngate.utils.SplitRoutingSettings
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Coordinates full-app backup export and restore over Android Storage Access
 * Framework (SAF) URIs with zero storage permissions.
 *
 * Exports and restores:
 *  - All SharedPreferences stores (app settings, MS-SSTP settings, traffic
 *    totals, daily stats, IPv6 ULA fallback, favourites, deleted tombstones).
 *  - Primary Room database (`VPNGateItem`, `excluded_apps`,
 *    `emergency_source_config`, `manual_server`).
 *  - `manual_import_servers.json` (`ManualImportStore`).
 *  - Server history Room database (summaries, protocol summaries, event log,
 *    performance summaries, Wi-Fi SSID summaries).
 *  - App display language tag.
 */
object AppBackupManager {

    private const val PREF_GROUP_DEFAULT = "__default__"
    private const val PREF_GROUP_DATA_UTIL = "vpn_setting_data_pro"
    private const val PREF_GROUP_FAVOURITES = "favourite_servers"
    private const val PREF_GROUP_DELETED = "deleted_servers"
    private const val PREF_GROUP_DAILY_TRAFFIC = "daily_traffic"
    private const val PREF_GROUP_SOFTETHER = "softether_vpn"
    private const val PREF_GROUP_IPV6_FALLBACK = "vpngate_ipv6"
    private const val NON_OPENVPN_TRAFFIC_SUFFIX = "_vpnm_non_openvpn_traffic"

    private const val RESTORABLE_PREF_GROUPS = 8

    fun suggestedFileName(nowMs: Long = System.currentTimeMillis()): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(nowMs))
        return "vpnm-backup-$stamp.json"
    }

    suspend fun exportToUri(context: Context, uri: Uri): Result<BackupSummary> =
        withContext(Dispatchers.IO) {
            runCatching {
                val app = context.applicationContext as App
                val payload = buildPayload(app)
                val json = AppBackupCodec.encode(payload)
                val out = app.contentResolver.openOutputStream(uri, "wt")
                    ?: throw IllegalStateException("Could not open backup destination for writing")
                out.use { stream ->
                    stream.write(json.toByteArray(Charsets.UTF_8))
                    stream.flush()
                }
                payload.toSummary()
            }
        }

    suspend fun readAndValidate(context: Context, uri: Uri): BackupDecodeResult =
        withContext(Dispatchers.IO) {
            try {
                val input = context.applicationContext.contentResolver.openInputStream(uri)
                    ?: return@withContext BackupDecodeResult.Invalid(
                        BackupDecodeResult.Reason.EMPTY_OR_CORRUPT,
                        "Could not open selected file",
                    )
                val bytes = input.use { readCappedBytes(it, AppBackupFormat.MAX_BACKUP_BYTES) }
                    ?: return@withContext BackupDecodeResult.Invalid(
                        BackupDecodeResult.Reason.TOO_LARGE,
                        "Backup exceeds ${AppBackupFormat.MAX_BACKUP_BYTES / (1024 * 1024)} MB limit",
                    )
                AppBackupCodec.decode(bytes.toString(Charsets.UTF_8))
            } catch (e: Exception) {
                BackupDecodeResult.Invalid(
                    BackupDecodeResult.Reason.INVALID_JSON,
                    e.message ?: e.javaClass.simpleName,
                )
            }
        }

    suspend fun restore(context: Context, payload: AppBackupPayload): Result<BackupSummary> =
        withContext(Dispatchers.IO) {
            runCatching {
                val app = context.applicationContext as App
                val selfPkg = app.packageName

                // 1. Restore all SharedPreferences groups (skipping live SSTP session keys).
                restorePreferences(app, payload.preferences)

                // 2. Restore favourites & deleted tombstones into both prefs and memory mirrors.
                FavouriteServers.initialise(app)
                FavouriteServers.setAll(payload.favourites.toSet())
                DeletedServers.initialise(app)
                DeletedServers.setAll(payload.deletedServers)

                // 3. Restore primary Room database tables.
                val servers = VPNGateItem.dedupeForStorage(payload.servers.mapNotNull { it.toEntity() })
                app.vpnGateItemDao.deleteAll()
                if (servers.isNotEmpty()) {
                    app.vpnGateItemDao.insertAll(*servers.toTypedArray())
                }

                val excluded = payload.excludedApps
                    .mapNotNull { it.toEntity(selfPackage = selfPkg) }
                    .distinctBy { it.packageName }
                app.excludedAppDao.replaceAll(excluded)

                val sources = payload.emergencySources
                    .mapNotNull { it.toEntity() }
                    .distinctBy { it.url }
                app.emergencySourceConfigDao.replaceAll(sources)

                val manual = payload.manualServers
                    .mapNotNull { it.toEntity() }
                    .distinctBy { Triple(it.host, it.port, it.protocol) }
                app.manualServerDao.replaceAll(manual)

                // 4. Restore CSV/text-imported servers store.
                val imported = payload.manualImportServers.mapNotNull { it.toEntity() }
                app.manualImportStore?.replaceAll(imported)

                // 5. Restore server history database atomically.
                app.serverHistoryDao.replaceAllHistory(
                    summaries = payload.history.summaries.mapNotNull { it.toEntity() },
                    protocols = payload.history.protocols.mapNotNull { it.toEntity() },
                    events = payload.history.events.mapNotNull { it.toEntity() },
                    performance = payload.history.performance.mapNotNull { it.toEntity() },
                    wifiSsids = payload.history.wifiSsids.mapNotNull { it.toEntity() },
                )

                // 6. Re-apply runtime policies derived from restored preferences.
                val dataUtil = app.dataUtil ?: DataUtil(app)
                NotificationPolicy.applyNotificationPreferences(dataUtil, app)
                SplitRoutingSettings.applyOpenVpn(dataUtil, app)
                SplitRoutingSettings.applySstp(dataUtil, app)
                val devMode = dataUtil.getDeveloperMode()
                CollectorLog.enabled = devMode
                AutoModeLogStore.setPaused(!devMode)

                val themeMode = when (dataUtil.getIntSetting(DataUtil.SETTING_THEME, 2)) {
                    1 -> AppCompatDelegate.MODE_NIGHT_NO
                    0 -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
                    else -> AppCompatDelegate.MODE_NIGHT_YES
                }
                withContext(Dispatchers.Main) {
                    AppCompatDelegate.setDefaultNightMode(themeMode)
                    if (payload.languageTag != null) {
                        val locales = if (payload.languageTag.isBlank()) {
                            LocaleListCompat.getEmptyLocaleList()
                        } else {
                            LocaleListCompat.forLanguageTags(payload.languageTag)
                        }
                        AppCompatDelegate.setApplicationLocales(locales)
                    }
                }

                payload.toSummary()
            }
        }

    private suspend fun buildPayload(app: App): AppBackupPayload {
        val prefsMap = LinkedHashMap<String, Map<String, BackupPrefEntry>>(RESTORABLE_PREF_GROUPS)
        prefsMap[PREF_GROUP_DEFAULT] = snapshotPrefs(PreferenceManager.getDefaultSharedPreferences(app))
        prefsMap[PREF_GROUP_DATA_UTIL] = snapshotPrefs(app.getSharedPreferences(PREF_GROUP_DATA_UTIL, Context.MODE_PRIVATE))
        prefsMap[PREF_GROUP_FAVOURITES] = snapshotPrefs(app.getSharedPreferences(PREF_GROUP_FAVOURITES, Context.MODE_PRIVATE))
        prefsMap[PREF_GROUP_DELETED] = snapshotPrefs(app.getSharedPreferences(PREF_GROUP_DELETED, Context.MODE_PRIVATE))
        prefsMap[PREF_GROUP_DAILY_TRAFFIC] = snapshotPrefs(app.getSharedPreferences(PREF_GROUP_DAILY_TRAFFIC, Context.MODE_PRIVATE))
        prefsMap[PREF_GROUP_SOFTETHER] = snapshotPrefs(app.getSharedPreferences(PREF_GROUP_SOFTETHER, Context.MODE_PRIVATE))
        prefsMap[PREF_GROUP_IPV6_FALLBACK] = snapshotPrefs(app.getSharedPreferences(PREF_GROUP_IPV6_FALLBACK, Context.MODE_PRIVATE))
        val nonOpenVpnTrafficName = app.packageName + NON_OPENVPN_TRAFFIC_SUFFIX
        prefsMap[nonOpenVpnTrafficName] = snapshotPrefs(app.getSharedPreferences(nonOpenVpnTrafficName, Context.MODE_PRIVATE))

        val servers = app.vpnGateItemDao.getAll().map { BackupServerDto.from(it) }
        val manualImportServers = app.manualImportStore?.items().orEmpty().map { BackupServerDto.from(it) }
        val manualServers = app.manualServerDao.listAll().map { BackupManualServerDto.from(it) }
        val emergencySources = app.emergencySourceConfigDao.listAll().map { BackupEmergencySourceDto.from(it) }
        val excludedApps = app.excludedAppDao.getAllExcludedApps().map { BackupExcludedAppDto.from(it) }

        FavouriteServers.initialise(app)
        DeletedServers.initialise(app)
        val favourites = FavouriteServers.snapshot().sorted()
        val deletedServers = DeletedServers.snapshot().sorted()

        val history = BackupHistoryDto(
            summaries = app.serverHistoryDao.allSummaries().map { BackupHistorySummaryDto.from(it) },
            protocols = app.serverHistoryDao.allProtocolSummaries().map { BackupProtocolSummaryDto.from(it) },
            events = app.serverHistoryDao.allEvents().map { BackupHistoryEventDto.from(it) },
            performance = app.serverHistoryDao.allPerformanceSummaries().map { BackupPerformanceSummaryDto.from(it) },
            wifiSsids = app.serverHistoryDao.allWifiSsidSummaries().map { BackupWifiSsidSummaryDto.from(it) },
        )

        val pkgInfo = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                app.packageManager.getPackageInfo(app.packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                app.packageManager.getPackageInfo(app.packageName, 0)
            }
        }.getOrNull()

        val versionCode = pkgInfo?.let {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) it.longVersionCode
            else @Suppress("DEPRECATION") it.versionCode.toLong()
        } ?: 0L

        val languageTag = runCatching {
            AppCompatDelegate.getApplicationLocales().toLanguageTags()
        }.getOrNull()

        return AppBackupPayload(
            format = AppBackupFormat.FORMAT_ID,
            schemaVersion = AppBackupFormat.SCHEMA_VERSION,
            exportedAt = System.currentTimeMillis(),
            appVersionName = pkgInfo?.versionName.orEmpty(),
            appVersionCode = versionCode,
            languageTag = languageTag,
            preferences = prefsMap,
            servers = servers,
            manualImportServers = manualImportServers,
            manualServers = manualServers,
            emergencySources = emergencySources,
            excludedApps = excludedApps,
            favourites = favourites,
            deletedServers = deletedServers,
            history = history,
        )
    }

    private fun snapshotPrefs(prefs: SharedPreferences): Map<String, BackupPrefEntry> {
        val result = LinkedHashMap<String, BackupPrefEntry>()
        for ((key, value) in prefs.all) {
            val encoded = BackupPrefEntry.fromRawValue(value) ?: continue
            result[key] = encoded
        }
        return result
    }

    private fun restorePreferences(app: App, groups: Map<String, Map<String, BackupPrefEntry>>) {
        val nonOpenVpnTrafficName = app.packageName + NON_OPENVPN_TRAFFIC_SUFFIX
        val allowedNames = setOf(
            PREF_GROUP_DATA_UTIL,
            PREF_GROUP_FAVOURITES,
            PREF_GROUP_DELETED,
            PREF_GROUP_DAILY_TRAFFIC,
            PREF_GROUP_SOFTETHER,
            PREF_GROUP_IPV6_FALLBACK,
            nonOpenVpnTrafficName,
        )

        groups[PREF_GROUP_DEFAULT]?.let { entries ->
            val filtered = AppBackupCodec.filterDefaultPrefsForRestore(entries)
            val target = PreferenceManager.getDefaultSharedPreferences(app)
            val editor = target.edit()
            for (key in target.all.keys) {
                if (key !in AppBackupCodec.EPHEMERAL_DEFAULT_PREF_KEYS) {
                    editor.remove(key)
                }
            }
            applyEntries(editor, filtered)
            editor.commit()
        }

        for ((name, entries) in groups) {
            if (name == PREF_GROUP_DEFAULT || name !in allowedNames) continue
            val target = app.getSharedPreferences(name, Context.MODE_PRIVATE)
            val editor = target.edit().clear()
            applyEntries(editor, entries)
            editor.commit()
        }
    }

    private fun applyEntries(editor: SharedPreferences.Editor, entries: Map<String, BackupPrefEntry>) {
        for ((key, entry) in entries) {
            val value = entry.toRawValue() ?: continue
            when (value) {
                is Boolean -> editor.putBoolean(key, value)
                is Int -> editor.putInt(key, value)
                is Long -> editor.putLong(key, value)
                is Float -> editor.putFloat(key, value)
                is String -> editor.putString(key, value)
                is Set<*> -> {
                    @Suppress("UNCHECKED_CAST")
                    editor.putStringSet(key, value as Set<String>)
                }
            }
        }
    }

    private fun readCappedBytes(input: InputStream, maxBytes: Int): ByteArray? {
        val buffer = ByteArrayOutputStream(minOf(maxBytes, 64 * 1024))
        val chunk = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val read = input.read(chunk)
            if (read < 0) break
            if (read == 0) continue
            total += read
            if (total > maxBytes) return null
            buffer.write(chunk, 0, read)
        }
        return buffer.toByteArray()
    }
}
