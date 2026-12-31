package vn.unlimit.vpngate.backup

import com.google.gson.Gson
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import com.google.gson.annotations.SerializedName
import vn.unlimit.vpngate.data.model.VpnPortSource
import vn.unlimit.vpngate.data.remote.EmergencySourceConfigEntity
import vn.unlimit.vpngate.data.remote.ManualServerEntity
import vn.unlimit.vpngate.history.ServerHistoryEvent
import vn.unlimit.vpngate.history.ServerHistorySummary
import vn.unlimit.vpngate.history.ServerHistoryWifiSsidSummary
import vn.unlimit.vpngate.history.ServerPerformanceSummary
import vn.unlimit.vpngate.history.ServerProtocolSummary
import vn.unlimit.vpngate.models.ExcludedApp
import vn.unlimit.vpngate.models.VPNGateItem

/**
 * R8-safe full application backup format (`vpnm-full-backup`, schema v1).
 *
 * Every serialized field carries an explicit [@SerializedName] so backups
 * remain readable across debug/release builds and app updates even with R8
 * minification enabled.
 */
object AppBackupFormat {
    const val FORMAT_ID = "vpnm-full-backup"
    const val SCHEMA_VERSION = 1
    const val MAX_BACKUP_BYTES = 32 * 1024 * 1024 // 32 MiB hard safety cap
}

data class BackupSummary(
    val exportedAt: Long,
    val appVersionName: String,
    val serverCount: Int,
    val manualServerCount: Int,
    val importedServerCount: Int,
    val emergencySourceCount: Int,
    val excludedAppCount: Int,
    val historySummaryCount: Int,
    val historyEventCount: Int,
    val historyPerformanceCount: Int,
    val favouriteCount: Int,
    val preferenceGroupCount: Int,
)

sealed interface BackupDecodeResult {
    data class Valid(val payload: AppBackupPayload, val summary: BackupSummary) : BackupDecodeResult
    data class Invalid(val reason: Reason, val detail: String = "") : BackupDecodeResult

    enum class Reason {
        INVALID_JSON,
        WRONG_FORMAT,
        UNSUPPORTED_SCHEMA,
        TOO_LARGE,
        EMPTY_OR_CORRUPT,
    }
}

data class AppBackupPayload(
    @SerializedName("format") val format: String = AppBackupFormat.FORMAT_ID,
    @SerializedName("schemaVersion") val schemaVersion: Int = AppBackupFormat.SCHEMA_VERSION,
    @SerializedName("exportedAt") val exportedAt: Long = 0L,
    @SerializedName("appVersionName") val appVersionName: String = "",
    @SerializedName("appVersionCode") val appVersionCode: Long = 0L,
    @SerializedName("languageTag") val languageTag: String? = null,
    @SerializedName("preferences") val preferences: Map<String, Map<String, BackupPrefEntry>> = emptyMap(),
    @SerializedName("servers") val servers: List<BackupServerDto> = emptyList(),
    @SerializedName("manualImportServers") val manualImportServers: List<BackupServerDto> = emptyList(),
    @SerializedName("manualServers") val manualServers: List<BackupManualServerDto> = emptyList(),
    @SerializedName("emergencySources") val emergencySources: List<BackupEmergencySourceDto> = emptyList(),
    @SerializedName("excludedApps") val excludedApps: List<BackupExcludedAppDto> = emptyList(),
    @SerializedName("favourites") val favourites: List<String> = emptyList(),
    @SerializedName("deletedServers") val deletedServers: List<String> = emptyList(),
    @SerializedName("history") val history: BackupHistoryDto = BackupHistoryDto(),
) {
    fun toSummary(): BackupSummary = BackupSummary(
        exportedAt = exportedAt,
        appVersionName = appVersionName,
        serverCount = servers.size,
        manualServerCount = manualServers.size,
        importedServerCount = manualImportServers.size,
        emergencySourceCount = emergencySources.size,
        excludedAppCount = excludedApps.size,
        historySummaryCount = history.summaries.size,
        historyEventCount = history.events.size,
        historyPerformanceCount = history.performance.size,
        favouriteCount = favourites.size,
        preferenceGroupCount = preferences.size,
    )
}

