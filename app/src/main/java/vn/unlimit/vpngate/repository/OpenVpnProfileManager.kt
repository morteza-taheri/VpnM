package vn.unlimit.vpngate.repository

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import vn.unlimit.vpngate.db.VPNGateItemDao
import vn.unlimit.vpngate.models.VPNGateConnection
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.coroutineContext

/** Runtime-only status for one server's profile operation. */
enum class OpenVpnProfileStatus {
    IDLE,
    DOWNLOADING,
    DOWNLOADED,
    FAILED,
    UNAVAILABLE,
}

data class OpenVpnProfileRowState(
    val status: OpenVpnProfileStatus = OpenVpnProfileStatus.IDLE,
    val message: String? = null,
)

data class OpenVpnProfileBatchProgress(
    val running: Boolean = false,
    val cancelled: Boolean = false,
    val completed: Int = 0,
    val total: Int = 0,
    val downloaded: Int = 0,
    val failed: Int = 0,
    val unavailable: Int = 0,
    val currentServer: String? = null,
) {
    val percent: Float
        get() = if (total <= 0) 0f else completed.toFloat() / total
}

/**
 * One coordinator for row-level and batch profile operations.
 *
 * Every operation enters the same per-host mutex and rechecks Room after
 * acquiring it. A row tap and a batch sweep therefore cannot download or
 * overwrite the same profile concurrently. Batch work is deliberately
 * sequential; successful profiles are committed immediately and survive
 * cancellation or a later server failure.
 */
