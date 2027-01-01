package vn.unlimit.vpngate.automode

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import vn.unlimit.vpngate.data.model.VpnPortSource
import vn.unlimit.vpngate.history.NetworkTypeClassifier
import vn.unlimit.vpngate.history.NetworkType
import vn.unlimit.vpngate.history.HistoryEventType
import vn.unlimit.vpngate.history.HistoryOutcome
import vn.unlimit.vpngate.history.HistoryRecord
import vn.unlimit.vpngate.history.throughputSampleKey
import vn.unlimit.vpngate.models.VPNGateConnection
import vn.unlimit.vpngate.models.VPNGateConnectionList
import vn.unlimit.vpngate.utils.DataUtil

/**
 * App-scoped Auto Mode engine: a single [AutoModeController] instance
 * whose state survives fragment navigation. Candidate list comes from the
 * server dataset the app already stores — Auto Connect consumes it and never
 * stores it (see [defaultServers]).
 */
object AutoModeEngine {

    @Volatile
    private var controller: AutoModeController? = null

    private val _state = MutableStateFlow<AutoModeState>(AutoModeState.Disconnected)
    private val throughputScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var throughputMonitor: AutoModeThroughputMonitor? = null

    /**
     * Observable Auto Mode state that exists even before the engine is
     * created, so read-only consumers (the server list highlight) can follow
     * the run without triggering [ensure].
     */
    val stateFlow: StateFlow<AutoModeState> = _state

    fun state() = ensure().state

    fun isRunning(): Boolean = ensure().isRunning

    fun start() = ensure().start()

    fun stop() = ensure().stop()

    fun onButtonPressed() = ensure().onButtonPressed()

    fun stopAndDisconnect() {
        ensure().disconnectNow()
    }

    fun skipToNextServer() {
        ensure().skipToNextServer()
    }

    fun skipToNextProtocol() {
        ensure().skipToNextProtocol()
    }

    /**
     * Notify the active Auto Mode controller immediately when the user toggles
     * "Auto-Reconnect in Auto Mode". Does not initialize the engine if it has
     * never been created yet.
     */
    fun onAutoReconnectSettingChanged(enabled: Boolean) {
        controller?.onAutoReconnectSettingChanged(enabled)
    }