data class BackupPrefEntry(
    @SerializedName("type") val type: String = TYPE_STRING,
    @SerializedName("booleanValue") val booleanValue: Boolean? = null,
    @SerializedName("intValue") val intValue: Int? = null,
    @SerializedName("longValue") val longValue: Long? = null,
    @SerializedName("floatValue") val floatValue: Float? = null,
    @SerializedName("stringValue") val stringValue: String? = null,
    @SerializedName("stringSetValue") val stringSetValue: List<String>? = null,
) {
    fun toRawValue(): Any? = when (type) {
        TYPE_BOOLEAN -> booleanValue
        TYPE_INT -> intValue
        TYPE_LONG -> longValue
        TYPE_FLOAT -> floatValue?.takeIf { it.isFinite() }
        TYPE_STRING -> stringValue
        TYPE_STRING_SET -> stringSetValue?.toSet()
        else -> null
    }

    companion object {
        const val TYPE_BOOLEAN = "boolean"
        const val TYPE_INT = "int"
        const val TYPE_LONG = "long"
        const val TYPE_FLOAT = "float"
        const val TYPE_STRING = "string"
        const val TYPE_STRING_SET = "string_set"

        fun fromRawValue(value: Any?): BackupPrefEntry? = when (value) {
            is Boolean -> BackupPrefEntry(type = TYPE_BOOLEAN, booleanValue = value)
            is Int -> BackupPrefEntry(type = TYPE_INT, intValue = value)
            is Long -> BackupPrefEntry(type = TYPE_LONG, longValue = value)
            is Float -> if (value.isFinite()) BackupPrefEntry(type = TYPE_FLOAT, floatValue = value) else null
            is String -> BackupPrefEntry(type = TYPE_STRING, stringValue = value)
            is Set<*> -> BackupPrefEntry(
                type = TYPE_STRING_SET,
                stringSetValue = value.filterIsInstance<String>().sorted(),
            )
            else -> null
        }
    }
}

