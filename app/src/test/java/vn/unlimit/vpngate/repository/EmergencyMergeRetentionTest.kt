package vn.unlimit.vpngate.repository

import androidx.sqlite.db.SupportSQLiteQuery
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import vn.unlimit.vpngate.db.VPNGateItemDao
import vn.unlimit.vpngate.models.VPNGateItem

/**
 * v1.0.58 (BLOCK v1.0.58 PART B, device finding V9): the EMERGENCY rung is a
 * supplement, and a supplement may never shrink the dataset or become the
 * last-known-good snapshot.
 *
 * ## What V9 reported, and what the device actually held
 *
 * With the tunnel down and PHYSICAL failing, the emergency rung accepted 170
 * records and the operator saw the dataset go 261 -> 170.
 *
 * Measured on the device (`run-as … cat databases/vpn_gate_connector`,
 * `files/collector_vpn_servers.json`):
 *
 *  - `VPNGateItem` = **261** rows, 261 distinct IPs, 103 with an OpenVPN
 *    profile — the table had **not** shrunk.
 *  - `files/collector_vpn_servers.json` = `{"count": 170, …}` — the
 *    last-known-good snapshot had been **overwritten with the emergency
 *    excerpt**, and its first row (`vpn898813861` / `1.241.242.170`) is the
 *    same server as the table's first row, i.e. the emergency file overlaps
 *    the stored dataset rather than replacing it.
 *
 * The production emergency rung marks its origin as supplementary, so the
 * single write uses `mergeFallback`, not the fresh-observation `mergeAll`
 * path. That preserves stored quality/retention metadata and never prunes
 * servers omitted by the emergency excerpt. The separate promotion bug was
 * that the emergency run then overwrote last-known-good with its 170-row
 * subset; the next cache fallback replaced the table with that subset.
 *
 * The fix at the promotion site in [ServerListUpdater.update] prevents an
 * emergency dataset from becoming last-known-good. These tests now exercise
 * the actual fallback merge semantics as well as the no-promotion invariant.
 */
class EmergencyMergeRetentionTest {

    /** Minimal in-memory `VPNGateItemDao`, mirroring the real `@Transaction` swap. */
    private class FakeDao : VPNGateItemDao {
        var rows: List<VPNGateItem> = emptyList()

        override fun deleteRussianServers(): Int = 0

        override fun getAll(): List<VPNGateItem> = rows

        override fun replaceAll(items: List<VPNGateItem>) {
            rows = VPNGateItem.dedupeForStorage(items)
        }

        override fun filterAndSort(query: SupportSQLiteQuery): List<VPNGateItem> = emptyList()
        override fun insertAll(vararg vpnGateItem: VPNGateItem) {}
        override fun deleteAll() {}
        override fun count(): Int = rows.size
        override fun countWithOpenVpnConfig(): Int =
            rows.count { !it.openVpnConfigData.isNullOrBlank() }

        override suspend fun getByHostName(hostName: String): VPNGateItem? =
            rows.firstOrNull { it.hostName == hostName }

        override suspend fun findByIpOrHost(ip: String, hostName: String): VPNGateItem? =
            rows.firstOrNull { (ip.isNotEmpty() && it.ip == ip) || (hostName.isNotEmpty() && it.hostName == hostName) }

        override suspend fun updateOpenVpnConfig(hostName: String, profile: String): Int {
            var updated = 0
            this.rows = this.rows.map { item ->
                if (item.hostName == hostName) {
                    updated++
                    item.copy(openVpnConfigData = profile)
                } else {
                    item
                }
            }
            return updated
        }
    }

    /** Room stand-in that counts the two writes this contract is about. */
    private class FakeStore(initial: List<VPNGateItem> = emptyList()) : ServerListUpdater.Store {
        var items: List<VPNGateItem> = initial
        var replaceCount = 0
        var snapshotWrites = 0
        var lastSnapshot: List<VPNGateItem> = emptyList()

        override fun currentCount(): Int = items.size

        override fun currentOpenVpnConfigCount(): Int =
            items.count { !it.openVpnConfigData.isNullOrBlank() }

        override fun currentDataset(): List<VPNGateItem> = items

        override fun replaceAll(items: List<VPNGateItem>) {
            this.items = VPNGateItem.dedupeForStorage(items)
            replaceCount++
        }

        override fun saveLastKnownGood(items: List<VPNGateItem>): Boolean {
            snapshotWrites++
            lastSnapshot = items
            return true
        }
    }

