package vn.unlimit.vpngate.automode

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import vn.unlimit.vpngate.history.NetworkType
import vn.unlimit.vpngate.history.ServerHistoryView
import vn.unlimit.vpngate.history.ServerWifiSsidHistoryView

/**
 * F.29 §10 — the history-aware ordering.
 *
 * These tests exercise the pure comparator and the tier mapping. The
 * controller-level guarantees (history only permutes inside an equal-quality
 * window, the reachability gate still runs afterwards, protocol priority is
 * untouched) are covered by `AutoModeControllerTest`, which drives the real
 * `sortedForAutoConnect`.
 */
class AutoModeHistoryOrderingTest {

    private fun candidate(host: String): AutoModeCandidate = AutoModeCandidate(
        hostname = host,
        ip = "10.0.0.1",
        speed = 10_000_000L,
        ping = 100,
        sessions = 10,
        score = 10,
        sources = 1,
        seTcpPort = 0,
        seUdpPort = 0,
        seUdpSupported = false,
        openVpnTcpPort = 0,
        openVpnUdpPort = 0,
        l2tpSupported = false,
        sstpSupported = false,
    )

    private fun view(
        host: String,
        successes: Int = 0,
        failures: Int = 0,
        consecutive: Int = 0,
        lastSuccessAt: Long = 0L,
        wifiSuccesses: Int = 0,
        cellularSuccesses: Int = 0,
        unknownSuccesses: Int = 0,
    ) = ServerHistoryView(
        hostName = host,
        successCount = successes,
        failureCount = failures,
        consecutiveFailures = consecutive,
        lastSuccessAt = lastSuccessAt,
        wifiSuccessCount = wifiSuccesses,
        cellularSuccessCount = cellularSuccesses,
        unknownNetworkSuccessCount = unknownSuccesses,
    )

    private fun <T> List<T>.names(): List<String> = map {
        when (it) {
            is AutoModeCandidate -> it.hostname
            else -> it.toString()
        } as String
    }

    // ---------------------------------------------------------------------
    // Tier mapping (F.29 §10.2)
    // ---------------------------------------------------------------------

    @Test
    fun `no history at all is inconclusive not failing`() {
        assertEquals(HistoryTier.INCONCLUSIVE, historyTierOf(null, NetworkType.WIFI))
    }

    @Test
    fun `a success on the current network is the top tier`() {
        val v = view("a", successes = 1, wifiSuccesses = 1)
        assertEquals(HistoryTier.CURRENT_NETWORK_SUCCESS, historyTierOf(v, NetworkType.WIFI))
    }

    @Test
    fun `a success on another network is the second tier`() {
        val v = view("a", successes = 1, wifiSuccesses = 1)
        assertEquals(HistoryTier.OTHER_NETWORK_SUCCESS, historyTierOf(v, NetworkType.CELLULAR))
    }

    @Test
    fun `a later failure streak on the current network supersedes its older success`() {
        val wifiFailedAfterSuccess = view(
            "wifi",
            successes = 1,
            failures = 2,
            consecutive = 2,
            wifiSuccesses = 1,
        ).copy(wifiConsecutiveFailures = 2)
        assertEquals(HistoryTier.SERVER_FAILURES, historyTierOf(wifiFailedAfterSuccess, NetworkType.WIFI))

        val cellularFailedAfterSuccess = view(
            "cell",
            successes = 1,
            failures = 1,
            consecutive = 1,
            cellularSuccesses = 1,
        ).copy(cellularConsecutiveFailures = 1)
        assertEquals(HistoryTier.SERVER_FAILURES, historyTierOf(cellularFailedAfterSuccess, NetworkType.CELLULAR))

        // The same old Wi-Fi success remains useful as cross-network evidence
        // when the current network is cellular and no cellular failure exists.
        assertEquals(
            HistoryTier.OTHER_NETWORK_SUCCESS,
            historyTierOf(wifiFailedAfterSuccess, NetworkType.CELLULAR),
        )
    }

    @Test
    fun `current network failure streak ranks below a clean same-network success`() {
        val failed = view(
            "failed",
            successes = 1,
            failures = 2,
            consecutive = 2,
            wifiSuccesses = 1,
        ).copy(wifiConsecutiveFailures = 2)
        val healthy = view("healthy", successes = 1, wifiSuccesses = 1, lastSuccessAt = 100L)
        val history = mapOf("failed" to failed, "healthy" to healthy)
        val sorted = listOf(candidate("healthy"), candidate("failed"))
            .sortedWith(historyComparator(history, NetworkType.WIFI))
        assertEquals(listOf("healthy", "failed"), sorted.names())
    }