data class BackupServerDto(
    @SerializedName("hostName") val hostName: String = "",
    @SerializedName("ip") val ip: String? = null,
    @SerializedName("score") val score: Int = 0,
    @SerializedName("ping") val ping: Int = 0,
    @SerializedName("speed") val speed: Int = 0,
    @SerializedName("countryLong") val countryLong: String? = null,
    @SerializedName("countryShort") val countryShort: String? = null,
    @SerializedName("numVpnSession") val numVpnSession: Int = 0,
    @SerializedName("uptime") val uptime: Int = 0,
    @SerializedName("totalUser") val totalUser: Int = 0,
    @SerializedName("totalTraffic") val totalTraffic: Long = 0L,
    @SerializedName("logType") val logType: String? = null,
    @SerializedName("operator") val operator: String? = null,
    @SerializedName("message") val message: String? = null,
    @SerializedName("openVpnConfigData") val openVpnConfigData: String? = null,
    @SerializedName("tcpPort") val tcpPort: Int = 0,
    @SerializedName("udpPort") val udpPort: Int = 0,
    @SerializedName("isL2TPSupport") val isL2TPSupport: Boolean = false,
    @SerializedName("isSSTPSupport") val isSSTPSupport: Boolean = false,
    @SerializedName("sstpPort") val sstpPort: Int = 0,
    @SerializedName("sstpPortSource") val sstpPortSource: String = VpnPortSource.UNKNOWN,
    @SerializedName("seTcpPort") val seTcpPort: Int = 0,
    @SerializedName("seUdpPort") val seUdpPort: Int = 0,
    @SerializedName("seUdpSupported") val seUdpSupported: Boolean = false,
    @SerializedName("firstSeenAt") val firstSeenAt: Long = 0L,
    @SerializedName("lastSeenAt") val lastSeenAt: Long = 0L,
    @SerializedName("openVpnDownloadSid") val openVpnDownloadSid: String? = null,
    @SerializedName("openVpnDownloadHid") val openVpnDownloadHid: String? = null,
    @SerializedName("openVpnDownloadHost") val openVpnDownloadHost: String? = null,
) {
    fun toEntity(): VPNGateItem? {
        val key = hostName.trim()
        if (key.isEmpty()) return null
        return VPNGateItem(
            hostName = key,
            ip = ip,
            score = score,
            ping = ping,
            speed = speed,
            countryLong = countryLong,
            countryShort = countryShort,
            numVpnSession = numVpnSession,
            uptime = uptime,
            totalUser = totalUser,
            totalTraffic = totalTraffic,
            logType = logType,
            operator = operator,
            message = message,
            openVpnConfigData = openVpnConfigData,
            tcpPort = tcpPort,
            udpPort = udpPort,
            isL2TPSupport = isL2TPSupport,
            isSSTPSupport = isSSTPSupport,
            sstpPort = sstpPort,
            sstpPortSource = VpnPortSource.normalized(sstpPortSource),
            seTcpPort = seTcpPort,
            seUdpPort = seUdpPort,
            seUdpSupported = seUdpSupported,
            firstSeenAt = firstSeenAt,
            lastSeenAt = lastSeenAt,
            openVpnDownloadSid = openVpnDownloadSid,
            openVpnDownloadHid = openVpnDownloadHid,
            openVpnDownloadHost = openVpnDownloadHost,
        )
    }

    companion object {
        fun from(item: VPNGateItem): BackupServerDto = BackupServerDto(
            hostName = item.hostName,
            ip = item.ip,
            score = item.score,
            ping = item.ping,
            speed = item.speed,
            countryLong = item.countryLong,
            countryShort = item.countryShort,
            numVpnSession = item.numVpnSession,
            uptime = item.uptime,
            totalUser = item.totalUser,
            totalTraffic = item.totalTraffic,
            logType = item.logType,
            operator = item.operator,
            message = item.message,
            openVpnConfigData = item.openVpnConfigData,
            tcpPort = item.tcpPort,
            udpPort = item.udpPort,
            isL2TPSupport = item.isL2TPSupport,
            isSSTPSupport = item.isSSTPSupport,
            sstpPort = item.sstpPort,
            sstpPortSource = VpnPortSource.normalized(item.sstpPortSource),
            seTcpPort = item.seTcpPort,
            seUdpPort = item.seUdpPort,
            seUdpSupported = item.seUdpSupported,
            firstSeenAt = item.firstSeenAt,
            lastSeenAt = item.lastSeenAt,
            openVpnDownloadSid = item.openVpnDownloadSid,
            openVpnDownloadHid = item.openVpnDownloadHid,
            openVpnDownloadHost = item.openVpnDownloadHost,
        )
    }
}

data class BackupManualServerDto(
    @SerializedName("id") val id: Long = 0L,
    @SerializedName("host") val host: String = "",
    @SerializedName("port") val port: Int = 0,
    @SerializedName("protocol") val protocol: String = "",
    @SerializedName("label") val label: String? = null,
    @SerializedName("notes") val notes: String? = null,
    @SerializedName("enabled") val enabled: Boolean = true,
    @SerializedName("createdAt") val createdAt: Long = 0L,
    @SerializedName("updatedAt") val updatedAt: Long = 0L,
) {
    fun toEntity(): ManualServerEntity? {
        val h = host.trim()
        val p = protocol.trim()
        if (h.isEmpty() || p.isEmpty() || port !in 1..65535) return null
        return ManualServerEntity(
            id = 0L, // Let Room assign clean primary keys on restore
            host = h,
            port = port,
            protocol = p,
            label = label,
            notes = notes,
            enabled = enabled,
            createdAt = createdAt,
            updatedAt = updatedAt,
        )
    }

    companion object {
        fun from(entity: ManualServerEntity): BackupManualServerDto = BackupManualServerDto(
            id = entity.id,
            host = entity.host,
            port = entity.port,
            protocol = entity.protocol,
            label = entity.label,
            notes = entity.notes,
            enabled = entity.enabled,
            createdAt = entity.createdAt,
            updatedAt = entity.updatedAt,
        )
    }
}