    fun ensure(dataUtil: DataUtil? = null, serversProvider: (suspend () -> List<AutoModeCandidate>)? = null): AutoModeController {
        controller?.let { return it }
        synchronized(this) {
            controller?.let { return it }
            val app = vn.unlimit.vpngate.App.instance!!
            val du = dataUtil ?: app.dataUtil!!
            val adapter = AndroidConnectionAdapter(app, du)
            TunnelStateWatcher.attach(vn.unlimit.vpngate.App.instance!!)
            AutoModeModuleLogTap.attach(vn.unlimit.vpngate.App.instance!!)
                        val created = AutoModeController(
                scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
                adapter = adapter,
                // §6 Protocol Priority Profile read from Settings at start. This
                // is the single source of truth for which protocol Auto Connect
                // tries and in what order — there is no separate "default
                // protocol" setting anymore.
                protocolPriorityProvider = { du.getAutoModeProtocolPriority(NetworkTypeClassifier.current(app.applicationContext)) },
                serverProvider = {
                    val candidates = serversProvider?.invoke() ?: defaultServers(
                        openVpnEnabled = du.getAutoModeProtocolPriority(
                            NetworkTypeClassifier.current(app.applicationContext),
                        ).any {
                            it == AutoModeProtocol.OPENVPN_TCP || it == AutoModeProtocol.OPENVPN_UDP
                        },
                    )
                    val countryFiltered = filterCandidatesByCountry(
                        candidates,
                        du.getStringSetting(DataUtil.SETTING_AUTO_MODE_COUNTRY, COUNTRY_RANDOM)
                            ?: COUNTRY_RANDOM,
                    )
                    filterCandidatesByExcludedCountries(
                        countryFiltered,
                        du.getAutoModeExcludedCountries(),
                    )
                },
                onSuccess = { candidate, protocol ->
                    du.setStringSetting(DataUtil.AUTO_LAST_SUCCESS_HOST, candidate.hostname ?: candidate.ip ?: "")
                    du.setStringSetting(DataUtil.AUTO_LAST_SUCCESS_PROTOCOL, protocol.id)
                    AutoModeRun.lastSuccess = candidate
                },
                // BLOCK v1.0.77 (REQ-ORIGIN-001): D-3's label outlives the process.
                // The controller supplies the key it already uses for the session
                // tried-set (`ip|hostname`), so the reader can verify the record
                // against the live tunnel before trusting it.
                persistOrigin = { origin, key ->
                    if (origin == null) du.clearLastConnectionOrigin()
                    else du.setLastConnectionOrigin(origin, key ?: "")
                },
                // §3 §4 §5 §14 Read the full dial timeout independently for every enabled protocol
                // v1.0.42 (§1.6.35 / F1): a PROVIDER, not a value. `ensure()` is a
                // singleton, so a frozen Long diverged from the adapter (which
                // re-reads the setting per call) the moment the user changed it.
                attemptTimeoutMsProvider = { du.getAutoModeTimeoutSeconds().toLong() * 1000 },
                // AUTOCONNECT-AUDIT D-2: a NATIVE_BUSY refusal is answered by waiting for
                // the previous native operation to release the process-wide slot. A native
                // connect can still be in flight for several multiples of the per-attempt
                // budget (each blocking read on that side is bounded by the same figure),
                // so the wait is derived from that budget rather than hard-coded, and is
                // capped so a large setting cannot make the terminal give-up unreachable.
                //
                // v1.0.33 (AUTOCONNECT-FIX-3): ...and floored, because the release latency
                // is a property of the PREVIOUS native operation's own duration, not of the
                // attempt timeout the user picked. Device data
                // (DEVICE_VERIFY_AUTOCONNECT_FIX_2_REPORT.md §7) recorded release latencies
                // of 6.0 / 6.2 / 7.5 / 13.3 / 13.7 / 17.0 / 20.9 s with the device preference
                // at T = 5 s, which squeezed the derived 25 s budget to a 4.1 s margin and on
                // one occasion terminated the run 292 ms before the release landed. A user
                // who selects a small T is choosing how long to wait for a SERVER; that
                // choice must not also shorten the budget for our own stuck operation.
                // AUTO_CONNECT_AUDIT D-2's cap still applies on top of the floor.
                nativeSlotAwaitMsProvider = {
                    (du.getAutoModeTimeoutSeconds().toLong() * 1000L * 5L)
                        .coerceAtLeast(AutoModeController.NATIVE_SLOT_AWAIT_MS)
                        .coerceAtMost(AutoModeController.NATIVE_SLOT_AWAIT_MAX_MS)
                },
// Stage 2F-F.13 (Y4): the controller selects the protocol/endpoint
                // pairs and hands them over; the probe only measures them.
                reachabilityFilter = { targets ->
                      vn.unlimit.vpngate.network.ServerReachabilityTester.filterReachableCandidates(
                          targets,
                          timeoutMs = 1200,
                      )
                  },
                // Stage 2F-F.15 (D4 + Y1-b) / Stage 2F-F.16 (Y3): the representative
                  // active RTT for diagnostics only. Reads the
                  // AUTO_CONNECT namespace by IP **and** protocol, and takes the
                  // RTT only from a definitive REACHABLE verdict — UNKNOWN and
                  // UNREACHABLE contribute nothing, so a silent UDP endpoint can
                  // never donate a number (or a guess) to the comparator.
                  // The Server List's protocol-less answer is never read here.
                  activeRttProvider = { ip, protocol ->
                      vn.unlimit.vpngate.network.ServerReachabilityTester
                          .autoConnectResult(ip, protocol)
                          ?.rttIfReachable()
                  },
                  // VpnM Phase 1.5: an empty list must not run the attempt loop.
                emptyServerListMessage = {
                    vn.unlimit.vpngate.App.instance!!
                        .getString(vn.unlimit.vpngate.R.string.update_server_list_first)
                },
                // VpnM Phase 5: active liveness. A real round trip through the
                // tunnel proves it still carries traffic, which the passive
                // stack/OS signals cannot do for a quietly dead tunnel.
                livenessProbeFactory = { probeScope ->
                    TunnelLivenessProbe(
                        scope = probeScope,
                        isScreenOffOrDeviceIdle = {
                            app.getSystemService(android.os.PowerManager::class.java)
                                ?.let { it.isDeviceIdleMode || !it.isInteractive } == true
                        },
                    )
                },
                // Global Tunnel State is the app's single source of truth, so a
                // manual connection must block Auto Connect from dialling a
                // second, competing tunnel.
                //
                // v1.0.32 (AUTOCONNECT-FIX-2, BUG-A): this used to read
                // `GlobalVpnTracker.isBusy`, which is CONNECTING||DISCONNECTING
                // only. A manual tunnel that had finished connecting (CONNECTED)
                // therefore did not count as busy, so the v1.0.31 D-4 guard in
                // AutoModeController never fired for it and the run dialled a
                // competing tunnel that destroyed the user's manual session
                // (device evidence: DEVICE_VERIFY_AUTOCONNECT_FIX_REPORT.md §5).
                // `isActiveOrBusy` adds CONNECTED.
                isTunnelBusy = { vn.unlimit.vpngate.state.GlobalVpnTracker.isActiveOrBusy },
                // BLOCK v1.0.80: OQ-7 asks a narrower question than isTunnelBusy —
                // "is a connect/teardown IN FLIGHT", not "is a tunnel up". A
                // CONNECTED tracker must not block an Auto-Reconnect: after a
                // watchdog-declared loss it still reports our own dead tunnel, and
                // blocking there is exactly the "never retries" report.
                // BLOCK v1.0.80: the liveness watchdog gets a grace window that
                // scales with the connection count, because opening up to 32
                // additional sockets starves the data plane (device: 32 conns ->
                // 100 % packet loss and a watchdog teardown 31 s after connect).
                // Formula: 10 s base + 5 s per connection.
                rampupGraceMsProvider = {
                    10_000L + du.getSoftEtherMaxConnections().toLong() * 5_000L
                },
                // Android may defer background sockets after screen-off/deep Doze even
                // while the VPN remains established. Keep passive state checks
                // active, but do not let probe silence trigger false recovery.
                isScreenOffOrDeviceIdle = {
                    app.getSystemService(android.os.PowerManager::class.java)
                        ?.let { it.isDeviceIdleMode || !it.isInteractive } == true
                },
                isConnectingToAnotherServer = { dropped ->
                    // BLOCK v1.0.80: a reconnect is only refused when a DIFFERENT
                    // server is being connected right now. The tracker reports
                    // CONNECTING/DISCONNECTING for our own tunnel as it goes down,
                    // and blocking on that is what produced "no attempt at all".
                    val state = vn.unlimit.vpngate.state.GlobalVpnTracker.vpnState.value
                    if (state.status != vn.unlimit.vpngate.state.VpnConnectionStatus.CONNECTING) {
                        false
                    } else {
                        val sameIp = dropped?.ip != null && state.serverIp == dropped.ip
                        val sameHost = dropped?.hostname != null &&
                            state.serverHost == dropped.hostname
                        // An unknown identity counts as "ours": refusing to retry
                        // because the tracker could not name its server would be
                        // the same silence in another disguise.
                        !(sameIp || sameHost || state.serverIp == null)
                    }
                },
                // R8 (§11.13.2): the Auto-Reconnect setting, read live so a
                // toggle takes effect at the next unexpected disconnect.
                autoReconnectEnabled = { du.getAutoReconnectInAutoMode() },
                // v1.0.88: the per-server reconnect budget, also read live so a
                // change in Settings applies to the next drop instead of
                // requiring a restart of Auto Mode.
                maxAttemptsPerServer = { du.getAutoMaxAttemptsPerServer() },
                // v1.0.42 (§1.6.35 / F2): read live before the run and before every
                // attempt. A device with no network at all must stop with
                // ERROR_NO_NETWORK instead of marking every server TIMED_OUT and
                // handing each one a wedge strike.
                isNetworkAvailable = { vn.unlimit.vpngate.state.GlobalVpnTracker.isAnyNetworkAvailable() },
                // F.29 §10: the durable history that may only break
                // EQUAL-QUALITY ties. Read once per run, on IO (Room's query is
                // blocking), and degraded to an empty map on any failure — a
                // history read must never be able to stop or reorder a run.
                // An empty map is also the correct answer before the first
                // migration has produced a single row.
                historyProvider = {
                    withContext(Dispatchers.IO) {
                        runCatching {
                            app.serverHistoryDao?.historyViews()?.associateBy { it.hostName.trim() }
                        }.getOrNull().orEmpty()
                    }
                },
                wifiSsidHistoryProvider = { ssid ->
                    withContext(Dispatchers.IO) {
                        runCatching {
                            app.serverHistoryDao?.wifiSsidHistoryViews(ssid)?.associateBy { it.hostName.trim() }
                        }.getOrNull().orEmpty()
                    }
                },
                networkProtocolHistoryProvider = { networkType, ssid ->
                    withContext(Dispatchers.IO) {
                        runCatching {
                            val dao = app.serverHistoryDao ?: return@runCatching emptyList()
                            val rows = if (networkType == NetworkType.WIFI && !ssid.isNullOrBlank()) {
                                val exact = dao.recentQualifiedSessionsForWifiSsid(ssid, 100)
                                if (exact.isNotEmpty()) exact else dao.recentQualifiedSessionsForNetwork(networkType.name, 100)
                            } else {
                                dao.recentQualifiedSessionsForNetwork(networkType.name, 100)
                            }
                            rows.map { row ->
                                NetworkProtocolSuccess(
                                    hostName = row.hostName,
                                    protocolId = row.protocol,
                                    lastSuccessAt = row.lastSuccessAt,
                                )
                            }
                        }.getOrDefault(emptyList())
                    }
                },
                throughputHistoryProvider = { networkType ->
                    withContext(Dispatchers.IO) {
                        runCatching {
                            app.serverHistoryDao
                                ?.performanceViews(networkType.name)
                                .orEmpty()
                                .associate { row ->
                                    throughputSampleKey(row.hostName, row.protocol) to ThroughputRankingSample(
                                        successfulTrafficSessions = row.trafficSessionCount,
                                        totalTrafficBytes = row.totalTrafficBytes,
                                        averageTrafficBps = row.averageTrafficBps,
                                        peakTrafficBps = row.peakTrafficBps,
                                    )
                                }
                        }.getOrDefault(emptyMap())
                    }
                },
                // F.29 §8/§9: the single writer every outcome is recorded
                // through. Resolved per run rather than captured at construction
                // so a controller created before App finished wiring still
                // records, and so a null sink (no App) means "no history"
                // instead of a crash inside a live connection attempt.
                historySink = vn.unlimit.vpngate.App.instance?.serverHistorySink,
                // F.29 §7: WIFI / CELLULAR / UNKNOWN only, never the VPN
                // transport. Resolved per call so a run that spans a network
                // change records the network each attempt actually used.
                networkTypeProvider = {
                    NetworkTypeClassifier.current(vn.unlimit.vpngate.App.instance)
                },
                wifiSsidProvider = {
                    vn.unlimit.vpngate.history.WifiSsidAccess.currentSsid(app.applicationContext)
                },
            )
            controller = created
            _state.value = created.state.value
            // Wire physical uplink transitions (Wi-Fi <-> Mobile Data and loss/recovery)
            // into the controller's handover & persistent retry loop.
            vn.unlimit.vpngate.state.GlobalVpnTracker.onPhysicalNetworkChanged = { available, networkType ->
                created.onPhysicalNetworkChanged(available, networkType)
            }
            // Try next server button: interrupt the in-flight attempt via
            // the adapter (fail the tunnel wait + tear down the service).
            created.setSkipSignal { adapter.skipCurrent() }
            // Mirror the Auto Mode state into the status notification.
            val appContext = vn.unlimit.vpngate.App.instance!!.applicationContext
            created.onStateChange = { state ->
                _state.value = state
                AutoModeModuleLogTap.setAutoModeActive(state is AutoModeState.Connecting)
                when (state) {
                    is AutoModeState.Connected -> {
                        val candidate = AutoModeRun.lastSuccess
                        val protocol = state.protocol
                        val identity = candidate?.hostname?.trim()?.takeIf { it.isNotEmpty() }
                            ?: candidate?.ip?.trim()?.takeIf { it.isNotEmpty() }
                        if (candidate != null && protocol != null && identity != null) {
                            val current = throughputMonitor
                            if (current?.matches(identity, protocol) != true) {
                                current?.stop()
                                // Freeze the physical network identity once for this tunnel session.
                                // Later Wi-Fi/Cellular transitions must not relabel traffic samples
                                // that belong to the already-established tunnel.
                                // Reuse the exact snapshot captured by the controller
                                // before it published Connected. A second read here could
                                // observe a Wi-Fi handover and split one tunnel's history
                                // across two physical network identities.
                                val trafficNetworkSnapshot =
                                    created.connectedSessionNetworkSnapshot()
                                        ?: TrafficNetworkSnapshot.capture(
                                            networkType = { NetworkTypeClassifier.current(appContext) },
                                            wifiSsid = {
                                                vn.unlimit.vpngate.history.WifiSsidAccess.currentSsid(appContext)
                                            },
                                        )
                                val trafficSessionToken = "traffic:$identity:${protocol.id}:${System.currentTimeMillis()}"
                                val monitor = AutoModeThroughputMonitor {
                                    trafficBps, durationMs, inboundBytes, outboundBytes, qualifiesSession ->
                                    val host = candidate.hostname?.trim()?.takeIf { it.isNotEmpty() }
                                        ?: candidate.ip?.trim().orEmpty()
                                    if (host.isNotEmpty()) {
                                        val now = System.currentTimeMillis()
                                        val network = trafficNetworkSnapshot.networkType
                                        adapter.log(
                                            "[TRAFFIC] $host ${protocol.id}: rx=$inboundBytes B, " +
                                                "tx=$outboundBytes B, rate=$trafficBps bps, " +
                                                "window=$durationMs ms, qualified=$qualifiesSession",
                                        )
                                        val sink = app.serverHistorySink
                                        if (sink != null) {
                                            throughputScope.launch {
                                                sink.record(
                                                    HistoryRecord(
                                                        hostName = host,
                                                        ip = candidate.ip,
                                                        eventType = HistoryEventType.THROUGHPUT_SAMPLE,
                                                        outcome = HistoryOutcome.NEUTRAL,
                                                        networkType = network,
                                                        protocol = protocol.id,
                                                        token = trafficSessionToken,
                                                        durationMs = durationMs,
                                                        failureReason = null,
                                                        at = now,
                                                        qualityResult = trafficBps.toString(),
                                                        inboundBytes = inboundBytes,
                                                        outboundBytes = outboundBytes,
                                                        trafficSessionQualified = qualifiesSession,
                                                        wifiSsid = trafficNetworkSnapshot.wifiSsid,
                                                    ),
                                                )
                                            }
                                        }
                                    }
                                }
                                monitor.start(identity, protocol)
                                throughputMonitor = monitor
                            }
                        } else {
                            throughputMonitor?.stop()
                            throughputMonitor = null
                        }
                    }
                    else -> {
                        throughputMonitor?.stop()
                        throughputMonitor = null
                    }
                }
                when (state) {
                    is AutoModeState.Connecting -> AutoModeNotifier.notifyConnecting(
                        appContext, state.hostname, state.attempt, state.total,
                    )
                    is AutoModeState.Connected -> {
                        // BLOCK v1.0.75 (D-3): the protocol is nullable now so a
                        // MANUAL tunnel never displays a fabricated one. A run
                        // Connected always knows its protocol; if it were ever
                        // null there is nothing honest to notify, so clear.
                        val protocolId = state.protocol?.id
                        if (protocolId == null) {
                            AutoModeNotifier.clear(appContext)
                        } else {
                            AutoModeNotifier.notifyConnected(
                                appContext, state.hostname, protocolId,
                            )
                        }
                    }
                    else -> AutoModeNotifier.clear(appContext)
                }
            }
            return created
        }
    }