    @Test
    fun `consecutive failures are the bottom tier`() {
        val v = view("a", failures = 3, consecutive = 3)
        assertEquals(HistoryTier.SERVER_FAILURES, historyTierOf(v, NetworkType.WIFI))
    }

    @Test
    fun `an unknown current network can never earn the top tier`() {
        val v = view("a", successes = 5, wifiSuccesses = 5)
        // A Wi-Fi success is not evidence about a network we could not identify.
        assertEquals(HistoryTier.OTHER_NETWORK_SUCCESS, historyTierOf(v, NetworkType.UNKNOWN))
    }

    @Test
    fun `an unknown current network grants no tier zero credit at all`() {
        // F.29 §10.1: an UNKNOWN network earns no tier-0 credit — not even for
        // a server whose successes were themselves recorded as UNKNOWN. A
        // success on a network we could not identify is not evidence about the
        // network we still cannot identify.
        val unknownSuccess = view("a", successes = 2, unknownSuccesses = 2)
        assertEquals(HistoryTier.OTHER_NETWORK_SUCCESS, historyTierOf(unknownSuccess, NetworkType.UNKNOWN))

        val wifiSuccess = view("b", successes = 5, wifiSuccesses = 5)
        assertEquals(HistoryTier.OTHER_NETWORK_SUCCESS, historyTierOf(wifiSuccess, NetworkType.UNKNOWN))

        val cellularSuccess = view("c", successes = 5, cellularSuccesses = 5)
        assertEquals(HistoryTier.OTHER_NETWORK_SUCCESS, historyTierOf(cellularSuccess, NetworkType.UNKNOWN))
    }

    @Test
    fun `timeouts alone leave a server inconclusive`() {
        // A timeout never increments consecutiveFailures, so a silent endpoint
        // is not a known-bad one.
        val v = view("a", failures = 0, consecutive = 0)
        assertEquals(HistoryTier.INCONCLUSIVE, historyTierOf(v, NetworkType.WIFI))
    }

    @Test
    fun `a failure streak with a later success is not the bottom tier`() {
        val v = view("a", successes = 1, failures = 4, consecutive = 0, wifiSuccesses = 1)
        assertEquals(HistoryTier.CURRENT_NETWORK_SUCCESS, historyTierOf(v, NetworkType.WIFI))
    }

    @Test
    fun `a lifetime failure with no streak is inconclusive not failing`() {
        val v = view("a", failures = 2, consecutive = 0)
        assertEquals(HistoryTier.INCONCLUSIVE, historyTierOf(v, NetworkType.WIFI))
    }

    // ---------------------------------------------------------------------
    // Comparator ordering
    // ---------------------------------------------------------------------

    @Test
    fun `a current-network success outranks an other-network success`() {
        val history = mapOf(
            "wifi" to view("wifi", successes = 1, wifiSuccesses = 1, lastSuccessAt = 100L),
            "cell" to view("cell", successes = 1, cellularSuccesses = 1, lastSuccessAt = 200L),
        )
        val sorted = listOf(candidate("cell"), candidate("wifi"))
            .sortedWith(historyComparator(history, NetworkType.WIFI))
        assertEquals(listOf("wifi", "cell"), sorted.names())
    }

    @Test
    fun `a known-good server outranks a server with no history`() {
        val history = mapOf("known" to view("known", successes = 1, wifiSuccesses = 1, lastSuccessAt = 100L))
        val sorted = listOf(candidate("new"), candidate("known"))
            .sortedWith(historyComparator(history, NetworkType.WIFI))
        // Unknown must not be demoted below known-good, but it must not be
        // promoted above it either.
        assertEquals(listOf("known", "new"), sorted.names())
    }

    @Test
    fun `a server with no history outranks a server with a failure streak`() {
        val history = mapOf("bad" to view("bad", failures = 2, consecutive = 2))
        val sorted = listOf(candidate("bad"), candidate("new"))
            .sortedWith(historyComparator(history, NetworkType.WIFI))
        assertEquals(listOf("new", "bad"), sorted.names())
    }

    @Test
    fun `the most recent success wins inside the top tier`() {
        val history = mapOf(
            "old" to view("old", successes = 1, wifiSuccesses = 1, lastSuccessAt = 100L),
            "recent" to view("recent", successes = 1, wifiSuccesses = 1, lastSuccessAt = 900L),
        )
        val sorted = listOf(candidate("old"), candidate("recent"))
            .sortedWith(historyComparator(history, NetworkType.WIFI))
        assertEquals(listOf("recent", "old"), sorted.names())
    }