class OpenVpnProfileManager(
    private val scope: CoroutineScope,
    private val dao: VPNGateItemDao,
    private val repositoryFactory: () -> VpnServerRepository = { VpnServerRepository() },
) {
    private val hostLocks = ConcurrentHashMap<String, Mutex>()
    private val mutableRows = MutableStateFlow<Map<String, OpenVpnProfileRowState>>(emptyMap())
    val rows: StateFlow<Map<String, OpenVpnProfileRowState>> = mutableRows.asStateFlow()

    private val mutableBatch = MutableStateFlow(OpenVpnProfileBatchProgress())
    val batch: StateFlow<OpenVpnProfileBatchProgress> = mutableBatch.asStateFlow()

    private var batchJob: Job? = null

    fun downloadOne(connection: VPNGateConnection) {
        val key = keyOf(connection) ?: return
        if (mutableRows.value[key]?.status == OpenVpnProfileStatus.DOWNLOADING) return
        scope.launch {
            perform(connection, forceRefresh = false)
        }
    }

    @Synchronized
    fun updateAll(connections: List<VPNGateConnection>) {
        if (batchJob?.isActive == true) return
        val candidates = connections
            .filter { (it.tcpPort > 0 || it.udpPort > 0) && !it.hostName.isNullOrBlank() }
            .distinctBy { keyOf(it) }
        batchJob = scope.launch {
            mutableBatch.value = OpenVpnProfileBatchProgress(
                running = true,
                total = candidates.size,
            )
            try {
                for (connection in candidates) {
                    coroutineContext.ensureActive()
                    mutableBatch.value = mutableBatch.value.copy(
                        currentServer = connection.hostName,
                    )
                    when (perform(connection, forceRefresh = true)) {
                        OpenVpnProfileStatus.DOWNLOADED -> mutableBatch.value =
                            mutableBatch.value.copy(
                                completed = mutableBatch.value.completed + 1,
                                downloaded = mutableBatch.value.downloaded + 1,
                            )
                        OpenVpnProfileStatus.UNAVAILABLE -> mutableBatch.value =
                            mutableBatch.value.copy(
                                completed = mutableBatch.value.completed + 1,
                                unavailable = mutableBatch.value.unavailable + 1,
                            )
                        else -> mutableBatch.value = mutableBatch.value.copy(
                            completed = mutableBatch.value.completed + 1,
                            failed = mutableBatch.value.failed + 1,
                        )
                    }
                }
                mutableBatch.value = mutableBatch.value.copy(running = false, currentServer = null)
            } catch (cancelled: CancellationException) {
                mutableBatch.value = mutableBatch.value.copy(
                    running = false,
                    cancelled = true,
                    currentServer = null,
                )
                throw cancelled
            }
        }
    }

    @Synchronized
    fun cancelBatch() {
        batchJob?.cancel()
    }

    private suspend fun perform(
        connection: VPNGateConnection,
        forceRefresh: Boolean,
    ): OpenVpnProfileStatus {
        val key = keyOf(connection) ?: return OpenVpnProfileStatus.UNAVAILABLE
        val lock = hostLocks.getOrPut(key) { Mutex() }
        return lock.withLock {
            try {
                mutableRows.value = mutableRows.value + (key to OpenVpnProfileRowState(
                    status = OpenVpnProfileStatus.DOWNLOADING,
                ))
                val hostName = connection.hostName?.trim().orEmpty()
                val stored = withContext(Dispatchers.IO) {
                    dao.getByHostName(hostName)
                }
                if (stored == null) {
                    mutableRows.value = mutableRows.value + (key to OpenVpnProfileRowState(
                        status = OpenVpnProfileStatus.UNAVAILABLE,
                        message = "Server is not stored in the VPN Gate server table",
                    ))
                    return@withLock OpenVpnProfileStatus.UNAVAILABLE
                }
                if (!forceRefresh && !stored?.openVpnConfigData.isNullOrBlank()) {
                    connection.openVpnConfigData = stored?.openVpnConfigData
                    mutableRows.value = mutableRows.value + (key to OpenVpnProfileRowState(
                        status = OpenVpnProfileStatus.DOWNLOADED,
                    ))
                    return@withLock OpenVpnProfileStatus.DOWNLOADED
                }
                if (!connection.canDownloadOpenVpnConfig) {
                    mutableRows.value = mutableRows.value + (key to OpenVpnProfileRowState(
                        status = OpenVpnProfileStatus.UNAVAILABLE,
                    ))
                    return@withLock OpenVpnProfileStatus.UNAVAILABLE
                }
                val useUdp = connection.tcpPort <= 0 && connection.udpPort > 0
                val profile = repositoryFactory().fetchOpenVpnProfile(connection, useUdp)
                    ?.takeIf { it.isNotBlank() }
                if (profile == null) {
                    mutableRows.value = mutableRows.value + (key to OpenVpnProfileRowState(
                        status = OpenVpnProfileStatus.FAILED,
                    ))
                    return@withLock OpenVpnProfileStatus.FAILED
                }
                val rowsUpdated = withContext(Dispatchers.IO) {
                    dao.updateOpenVpnConfig(hostName, profile)
                }
                if (rowsUpdated <= 0) {
                    mutableRows.value = mutableRows.value + (key to OpenVpnProfileRowState(
                        status = OpenVpnProfileStatus.FAILED,
                        message = "Profile downloaded but server row was not found in storage",
                    ))
                    return@withLock OpenVpnProfileStatus.FAILED
                }
                connection.openVpnConfigData = profile
                mutableRows.value = mutableRows.value + (key to OpenVpnProfileRowState(
                    status = OpenVpnProfileStatus.DOWNLOADED,
                ))
                OpenVpnProfileStatus.DOWNLOADED
            } catch (cancelled: CancellationException) {
                mutableRows.value = mutableRows.value - key
                throw cancelled
            } catch (error: Exception) {
                mutableRows.value = mutableRows.value + (key to OpenVpnProfileRowState(
                    status = OpenVpnProfileStatus.FAILED,
                    message = error.message,
                ))
                OpenVpnProfileStatus.FAILED
            }
        }
    }

    private fun keyOf(connection: VPNGateConnection): String? =
        connection.hostName?.trim()?.takeIf { it.isNotEmpty() }?.lowercase()

    companion object {
        fun canDownloadOnDemand(connection: VPNGateConnection): Boolean =
            connection.openVpnConfigData.isNullOrBlank() &&
                connection.canDownloadOpenVpnConfig &&
                (connection.tcpPort > 0 || connection.udpPort > 0)
    }
}