    /**
     * Where Auto Connect reads its server list from.
     *
     * Injected so the acquisition path can be exercised without Room or a
     * network. A source returns whatever is safe to use *now*; it is never
     * allowed to decide what is stored — persistence belongs to
     * [vn.unlimit.vpngate.repository.ServerListUpdater] alone.
     */
    fun interface ServerDatasetSource {
        /** The dataset to use, or null/empty when there is none. */
        suspend fun dataset(): VPNGateConnectionList?
    }

    /**
     * The production source: the stored dataset, or — only when the store is
     * empty — one acquired through the ordinary acceptance boundary.
     *
     * The updater is handed in as a factory so this file stays free of Room:
     * Auto Connect never touches the database itself, it only asks for a
     * dataset. [ServerListUpdater.acquire] returns the stored rows without any
     * write when there are any, and otherwise runs the same mutex-guarded
     * update the Update button runs, so a candidate that would have been
     * rejected can neither be persisted nor be handed to a run. It also
     * re-reads the store after waiting for an update that was already running,
     * which is what makes Auto Connect unable to overwrite a dataset accepted
     * while it waited.
     */
    fun gatedSource(
        updaterFactory: () -> vn.unlimit.vpngate.repository.ServerListUpdater,
    ): ServerDatasetSource = ServerDatasetSource {
        val stored = updaterFactory().acquire()
        if (stored.isEmpty()) null else VPNGateConnectionList().fromVPNGateItems(stored)
    }