    @Test
    fun `the shorter failure streak wins inside the bottom tier`() {
        val history = mapOf(
            "worse" to view("worse", failures = 5, consecutive = 5),
            "less" to view("less", failures = 2, consecutive = 2),
        )
        val sorted = listOf(candidate("worse"), candidate("less"))
            .sortedWith(historyComparator(history, NetworkType.WIFI))
        assertEquals(listOf("less", "worse"), sorted.names())
    }

    @Test
    fun `fewer lifetime failures breaks a full tie`() {
        val history = mapOf(
            "many" to view("many", failures = 9, consecutive = 0),
            "few" to view("few", failures = 1, consecutive = 0),
        )
        val sorted = listOf(candidate("many"), candidate("few"))
            .sortedWith(historyComparator(history, NetworkType.WIFI))
        assertEquals(listOf("few", "many"), sorted.names())
    }

    @Test
    fun `a full tie keeps the incoming order`() {
        val history = mapOf(
            "a" to view("a", successes = 1, wifiSuccesses = 1, lastSuccessAt = 100L),
            "b" to view("b", successes = 1, wifiSuccesses = 1, lastSuccessAt = 100L),
        )
        val sorted = listOf(candidate("a"), candidate("b"))
            .sortedWith(historyComparator(history, NetworkType.WIFI))
        assertEquals(listOf("a", "b"), sorted.names())
    }

    @Test
    fun `same Wi-Fi SSID qualified success has first priority`() {
        val ssid = mapOf(
            "same" to ServerWifiSsidHistoryView("same", 900L, null, null),
            "other" to ServerWifiSsidHistoryView("other", null, null, 800L),
        )
        val history = mapOf(
            "same" to view("same", successes = 1, wifiSuccesses = 1, lastSuccessAt = 900L),
            "other" to view("other", successes = 1, wifiSuccesses = 1, lastSuccessAt = 800L),
        )
        val sorted = listOf(candidate("other"), candidate("same"))
            .sortedWith(historyComparator(history, NetworkType.WIFI, ssid))
        assertEquals(listOf("same", "other"), sorted.names())
    }

    @Test
    fun `aggregate Wi-Fi failure on another SSID does not condemn an unexplored SSID`() {
        val ssid = mapOf(
            // This is the exact-SSID snapshot; the failed server has no row here.
            "unrelated" to ServerWifiSsidHistoryView("unrelated", 900L, null, null),
        )
        val history = mapOf(
            "failed-elsewhere" to view(
                "failed-elsewhere",
                successes = 1,
                failures = 2,
                consecutive = 2,
                wifiSuccesses = 1,
            ).copy(wifiConsecutiveFailures = 2),
            "new" to view("new"),
        )
        val sorted = listOf(candidate("failed-elsewhere"), candidate("new"))
            .sortedWith(historyComparator(history, NetworkType.WIFI, ssid))
        // Neither server has evidence on the current SSID, so the stable
        // incoming order is retained instead of importing another SSID's failure.
        assertEquals(listOf("failed-elsewhere", "new"), sorted.names())
    }

    @Test
    fun `current Wi-Fi failure streak supersedes exact SSID success`() {
        val ssid = mapOf(
            "stale" to ServerWifiSsidHistoryView("stale", 700L, 900L, null),
            "healthy" to ServerWifiSsidHistoryView("healthy", 800L, null, null),
        )
        val history = mapOf(
            "stale" to view(
                "stale",
                successes = 1,
                failures = 1,
                consecutive = 1,
                wifiSuccesses = 1,
            ).copy(wifiConsecutiveFailures = 1),
            "healthy" to view("healthy", successes = 1, wifiSuccesses = 1, lastSuccessAt = 800L),
        )
        val sorted = listOf(candidate("stale"), candidate("healthy"))
            .sortedWith(historyComparator(history, NetworkType.WIFI, ssid))
        assertEquals(listOf("healthy", "stale"), sorted.names())
    }

    @Test
    fun `other Wi-Fi success is preferred over a new server`() {
        val ssid = mapOf("other" to ServerWifiSsidHistoryView("other", null, null, 800L))
        val history = mapOf("other" to view("other", successes = 1, wifiSuccesses = 1, lastSuccessAt = 800L))
        val sorted = listOf(candidate("new"), candidate("other"))
            .sortedWith(historyComparator(history, NetworkType.WIFI, ssid))
        assertEquals(listOf("other", "new"), sorted.names())
    }