data class BackupEmergencySourceDto(
    @SerializedName("url") val url: String = "",
    @SerializedName("label") val label: String? = null,
    @SerializedName("enabled") val enabled: Boolean = true,
    @SerializedName("createdAt") val createdAt: Long = 0L,
    @SerializedName("updatedAt") val updatedAt: Long = 0L,
) {
    fun toEntity(): EmergencySourceConfigEntity? {
        val u = url.trim()
        if (u.isEmpty()) return null
        return EmergencySourceConfigEntity(
            id = 0,
            url = u,
            label = label,
            enabled = enabled,
            createdAt = createdAt,
            updatedAt = updatedAt,
        )
    }

    companion object {
        fun from(entity: EmergencySourceConfigEntity): BackupEmergencySourceDto = BackupEmergencySourceDto(
            url = entity.url,
            label = entity.label,
            enabled = entity.enabled,
            createdAt = entity.createdAt,
            updatedAt = entity.updatedAt,
        )
    }
}

data class BackupExcludedAppDto(
    @SerializedName("packageName") val packageName: String = "",
    @SerializedName("appName") val appName: String = "",
) {
    fun toEntity(selfPackage: String? = null): ExcludedApp? {
        val pkg = packageName.trim()
        if (pkg.isEmpty() || (selfPackage != null && pkg == selfPackage)) return null
        return ExcludedApp(packageName = pkg, appName = appName.ifBlank { pkg })
    }

    companion object {
        fun from(entity: ExcludedApp): BackupExcludedAppDto =
            BackupExcludedAppDto(packageName = entity.packageName, appName = entity.appName)
    }
}

data class BackupHistoryDto(
    @SerializedName("summaries") val summaries: List<BackupHistorySummaryDto> = emptyList(),
    @SerializedName("protocols") val protocols: List<BackupProtocolSummaryDto> = emptyList(),
    @SerializedName("events") val events: List<BackupHistoryEventDto> = emptyList(),
    @SerializedName("performance") val performance: List<BackupPerformanceSummaryDto> = emptyList(),
    @SerializedName("wifiSsids") val wifiSsids: List<BackupWifiSsidSummaryDto> = emptyList(),
)