    private fun productionSource(): ServerDatasetSource {
        val app = vn.unlimit.vpngate.App.instance ?: return ServerDatasetSource { null }
        return gatedSource { vn.unlimit.vpngate.repository.ServerListUpdates.forAcquisition(app) }
    }

    /**
     * Auto Connect's candidate list.
     *
     * The stored dataset is the answer whenever there is one: no refresh, no
     * write, no judgment. An empty store is the only case that acquires
     * anything, and it does so through the acceptance boundary. This function
     * therefore never persists a dataset — it only reads what is already
     * accepted, plus whatever that same boundary accepted during acquisition.
     */
    suspend fun defaultServers(
        source: ServerDatasetSource = productionSource(),
        openVpnEnabled: Boolean = true,
    ): List<AutoModeCandidate> {
        val currentList = source.dataset() ?: return emptyList()
        val candidates = (0 until currentList.size()).mapNotNull { currentList.get(it)?.toCandidate() }
        return dedupeByIp(candidates, openVpnEnabled)
    }

    /** Distinct countries represented in the current server dataset. */
    suspend fun availableCountries(): List<Pair<String, String>> =
        defaultServers().mapNotNull { candidate ->
            val code = candidate.countryShort?.trim()?.uppercase().orEmpty()
            val name = candidate.countryLong?.trim().orEmpty()
            if (code.isBlank() || name.isBlank()) null else code to name
        }.distinctBy { it.first }.sortedBy { it.second.lowercase() }