    @Test
    fun `later attributable failure removes same SSID boost and falls back to other Wi-Fi`() {
        val ssid = mapOf(
            "stale" to ServerWifiSsidHistoryView("stale", 700L, 900L, null),
            "other" to ServerWifiSsidHistoryView("other", null, null, 800L),
        )
        val history = mapOf(
            "stale" to view("stale", successes = 1, failures = 1, consecutive = 1, wifiSuccesses = 1, lastSuccessAt = 700L),
            "other" to view("other", successes = 1, wifiSuccesses = 1, lastSuccessAt = 800L),
        )
        val sorted = listOf(candidate("stale"), candidate("other"))
            .sortedWith(historyComparator(history, NetworkType.WIFI, ssid))
        assertEquals(listOf("other", "stale"), sorted.names())
    }

    @Test
    fun `invalidated exact SSID success falls back to other Wi-Fi evidence for that server`() {
        val ssid = mapOf(
            "known" to ServerWifiSsidHistoryView("known", 700L, 900L, 850L),
            "new" to ServerWifiSsidHistoryView("new", null, null, null),
        )
        val history = mapOf(
            "known" to view("known", successes = 2, failures = 1, consecutive = 1, wifiSuccesses = 2, lastSuccessAt = 850L),
        )
        val sorted = listOf(candidate("new"), candidate("known"))
            .sortedWith(historyComparator(history, NetworkType.WIFI, ssid))
        assertEquals(listOf("known", "new"), sorted.names())
    }

    @Test
    fun `same-millisecond server failure conservatively invalidates exact SSID success`() {
        val ssid = mapOf(
            "ambiguous" to ServerWifiSsidHistoryView("ambiguous", 900L, 900L, null),
            "new" to ServerWifiSsidHistoryView("new", null, null, null),
        )
        val sorted = listOf(candidate("ambiguous"), candidate("new"))
            .sortedWith(historyComparator(emptyMap(), NetworkType.WIFI, ssid))
        assertEquals(listOf("ambiguous", "new"), sorted.names())
        assertEquals(2, wifiSsidTierOf(candidate("ambiguous"), ssid))
    }

    @Test
    fun `newer exact SSID qualified success wins within the same tier`() {
        val ssid = mapOf(
            "older" to ServerWifiSsidHistoryView("older", 700L, null, null),
            "newer" to ServerWifiSsidHistoryView("newer", 900L, null, null),
        )
        val history = mapOf(
            "older" to view("older", successes = 1, wifiSuccesses = 1, lastSuccessAt = 700L),
            "newer" to view("newer", successes = 1, wifiSuccesses = 1, lastSuccessAt = 900L),
        )
        val sorted = listOf(candidate("older"), candidate("newer"))
            .sortedWith(historyComparator(history, NetworkType.WIFI, ssid))
        assertEquals(listOf("newer", "older"), sorted.names())
    }

    @Test
    fun `Wi-Fi evidence tiers classify exact SSID, other Wi-Fi and unexplored servers`() {
        val evidence = mapOf(
            "exact" to ServerWifiSsidHistoryView("exact", 900L, null, null),
            "other" to ServerWifiSsidHistoryView("other", null, null, 800L),
            "new" to ServerWifiSsidHistoryView("new", null, null, null),
        )
        val input = listOf(candidate("new"), candidate("other"), candidate("exact"))
        val sorted = input.sortedBy { wifiSsidTierOf(it, evidence) }
        assertEquals(listOf("exact", "other", "new"), sorted.names())
    }

    @Test
    fun `invalidated exact SSID success is classified in the other-Wi-Fi tier`() {
        val evidence = mapOf(
            "stale" to ServerWifiSsidHistoryView("stale", 700L, 900L, 850L),
            "exact" to ServerWifiSsidHistoryView("exact", 800L, null, null),
            "new" to ServerWifiSsidHistoryView("new", null, null, null),
        )
        val input = listOf(candidate("new"), candidate("stale"), candidate("exact"))
        val sorted = input.sortedBy { wifiSsidTierOf(it, evidence) }
        assertEquals(listOf("exact", "stale", "new"), sorted.names())
    }

    @Test
    fun `exact Wi-Fi evidence does not change cellular ranking`() {
        val ssid = mapOf("a" to ServerWifiSsidHistoryView("a", 900L, null, null))
        val history = mapOf(
            "a" to view("a", successes = 1, wifiSuccesses = 1, lastSuccessAt = 900L),
            "b" to view("b", successes = 1, cellularSuccesses = 1, lastSuccessAt = 800L),
        )
        val sorted = listOf(candidate("b"), candidate("a"))
            .sortedWith(historyComparator(history, NetworkType.CELLULAR, ssid))
        assertEquals(listOf("b", "a"), sorted.names())
    }

    // ---------------------------------------------------------------------
    // Identity lookup
    // ---------------------------------------------------------------------