data class BackupHistorySummaryDto(
    @SerializedName("hostName") val hostName: String = "",
    @SerializedName("firstObservedAt") val firstObservedAt: Long? = null,
    @SerializedName("lastAttemptAt") val lastAttemptAt: Long? = null,
    @SerializedName("lastSuccessAt") val lastSuccessAt: Long? = null,
    @SerializedName("lastFailureAt") val lastFailureAt: Long? = null,
    @SerializedName("lastTimeoutAt") val lastTimeoutAt: Long? = null,
    @SerializedName("successCount") val successCount: Int = 0,
    @SerializedName("failureCount") val failureCount: Int = 0,
    @SerializedName("timeoutCount") val timeoutCount: Int = 0,
    @SerializedName("consecutiveFailures") val consecutiveFailures: Int = 0,
    @SerializedName("lastSuccessProtocol") val lastSuccessProtocol: String? = null,
    @SerializedName("lastSuccessNetwork") val lastSuccessNetwork: String? = null,
    @SerializedName("lastFailureReason") val lastFailureReason: String? = null,
    @SerializedName("wifiSuccessCount") val wifiSuccessCount: Int = 0,
    @SerializedName("wifiFailureCount") val wifiFailureCount: Int = 0,
    @SerializedName("cellularSuccessCount") val cellularSuccessCount: Int = 0,
    @SerializedName("cellularFailureCount") val cellularFailureCount: Int = 0,
    @SerializedName("unknownNetworkSuccessCount") val unknownNetworkSuccessCount: Int = 0,
    @SerializedName("unknownNetworkFailureCount") val unknownNetworkFailureCount: Int = 0,
    @SerializedName("qualityRejectionCount") val qualityRejectionCount: Int = 0,
    @SerializedName("lastRefreshSeenAt") val lastRefreshSeenAt: Long? = null,
    @SerializedName("firstListedAt") val firstListedAt: Long? = null,
    @SerializedName("wifiConsecutiveFailures") val wifiConsecutiveFailures: Int = 0,
    @SerializedName("cellularConsecutiveFailures") val cellularConsecutiveFailures: Int = 0,
    @SerializedName("unknownConsecutiveFailures") val unknownConsecutiveFailures: Int = 0,
    @SerializedName("missedRefreshCount") val missedRefreshCount: Int = 0,
    @SerializedName("wifiLastFailureAt") val wifiLastFailureAt: Long? = null,
    @SerializedName("cellularLastFailureAt") val cellularLastFailureAt: Long? = null,
    @SerializedName("unknownLastFailureAt") val unknownLastFailureAt: Long? = null,
) {
    fun toEntity(): ServerHistorySummary? {
        val key = hostName.trim()
        if (key.isEmpty()) return null
        return ServerHistorySummary(
            hostName = key,
            firstObservedAt = firstObservedAt,
            lastAttemptAt = lastAttemptAt,
            lastSuccessAt = lastSuccessAt,
            lastFailureAt = lastFailureAt,
            lastTimeoutAt = lastTimeoutAt,
            successCount = successCount,
            failureCount = failureCount,
            timeoutCount = timeoutCount,
            consecutiveFailures = consecutiveFailures,
            lastSuccessProtocol = lastSuccessProtocol,
            lastSuccessNetwork = lastSuccessNetwork,
            lastFailureReason = lastFailureReason,
            wifiSuccessCount = wifiSuccessCount,
            wifiFailureCount = wifiFailureCount,
            cellularSuccessCount = cellularSuccessCount,
            cellularFailureCount = cellularFailureCount,
            unknownNetworkSuccessCount = unknownNetworkSuccessCount,
            unknownNetworkFailureCount = unknownNetworkFailureCount,
            qualityRejectionCount = qualityRejectionCount,
            lastRefreshSeenAt = lastRefreshSeenAt,
            firstListedAt = firstListedAt,
            wifiConsecutiveFailures = wifiConsecutiveFailures,
            cellularConsecutiveFailures = cellularConsecutiveFailures,
            unknownConsecutiveFailures = unknownConsecutiveFailures,
            missedRefreshCount = missedRefreshCount,
            wifiLastFailureAt = wifiLastFailureAt,
            cellularLastFailureAt = cellularLastFailureAt,
            unknownLastFailureAt = unknownLastFailureAt,
        )
    }

    companion object {
        fun from(e: ServerHistorySummary): BackupHistorySummaryDto = BackupHistorySummaryDto(
            hostName = e.hostName,
            firstObservedAt = e.firstObservedAt,
            lastAttemptAt = e.lastAttemptAt,
            lastSuccessAt = e.lastSuccessAt,
            lastFailureAt = e.lastFailureAt,
            lastTimeoutAt = e.lastTimeoutAt,
            successCount = e.successCount,
            failureCount = e.failureCount,
            timeoutCount = e.timeoutCount,
            consecutiveFailures = e.consecutiveFailures,
            lastSuccessProtocol = e.lastSuccessProtocol,
            lastSuccessNetwork = e.lastSuccessNetwork,
            lastFailureReason = e.lastFailureReason,
            wifiSuccessCount = e.wifiSuccessCount,
            wifiFailureCount = e.wifiFailureCount,
            cellularSuccessCount = e.cellularSuccessCount,
            cellularFailureCount = e.cellularFailureCount,
            unknownNetworkSuccessCount = e.unknownNetworkSuccessCount,
            unknownNetworkFailureCount = e.unknownNetworkFailureCount,
            qualityRejectionCount = e.qualityRejectionCount,
            lastRefreshSeenAt = e.lastRefreshSeenAt,
            firstListedAt = e.firstListedAt,
            wifiConsecutiveFailures = e.wifiConsecutiveFailures,
            cellularConsecutiveFailures = e.cellularConsecutiveFailures,
            unknownConsecutiveFailures = e.unknownConsecutiveFailures,
            missedRefreshCount = e.missedRefreshCount,
            wifiLastFailureAt = e.wifiLastFailureAt,
            cellularLastFailureAt = e.cellularLastFailureAt,
            unknownLastFailureAt = e.unknownLastFailureAt,
        )
    }
}