    private fun row(
        host: String,
        ip: String = "203.0.113.1",
        profile: Boolean = false,
        lastSeenAt: Long = 0L,
    ) = VPNGateItem(
        hostName = host,
        ip = ip,
        countryLong = "Japan",
        countryShort = "JP",
        logType = null,
        operator = null,
        message = null,
        openVpnConfigData = if (profile) "client\nproto tcp\nremote $ip 443\n" else null,
        lastSeenAt = lastSeenAt,
    )

    /** 261 stored rows, the device's row count when V9 was observed. */
    private fun storedDataset() = (1..261).map { row("stored-$it") }

    /**
     * 170 emergency rows, the size of the published `servers.csv`: 120 of them
     * describe servers the table already holds and 50 are new, which is the
     * shape the device showed (the emergency file is an excerpt of the same
     * feed, not a disjoint set).
     */
    private fun emergencyDataset(): List<VPNGateItem> {
        val overlapping = (1..120).map { row("stored-$it") }
        val fresh = (1..50).map { row("emergency-$it") }
        return overlapping + fresh
    }

    // ------------------------------------------------------------ the merge

    @Test
    fun `an emergency refresh never shrinks the stored dataset`() {
        val dao = FakeDao()
        dao.rows = storedDataset()
        val before = dao.rows.map { it.hostName }.toSet()

        mergeFallback(dao, emergencyDataset(), emptyList(), now = 1_000L)

        val after = dao.rows.map { it.hostName }.toSet()
        assertEquals(
            "not one of the 261 stored rows may be lost to a 170-row supplement",
            emptySet<String>(),
            before - after,
        )
        // 261 stored + the 50 servers only the emergency file knew about.
        assertEquals(311, dao.rows.size)
        assertTrue(dao.rows.size >= before.size)
    }

    @Test
    fun `overlapping emergency rows are refreshed and absent rows are retained`() {
        val dao = FakeDao()
        dao.rows = (1..261).map { row("stored-$it", lastSeenAt = 500L) }
        val firstSeen = dao.rows.associate { it.hostName to it.firstSeenAt }

        mergeFallback(dao, emergencyDataset(), emptyList(), now = 9_000L)

        val byHost = dao.rows.associateBy { it.hostName }
        // Emergency data is supplementary, not a fresh observation: both
        // retention timestamps on an existing row remain unchanged.
        assertEquals(500L, byHost.getValue("stored-1").lastSeenAt)
        assertEquals(firstSeen.getValue("stored-1"), byHost.getValue("stored-1").firstSeenAt)
        // Added: a server only the emergency file knew about.
        assertTrue(byHost.containsKey("emergency-1"))
        // Retained: a stored server the emergency excerpt does not mention.
        assertTrue(byHost.containsKey("stored-261"))
        assertEquals(500L, byHost.getValue("stored-261").lastSeenAt)
    }

    @Test
    fun `a manual row survives an emergency merge`() {
        val dao = FakeDao()
        dao.rows = storedDataset()
        val manual = row("my-server.example", ip = "198.51.100.7")

        mergeFallback(dao, emergencyDataset(), listOf(manual), now = 1_000L)

        assertTrue(
            "a user-owned row must never be pruned by a supplementary source",
            dao.rows.any { it.hostName == "my-server.example" },
        )
    }

    // ------------------------------------------------- the snapshot promotion

    @Test
    fun `an emergency dataset is stored but never promoted to last-known-good`() = runBlocking {
        // Emergency sources are bootstrap-only: this test must start with an
        // empty VPN Gate list, just like a first launch / cleared app data.
        val store = FakeStore()
        var emergencyCalls = 0
        val updater = ServerListUpdater(
            fetch = { null },
            store = store,
            emergencyFetch = {
                emergencyCalls++
                emergencyDataset()
            },
        )

        val outcome = updater.update()

        assertTrue("the emergency dataset is usable and must be stored", outcome is ServerListUpdater.Outcome.Updated)
        assertEquals(1, emergencyCalls)
        assertEquals(1, store.replaceCount)
        assertEquals(
            "the emergency excerpt must not overwrite the complete snapshot",
            0,
            store.snapshotWrites,
        )
    }

