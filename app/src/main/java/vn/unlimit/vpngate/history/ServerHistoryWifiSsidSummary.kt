package vn.unlimit.vpngate.history

import androidx.room.Entity
import androidx.room.Index

/**
 * Compact SSID-specific ranking evidence. The diagnostic event log is bounded,
 * so this aggregate is the durable source for Wi-Fi-name ranking.
 */
@Entity(
    tableName = "server_history_wifi_ssid",
    primaryKeys = ["hostName", "wifiSsid"],
    indices = [Index(value = ["wifiSsid", "hostName"])],
)
data class ServerHistoryWifiSsidSummary(
    val hostName: String,
    val wifiSsid: String,
    val lastQualifiedSuccessAt: Long? = null,
    val lastServerFailureAt: Long? = null,
    val lastObservedAt: Long,
)