    @Test
    fun `the lookup trims the hostname the way the merger does`() {
        val history = mapOf("vpn.example.com" to view("vpn.example.com", successes = 1, wifiSuccesses = 1))
        val padded = candidate("vpn.example.com")
            .copy(hostname = "  vpn.example.com  ")
        assertEquals(history["vpn.example.com"], history.viewOf(padded))
    }

    @Test
    fun `a candidate without a hostname has no history`() {
        val history = mapOf("vpn.example.com" to view("vpn.example.com", successes = 1, wifiSuccesses = 1))
        assertEquals(null, history.viewOf(candidate("x").copy(hostname = null)))
        assertEquals(null, history.viewOf(candidate("x").copy(hostname = "   ")))
    }

    // ---------------------------------------------------------------------
    // Transitivity (the TimSort contract)
    // ---------------------------------------------------------------------

    @Test
    fun `the comparator is transitive on a real-sized list`() {
        // A non-transitive comparator makes TimSort throw
        // "Comparison method violates its general contract" on real list sizes.
        val history = mapOf(
            "t0" to view("t0", successes = 3, wifiSuccesses = 3, lastSuccessAt = 500L),
            "t1" to view("t1", successes = 1, wifiSuccesses = 1, lastSuccessAt = 900L),
            "t2" to view("t2", successes = 0, failures = 4, consecutive = 4),
            "t3" to view("t3"),
            "t4" to view("t4", successes = 2, cellularSuccesses = 2, lastSuccessAt = 300L),
            "t5" to view("t5", failures = 1, consecutive = 1),
            "t6" to view("t6", successes = 1, wifiSuccesses = 1, lastSuccessAt = 100L),
            "t7" to view("t7", successes = 0, failures = 0, consecutive = 0),
        )
        val candidates = listOf("t7", "t2", "t0", "t5", "t3", "t6", "t1", "t4").map(::candidate)
        // Must not throw.
        val sorted = candidates.sortedWith(historyComparator(history, NetworkType.WIFI))
        assertEquals(8, sorted.size)
        // Tier 0 first (wifi successes, most recent first), then tier 1.
        assertEquals(listOf("t1", "t0", "t6", "t4"), sorted.take(4).names())
    }

    @Test
    fun `the comparator is consistent with itself for equal inputs`() {
        val history = mapOf("a" to view("a", successes = 1, wifiSuccesses = 1, lastSuccessAt = 10L))
        val comparator = historyComparator(history, NetworkType.WIFI)
        assertEquals(0, comparator.compare(candidate("a"), candidate("a")))
        assertTrue(comparator.compare(candidate("a"), candidate("zzz")) < 0)
        assertTrue(comparator.compare(candidate("zzz"), candidate("a")) > 0)
    }

    // ── BLOCK v1.0.69 PART 2 (Option A): exactly-one exploration placement ──

    @Test
    fun `exploration moves exactly one eligible candidate to the second position`() {
        val list = listOf(candidate("a"), candidate("b"), candidate("c"), candidate("d"))
        val out = list.withExplorationSecond(
            startAt = 0,
            key = { it.hostname!! },
            eligible = { it.hostname == "c" || it.hostname == "d" },
        )
        // "c" is the first eligible non-first candidate and moves to index 1.
        assertEquals(listOf("a", "c", "b", "d"), out.map { it.hostname })
    }

    @Test
    fun `no eligible candidate leaves the ranked order unchanged`() {
        val list = listOf(candidate("a"), candidate("b"), candidate("c"))
        val out = list.withExplorationSecond(startAt = 0, key = { it.hostname!! }, eligible = { false })
        assertEquals(listOf("a", "b", "c"), out.map { it.hostname })
    }

    @Test
    fun `the first pick is never selected as the exploration candidate`() {
        val list = listOf(candidate("a"), candidate("b"))
        val out = list.withExplorationSecond(
            startAt = 0,
            key = { it.hostname!! },
            eligible = { it.hostname == "a" }, // only the first pick is eligible
        )
        assertEquals("the first pick must stay first", listOf("a", "b"), out.map { it.hostname })
    }

    @Test
    fun `a run starting later still places exploration second from that start`() {
        val list = listOf(candidate("a"), candidate("b"), candidate("c"), candidate("d"))
        val out = list.withExplorationSecond(
            startAt = 2, // resume-from-server: first pick is "c"
            key = { it.hostname!! },
            eligible = { it.hostname == "d" },
        )
        assertEquals(listOf("a", "b", "c", "d"), out.map { it.hostname })
        // "d" was already immediately after "c"; nothing needs to move.
    }
}