    /** Reset persisted-history-derived and in-memory Auto Mode ranking state. */
    fun resetConnectionHistory(isTunnelActive: Boolean) {
        WedgeTracker.process.clearAll()
        controller?.resetConnectionHistoryState(isTunnelActive = isTunnelActive)
        if (!isTunnelActive && _state.value !is AutoModeState.Connecting && _state.value !is AutoModeState.Connected) {
            AutoModeRun.lastSuccess = null
        }
    }

    const val COUNTRY_RANDOM = "RANDOM"

    /** Pure country gate; input order is preserved for the existing ranking policy. */
    internal fun filterCandidatesByCountry(
        candidates: List<AutoModeCandidate>,
        selectedCountry: String?,
    ): List<AutoModeCandidate> {
        val selected = selectedCountry?.trim().orEmpty()
        if (selected.isBlank() || selected.equals(COUNTRY_RANDOM, ignoreCase = true)) return candidates
        return candidates.filter { it.countryShort?.equals(selected, ignoreCase = true) == true }
    }

    /**
     * Exclude countries from Auto Mode only. Does not modify the stored server
     * dataset, so excluded countries remain visible and manually connectable in
     * the Server List.
     */
    internal fun filterCandidatesByExcludedCountries(
        candidates: List<AutoModeCandidate>,
        excludedCountries: Set<String>,
    ): List<AutoModeCandidate> {
        if (excludedCountries.isEmpty()) return candidates
        val normalized = excludedCountries.map { it.trim().uppercase() }.filter { it.isNotEmpty() }.toSet()
        if (normalized.isEmpty()) return candidates
        return candidates.filterNot { c ->
            val code = c.countryShort?.trim()?.uppercase().orEmpty()
            code.isNotEmpty() && code in normalized
        }
    }