    @Test
    fun `a populated list suppresses emergency bootstrap after primary failure`() = runBlocking {
        val original = storedDataset()
        val store = FakeStore(original)
        var emergencyCalls = 0

        val outcome = ServerListUpdater(
            fetch = { null },
            store = store,
            emergencyFetch = {
                emergencyCalls++
                emergencyDataset()
            },
        ).update()

        assertTrue(outcome is ServerListUpdater.Outcome.Preserved)
        assertEquals("emergency URLs must not be requested while servers exist", 0, emergencyCalls)
        assertEquals("the existing list must remain untouched", 0, store.replaceCount)
        assertEquals(original.map { it.hostName }.toSet(), store.items.map { it.hostName }.toSet())
        assertEquals(0, store.snapshotWrites)
    }

    @Test
    fun `a normal observation still becomes the last-known-good dataset`() = runBlocking {
        val store = FakeStore(storedDataset())
        val candidate = (1..200).map { row("fresh-$it") }
        val updater = ServerListUpdater(fetch = { candidate }, store = store)

        updater.update()

        assertEquals(1, store.snapshotWrites)
        assertEquals(200, store.lastSnapshot.size)
    }

    /**
     * The V9 regression, expressed as the sequence that actually happened:
     * an emergency run, then a run that has to fall back to the snapshot.
     *
     * The snapshot is whatever the last *complete* observation wrote. Because
     * the emergency run no longer writes it, the fallback still replaces the
     * table with a complete dataset — and the 261 -> 170 shrink cannot occur.
     */
    @Test
    fun `an emergency run followed by a snapshot fallback keeps the full dataset`() = runBlocking {
        val store = FakeStore()
        // The last complete observation is retained on disk even when the
        // active table is empty (for example, after the app's list was cleared).
        store.saveLastKnownGood(storedDataset())
        store.snapshotWrites = 0
        val completeSnapshot = store.lastSnapshot

        val emergencyOutcome = ServerListUpdater(
            fetch = { null },
            store = store,
            emergencyFetch = { emergencyDataset() },
        ).update()

        assertTrue(emergencyOutcome is ServerListUpdater.Outcome.Updated)
        assertEquals("the emergency run must not touch the snapshot", 0, store.snapshotWrites)
        assertEquals(170, store.items.size)
        assertEquals(261, completeSnapshot.size)

        // Now the fallback: the fetch returns the snapshot, flagged as such.
        ServerListUpdater(
            fetch = { completeSnapshot },
            store = store,
            fetchedFromCache = { true },
        ).update()

        assertEquals(
            "a snapshot fallback must still replace — with the COMPLETE snapshot",
            261,
            store.items.size,
        )
    }

    // --------------------------------------------- the integrity gate stands

    @Test
    fun `an emergency excerpt is accepted but never promoted to last-known-good`() = runBlocking {
        // BLOCK v1.0.75 UPDATE: a profile-less emergency excerpt used to be
        // refused outright by the OpenVPN-profile rule, so the emergency rung
        // never refreshed anything. mergeAll now PRESERVES the stored profile
        // bytes (server-list update fix), so accepting it can no longer degrade
        // the dataset — the rule that still MUST hold is the V9 one: an
        // emergency dataset is never promoted to last-known-good.
        // Bootstrap on an empty list: emergency data is accepted, but it is
        // never promoted to the complete last-known-good snapshot.
        val store = FakeStore()
        var emergencyCalls = 0
        val updater = ServerListUpdater(
            fetch = { null },
            store = store,
            emergencyFetch = {
                emergencyCalls++
                (1..170).map { row("stored-$it") }
            },
        )

        val outcome = updater.update()

        assertTrue(outcome is ServerListUpdater.Outcome.Updated)
        assertEquals(1, emergencyCalls)
        assertEquals(1, store.replaceCount)
        assertEquals(
            "the emergency rung must never overwrite the last-known-good snapshot",
            0,
            store.snapshotWrites,
        )
    }

    @Test
    fun `a real cache fallback still replaces and never rewrites the snapshot`() = runBlocking {
        val store = FakeStore((1..50).map { row("old-$it") })
        val cached = (1..200).map { row("cached-$it") }

        val outcome = ServerListUpdater(
            fetch = { cached },
            store = store,
            fetchedFromCache = { true },
        ).update()

        assertTrue(outcome is ServerListUpdater.Outcome.Updated)
        assertEquals(200, store.items.size)
        assertTrue(
            "a fallback must be reported as such, so the UI does not call it a refresh",
            (outcome as ServerListUpdater.Outcome.Updated).sourcedFromCache,
        )
        assertEquals("a fallback is not news and must not be promoted", 0, store.snapshotWrites)
    }
}