data class BackupProtocolSummaryDto(
    @SerializedName("hostName") val hostName: String = "",
    @SerializedName("protocol") val protocol: String = "",
    @SerializedName("successCount") val successCount: Int = 0,
    @SerializedName("failureCount") val failureCount: Int = 0,
    @SerializedName("timeoutCount") val timeoutCount: Int = 0,
    @SerializedName("lastSuccessAt") val lastSuccessAt: Long? = null,
    @SerializedName("lastFailureAt") val lastFailureAt: Long? = null,
    @SerializedName("lastOutcome") val lastOutcome: String? = null,
) {
    fun toEntity(): ServerProtocolSummary? {
        val h = hostName.trim()
        val p = protocol.trim()
        if (h.isEmpty() || p.isEmpty()) return null
        return ServerProtocolSummary(
            hostName = h,
            protocol = p,
            successCount = successCount,
            failureCount = failureCount,
            timeoutCount = timeoutCount,
            lastSuccessAt = lastSuccessAt,
            lastFailureAt = lastFailureAt,
            lastOutcome = lastOutcome,
        )
    }

    companion object {
        fun from(e: ServerProtocolSummary): BackupProtocolSummaryDto = BackupProtocolSummaryDto(
            hostName = e.hostName,
            protocol = e.protocol,
            successCount = e.successCount,
            failureCount = e.failureCount,
            timeoutCount = e.timeoutCount,
            lastSuccessAt = e.lastSuccessAt,
            lastFailureAt = e.lastFailureAt,
            lastOutcome = e.lastOutcome,
        )
    }
}

data class BackupHistoryEventDto(
    @SerializedName("hostName") val hostName: String = "",
    @SerializedName("ip") val ip: String? = null,
    @SerializedName("eventType") val eventType: String = "",
    @SerializedName("outcome") val outcome: String = "",
    @SerializedName("networkType") val networkType: String = "",
    @SerializedName("protocol") val protocol: String? = null,
    @SerializedName("attemptToken") val attemptToken: String? = null,
    @SerializedName("durationMs") val durationMs: Long? = null,
    @SerializedName("failureReason") val failureReason: String? = null,
    @SerializedName("qualityResult") val qualityResult: String? = null,
    @SerializedName("inboundBytes") val inboundBytes: Long = 0L,
    @SerializedName("outboundBytes") val outboundBytes: Long = 0L,
    @SerializedName("trafficSessionQualified") val trafficSessionQualified: Boolean = false,
    @SerializedName("wifiSsid") val wifiSsid: String? = null,
    @SerializedName("createdAt") val createdAt: Long = 0L,
) {
    fun toEntity(): ServerHistoryEvent? {
        val h = hostName.trim()
        if (h.isEmpty() || eventType.isBlank() || outcome.isBlank() || networkType.isBlank()) return null
        return ServerHistoryEvent(
            id = 0L,
            hostName = h,
            ip = ip,
            eventType = eventType,
            outcome = outcome,
            networkType = networkType,
            protocol = protocol,
            attemptToken = attemptToken,
            durationMs = durationMs,
            failureReason = failureReason,
            qualityResult = qualityResult,
            inboundBytes = inboundBytes,
            outboundBytes = outboundBytes,
            trafficSessionQualified = trafficSessionQualified,
            wifiSsid = wifiSsid,
            createdAt = createdAt,
        )
    }

    companion object {
        fun from(e: ServerHistoryEvent): BackupHistoryEventDto = BackupHistoryEventDto(
            hostName = e.hostName,
            ip = e.ip,
            eventType = e.eventType,
            outcome = e.outcome,
            networkType = e.networkType,
            protocol = e.protocol,
            attemptToken = e.attemptToken,
            durationMs = e.durationMs,
            failureReason = e.failureReason,
            qualityResult = e.qualityResult,
            inboundBytes = e.inboundBytes,
            outboundBytes = e.outboundBytes,
            trafficSessionQualified = e.trafficSessionQualified,
            wifiSsid = e.wifiSsid,
            createdAt = e.createdAt,
        )
    }
}