    /**
     * v1.0.61 (§1.6.59) PART D: **one candidate per IPv4**.
     *
     * The table is keyed by `hostName`, and the run's per-run guard keys on
     * `ip|hostname` (`AutoModeController.serverKey`), so two stored rows that share
     * an IPv4 under different host names are two identities and both would be dialled
     * in one run — the same endpoint twice, once per name. The stored dataset is not
     * changed (its identity and schema stay exactly as they are); only the candidate
     * list handed to a run is.
     *
     * Which row survives is a **total** order, so the result is deterministic and
     * does not depend on the order the rows happen to arrive in:
     *
     *  1. a usable OpenVPN profile, when OpenVPN is one of the enabled protocols —
     *     a row that cannot dial the protocol the user enabled must not shadow one
     *     that can;
     *  2. the richer verified protocol data (how many of SE/TCP, SE/UDP, SSTP, L2TP,
     *     OpenVPN the row can actually dial);
     *  3. the higher score;
     *  4. the lexicographically smaller host name.
     *
     * The survivor keeps the **position of the first row with that IP**, so the rest
     * of the list is untouched. Rows with no IP are all kept: an empty address is not
     * an identity, and dropping those would lose servers rather than de-duplicate.
     */
    internal fun dedupeByIp(
        candidates: List<AutoModeCandidate>,
        openVpnEnabled: Boolean = true,
    ): List<AutoModeCandidate> {
        val byIp = LinkedHashMap<String, AutoModeCandidate>()
        val noIp = mutableListOf<AutoModeCandidate>()
        for (c in candidates) {
            val ip = c.ip?.trim().orEmpty()
            if (ip.isEmpty()) {
                noIp += c
                continue
            }
            val kept = byIp[ip]
            byIp[ip] = if (kept == null || preferred(c, kept, openVpnEnabled)) c else kept
        }
        return byIp.values.toList() + noIp
    }