data class BackupPerformanceSummaryDto(
    @SerializedName("hostName") val hostName: String = "",
    @SerializedName("protocol") val protocol: String = "",
    @SerializedName("networkType") val networkType: String = "",
    @SerializedName("trafficSessionCount") val trafficSessionCount: Int = 0,
    @SerializedName("totalInboundBytes") val totalInboundBytes: Long = 0L,
    @SerializedName("totalOutboundBytes") val totalOutboundBytes: Long = 0L,
    @SerializedName("totalTrafficBytes") val totalTrafficBytes: Long = 0L,
    @SerializedName("measuredDurationMs") val measuredDurationMs: Long = 0L,
    @SerializedName("averageTrafficBps") val averageTrafficBps: Long = 0L,
    @SerializedName("peakTrafficBps") val peakTrafficBps: Long = 0L,
    @SerializedName("lastTrafficAt") val lastTrafficAt: Long? = null,
) {
    fun toEntity(): ServerPerformanceSummary? {
        val h = hostName.trim()
        val p = protocol.trim()
        val n = networkType.trim()
        if (h.isEmpty() || p.isEmpty() || n.isEmpty()) return null
        return ServerPerformanceSummary(
            hostName = h,
            protocol = p,
            networkType = n,
            trafficSessionCount = trafficSessionCount,
            totalInboundBytes = totalInboundBytes,
            totalOutboundBytes = totalOutboundBytes,
            totalTrafficBytes = totalTrafficBytes,
            measuredDurationMs = measuredDurationMs,
            averageTrafficBps = averageTrafficBps,
            peakTrafficBps = peakTrafficBps,
            lastTrafficAt = lastTrafficAt,
        )
    }

    companion object {
        fun from(e: ServerPerformanceSummary): BackupPerformanceSummaryDto = BackupPerformanceSummaryDto(
            hostName = e.hostName,
            protocol = e.protocol,
            networkType = e.networkType,
            trafficSessionCount = e.trafficSessionCount,
            totalInboundBytes = e.totalInboundBytes,
            totalOutboundBytes = e.totalOutboundBytes,
            totalTrafficBytes = e.totalTrafficBytes,
            measuredDurationMs = e.measuredDurationMs,
            averageTrafficBps = e.averageTrafficBps,
            peakTrafficBps = e.peakTrafficBps,
            lastTrafficAt = e.lastTrafficAt,
        )
    }
}

data class BackupWifiSsidSummaryDto(
    @SerializedName("hostName") val hostName: String = "",
    @SerializedName("wifiSsid") val wifiSsid: String = "",
    @SerializedName("lastQualifiedSuccessAt") val lastQualifiedSuccessAt: Long? = null,
    @SerializedName("lastServerFailureAt") val lastServerFailureAt: Long? = null,
    @SerializedName("lastObservedAt") val lastObservedAt: Long = 0L,
) {
    fun toEntity(): ServerHistoryWifiSsidSummary? {
        val h = hostName.trim()
        val s = wifiSsid.trim()
        if (h.isEmpty() || s.isEmpty()) return null
        return ServerHistoryWifiSsidSummary(
            hostName = h,
            wifiSsid = s,
            lastQualifiedSuccessAt = lastQualifiedSuccessAt,
            lastServerFailureAt = lastServerFailureAt,
            lastObservedAt = lastObservedAt,
        )
    }

    companion object {
        fun from(e: ServerHistoryWifiSsidSummary): BackupWifiSsidSummaryDto = BackupWifiSsidSummaryDto(
            hostName = e.hostName,
            wifiSsid = e.wifiSsid,
            lastQualifiedSuccessAt = e.lastQualifiedSuccessAt,
            lastServerFailureAt = e.lastServerFailureAt,
            lastObservedAt = e.lastObservedAt,
        )
    }
}

/**
 * Pure-JVM codec for encoding and validating [AppBackupPayload].
 */
object AppBackupCodec {
    private val gson = Gson()

    /** Ephemeral SSTP session keys that must not be restored as "connected". */
    internal val EPHEMERAL_DEFAULT_PREF_KEYS: Set<String> = setOf(
        "ROOT_STATE",
        "HOME_CONNECTED_IP",
        "HOME_CONNECTOR",
        "HOME_STATUS",
        "RECONNECTION_LIFE",
    )

    fun encode(payload: AppBackupPayload): String = gson.toJson(payload)

    fun decode(json: String): BackupDecodeResult {
        if (json.isBlank()) {
            return BackupDecodeResult.Invalid(BackupDecodeResult.Reason.EMPTY_OR_CORRUPT, "Empty file")
        }
        val root = try {
            JsonParser.parseString(json)
        } catch (e: JsonParseException) {
            return BackupDecodeResult.Invalid(BackupDecodeResult.Reason.INVALID_JSON, e.message.orEmpty())
        } catch (e: RuntimeException) {
            return BackupDecodeResult.Invalid(BackupDecodeResult.Reason.INVALID_JSON, e.message.orEmpty())
        }
        if (root == null || !root.isJsonObject) {
            return BackupDecodeResult.Invalid(BackupDecodeResult.Reason.INVALID_JSON, "Root is not a JSON object")
        }
        val obj = root.asJsonObject
        val formatEl = obj.get("format")
        if (formatEl == null || !formatEl.isJsonPrimitive || formatEl.asString != AppBackupFormat.FORMAT_ID) {
            return BackupDecodeResult.Invalid(
                BackupDecodeResult.Reason.WRONG_FORMAT,
                "Unexpected backup format identifier",
            )
        }
        val schemaEl = obj.get("schemaVersion")
        val schema = if (schemaEl != null && schemaEl.isJsonPrimitive && schemaEl.asJsonPrimitive.isNumber) {
            runCatching { schemaEl.asInt }.getOrNull()
        } else {
            null
        }
        if (schema != AppBackupFormat.SCHEMA_VERSION) {
            return BackupDecodeResult.Invalid(
                BackupDecodeResult.Reason.UNSUPPORTED_SCHEMA,
                "Unsupported schemaVersion: $schema",
            )
        }

        val payload = try {
            gson.fromJson(obj, AppBackupPayload::class.java)
        } catch (e: JsonParseException) {
            return BackupDecodeResult.Invalid(BackupDecodeResult.Reason.EMPTY_OR_CORRUPT, e.message.orEmpty())
        } catch (e: RuntimeException) {
            return BackupDecodeResult.Invalid(BackupDecodeResult.Reason.EMPTY_OR_CORRUPT, e.message.orEmpty())
        } ?: return BackupDecodeResult.Invalid(BackupDecodeResult.Reason.EMPTY_OR_CORRUPT, "Decoded payload is null")

        return BackupDecodeResult.Valid(payload = payload, summary = payload.toSummary())
    }

    fun filterDefaultPrefsForRestore(entries: Map<String, BackupPrefEntry>): Map<String, BackupPrefEntry> =
        entries.filterKeys { it !in EPHEMERAL_DEFAULT_PREF_KEYS }
}