    /** True when [a] must displace [b] for the same IPv4. Total order; see [dedupeByIp]. */
    private fun preferred(a: AutoModeCandidate, b: AutoModeCandidate, openVpnEnabled: Boolean): Boolean {
        if (openVpnEnabled && a.openVpnConfigAvailable != b.openVpnConfigAvailable) {
            return a.openVpnConfigAvailable
        }
        val ra = richness(a)
        val rb = richness(b)
        if (ra != rb) return ra > rb
        if (a.score != b.score) return a.score > b.score
        return (a.hostname ?: "").compareTo(b.hostname ?: "") < 0
    }

    /** How many transports this row can actually dial. */
    private fun richness(c: AutoModeCandidate): Int {
        var n = 0
        if (c.seTcpPort > 0) n++
        if (c.seUdpPort > 0 || c.seUdpSupported) n++
        if (c.sstpSupported) n++
        if (c.l2tpSupported) n++
        if (c.openVpnConfigAvailable) n++
        return n
    }

    fun VPNGateConnection.toCandidate(): AutoModeCandidate = AutoModeCandidate(
        hostname = hostName,
        ip = ip,
        countryShort = countryShort,
        countryLong = countryLong,
        speed = speed.toLong(),
        ping = ping,
        sessions = numVpnSession,
        score = score,
        sources = 1, // connection list is post-merge; per-server source count lives in the repository
        seTcpPort = seTcpPort,
        seUdpPort = seUdpPort,
        seUdpSupported = seUdpSupported,
        openVpnTcpPort = tcpPort,
        openVpnUdpPort = udpPort,
        // v1.0.53 (§1.6.45) TASK A: carry the one fact that decides whether
        // those two ports are dialable. `openVpnConfigData` is the decoded
        // `.ovpn` profile the adapter needs; `openVpnConfigDataUdp` is derived
        // from it (`OpenVpnConfigTransform.forUdp` returns the same profile,
        // rewritten, and only null when this is null), so ONE flag covers both
        // transports. The ports themselves are still carried verbatim: this is
        // a usability gate, not a data edit.
        //
        // Auto Mode is cache-only: download identifiers are deliberately
        // ignored. Only profile bytes already stored with this server make
        // OpenVPN eligible; a download link is not a local profile.
        openVpnConfigAvailable = !openVpnConfigData.isNullOrBlank(),
        l2tpSupported = isL2TPSupport == 1,
        sstpSupported = isSSTPSupport == 1,
        // Stage 2F-F.2 (Q-6): carry SSTP's own port and provenance so Auto
        // Connect can tell a dialable SSTP server from one whose port is
        // simply unknown. sstpConnectPort is the connection's existing derived
        // value, so the EXPLICIT/DEFAULT/UNKNOWN rule is applied here once and
        // nowhere else.
        sstpPort = sstpPort,
        sstpPortSource = VpnPortSource.normalized(sstpPortSource),
        sstpConnectPort = sstpConnectPort,
        payload = this,
    )
}

/** Holder for the last successful Auto Mode server (§19). */
internal object AutoModeRun {
    @Volatile
    var lastSuccess: AutoModeCandidate? = null
}
