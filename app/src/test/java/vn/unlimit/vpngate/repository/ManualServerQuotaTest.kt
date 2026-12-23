package vn.unlimit.vpngate.repository

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import vn.unlimit.vpngate.data.model.VpnProtocolNames
import vn.unlimit.vpngate.data.remote.ManualServerDao
import vn.unlimit.vpngate.data.remote.ManualServerEntity
import vn.unlimit.vpngate.models.VPNGateItem

/**
 * REQ-RETENTION-001..009 (v1.0.71) — the configurable total capacity, the
 * derived manual-server quota, and the enforcement that keeps the two apart.
 *
 * Network-feed rows retain 80% of the cap, while manual-form rows and CSV
 * imports each receive an independent 10% quota (500 → 400 feed + 50 manual + 50 CSV).
 *
 * Pure JVM: an in-memory [ManualServerDao] fake and a temporary file, no
 * Android, no Room, no network.
 */
class ManualServerQuotaTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Before fun pinCapacity() { ServerListCap.resolver = { 500 } }
    @After fun releaseCapacity() { ServerListCap.resolver = null }

    @Test
    fun `quota admission fails closed when persisted count cannot be read`() = runBlocking {
        var writeCalled = false
        val admission = ManualServerAdmission(
            quota = 50,
            totalCapacity = 500,
            count = { throw IllegalStateException("database unavailable") },
        )

        val result = runCatching {
            admission.admit(
                requested = { 1 },
                write = {
                    writeCalled = true
                    "stored"
                },
            )
        }

        assertTrue("an unavailable count must surface as a failure", result.isFailure)
        assertFalse("no write may run when the authoritative count is unknown", writeCalled)
    }

    @Test
    fun `quota admission fails closed when duplicate lookup cannot be completed`() = runBlocking {
        var writeCalled = false
        val admission = ManualServerAdmission(
            quota = 50,
            totalCapacity = 500,
            count = { 0 },
        )

        val result = runCatching {
            admission.admit(
                requested = { throw IllegalStateException("duplicate lookup unavailable") },
                write = {
                    writeCalled = true
                    "stored"
                },
            )
        }

        assertTrue("an unknown new-row count must surface as a failure", result.isFailure)
        assertFalse("no write may run when duplicate lookup is unknown", writeCalled)
    }

    // ------------------------------------------------------------- fakes

    /** In-memory stand-in for the generated DAO (unique key by host+port+protocol). */
    private class FakeDao(initial: List<ManualServerEntity> = emptyList()) : ManualServerDao {
        private val rows = LinkedHashMap<Long, ManualServerEntity>()
        private var nextId = 1L

        init {
            // Not via upsert(): it is suspend, and seeding needs no suspension.
            initial.forEach { row ->
                val id = if (row.id == 0L) nextId++ else row.id
                rows[id] = row.copy(id = id)
            }
        }

        override fun observeAll(): Flow<List<ManualServerEntity>> = flowOf(rows.values.toList())

        override suspend fun listAll(): List<ManualServerEntity> = rows.values.toList()

        override suspend fun listEnabled(): List<ManualServerEntity> =
            rows.values.filter { it.enabled }

        override suspend fun findByKey(
            host: String,
            port: Int,
            protocol: String,
        ): ManualServerEntity? = rows.values.firstOrNull {
            it.host == host && it.port == port && it.protocol == protocol
        }

        override suspend fun upsert(item: ManualServerEntity): Long {
            val id = if (item.id == 0L) nextId++ else item.id
            rows[id] = item.copy(id = id)
            return id
        }

        override suspend fun deleteById(id: Long) {
            rows.remove(id)
        }

        fun count(): Int = rows.size
    }

    /** A distinct, valid IPv4 for index [i]. */
    private fun host(i: Int): String = "10.${i / 50}.${i % 250}.1"

    private fun entity(i: Int) = ManualServerEntity(
        host = host(i),
        port = 443,
        protocol = VpnProtocolNames.SSTP,
        createdAt = i.toLong(),
        updatedAt = i.toLong(),
    )

    private fun admission(dao: FakeDao, quota: Int = manualServerQuota()) =
        ManualServerAdmission(
            quota = quota,
            totalCapacity = MAX_RETAINED_SERVERS,
            count = { dao.listAll().size },
        )

    private fun store(dao: FakeDao, quota: Int = manualServerQuota()) =
        ManualServerStore(dao, admission(dao, quota))

    // ============================================================ A. defaults

    @Test
    fun `A the default capacity reserves eighty percent and gives 50 slots to each user source`() {
        assertEquals("the approved total capacity", 500, MAX_RETAINED_SERVERS)
        assertEquals("80% of 500", 400, reservedCapacity())
        assertEquals("manual-form quota", 50, manualServerQuota())
        assertEquals("CSV quota", 50, csvServerQuota())
    }

    @Test
    fun `A the quota is derived, never stored as an independent constant`() {
        // The only literal is the percentage; every count follows from it.
        assertEquals(RESERVED_CAPACITY_PERCENT, 80)
        for (total in listOf(100, 250, 500, 501, 1000)) {
            assertEquals("manual quota for $total", total / 10, manualServerQuota(total))
            assertEquals("CSV quota for $total", total / 10, csvServerQuota(total))
            assertEquals("feed reserve for $total", (total * 80 + 99) / 100, reservedCapacity(total))
        }
    }

    // ========================================================== B. below limit

    @Test
    fun `B adding the 50th manual server succeeds`() = runBlocking {
        val dao = FakeDao((0 until 49).map { entity(it) })
        val store = store(dao)

        val outcome = store.addDetailed(host(49), "443", VpnProtocolNames.SSTP, null, null)

        assertTrue("expected Stored, got $outcome", outcome is AddOutcome.Stored)
        assertFalse("a new record is not an update", (outcome as AddOutcome.Stored).updated)
        assertEquals("the quota is now exactly full", 50, dao.count())
        assertTrue("the quota is not exceeded", dao.count() <= manualServerQuota())
    }

    // ============================================================= C. at limit

    @Test
    fun `C adding a new manual server at the limit is rejected and writes nothing`() = runBlocking {
        val dao = FakeDao((0 until 50).map { entity(it) })
        val store = store(dao)

        val outcome = store.addDetailed(host(50), "443", VpnProtocolNames.SSTP, null, null)

        assertTrue("expected QuotaReached, got $outcome", outcome is AddOutcome.QuotaReached)
        val rejected = outcome as AddOutcome.QuotaReached
        assertEquals("the count the user is shown", 50, rejected.manualCount)
        assertEquals("the quota the user is shown", 50, rejected.quota)
        assertEquals("the capacity the user is shown", 500, rejected.totalCapacity)

        assertEquals("no record may be added past the quota", 50, dao.count())
        assertTrue(
            "existing records must be untouched",
            (0 until 50).all { i -> dao.listAll().any { it.host == host(i) } },
        )
        assertTrue(
            "the rejected host must not be stored",
            dao.listAll().none { it.host == host(50) },
        )
    }

    @Test
    fun `C the Boolean form reports the rejection too`() = runBlocking {
        val dao = FakeDao((0 until 50).map { entity(it) })
        val store = store(dao)

        assertFalse(
            "a full quota must not look like success",
            store.add(host(50), "443", VpnProtocolNames.SSTP, null, null),
        )
        assertEquals(50, dao.count())
    }

    // ======================================================== D. duplicate

    @Test
    fun `D a duplicate submission at the limit consumes no extra slot`() = runBlocking {
        val dao = FakeDao((0 until 50).map { entity(it) })
        val store = store(dao)

        // Same (host, port, protocol) as row 0 — an edit, not a new server.
        val outcome = store.addDetailed(host(0), "443", VpnProtocolNames.SSTP, "Home", null)

        assertTrue("a duplicate edit must still be stored, got $outcome", outcome is AddOutcome.Stored)
        assertTrue("and it must be reported as an update", (outcome as AddOutcome.Stored).updated)
        assertEquals("no extra record", 50, dao.count())
        assertEquals(
            "the edit landed on the existing row",
            "Home",
            dao.listAll().first { it.host == host(0) }.label,
        )
    }

    // ==================================================== E. dynamic capacity

    @Test
    fun `E the reserved share follows the configured capacity`() {
        val expected = mapOf(
            100 to (80 to 10),
            250 to (200 to 25),
            500 to (400 to 50),
            501 to (401 to 50),
            1000 to (800 to 100),
        )
        for ((total, pair) in expected) {
            val (reserved, manual) = pair
            assertEquals("reserved for $total", reserved, reservedCapacity(total))
            assertEquals("manual quota for $total", manual, manualServerQuota(total))
        }
    }

    @Test
    fun `E eighty-percent feed reservation rounds upward`() {
        // 123 × 80% = 98.4 → 99 reserved; each user source gets 12 slots.
        assertEquals(99, reservedCapacity(123))
        assertEquals(12, manualServerQuota(123))
        assertEquals(12, csvServerQuota(123))

        // 501 × 80% = 400.8 → 401, while each user source gets 50.
        assertEquals(401, reservedCapacity(501))
        assertEquals(50, manualServerQuota(501))
        assertEquals(50, csvServerQuota(501))

        assertEquals(1, reservedCapacity(1))
        assertEquals(8, reservedCapacity(9))
        assertEquals(0, reservedCapacity(0))
        assertEquals(0, manualServerQuota(0))
        assertEquals(0, csvServerQuota(0))
    }

    @Test
    fun `E the quota recalculates when the capacity changes`() = runBlocking {
        // A production admission reads the setting live, even after it is created.
        val liveAdmission = ManualServerAdmission(count = { 0 })
        ServerListCap.resolver = { 100 }
        assertEquals(10, liveAdmission.quota)
        ServerListCap.resolver = { 1000 }
        assertEquals(100, liveAdmission.quota)
        ServerListCap.resolver = { 500 }

        // The same persisted state, two capacities: only the derived number moves.
        val dao = FakeDao((0 until 95).map { entity(it) })
        assertTrue(
            "95 records already exceed a 100-slot capacity's 10 manual slots",
            95 > manualServerQuota(100),
        )
        val small = store(dao, quota = manualServerQuota(100))
        assertTrue(
            "a 100-slot capacity leaves only 10 manual slots",
            small.addDetailed(host(95), "443", VpnProtocolNames.SSTP, null, null)
                is AddOutcome.QuotaReached,
        )

        val large = store(dao, quota = manualServerQuota(1000))
        assertTrue(
            "a 1000-slot capacity leaves 100, so the same add fits",
            large.addDetailed(host(95), "443", VpnProtocolNames.SSTP, null, null)
                is AddOutcome.Stored,
        )
    }

    // ===================================================== F. total capacity

    private fun row(
        name: String,
        seTcpPort: Int = 0,
        seUdpSupported: Boolean = false,
        isSstpSupport: Boolean = false,
        sstpPort: Int = 0,
        isL2tpSupport: Boolean = false,
    ) = VPNGateItem(
        hostName = name,
        ip = name,
        countryLong = null,
        countryShort = null,
        logType = null,
        operator = null,
        message = null,
        openVpnConfigData = null,
        seTcpPort = seTcpPort,
        seUdpSupported = seUdpSupported,
        isSSTPSupport = isSstpSupport,
        sstpPort = sstpPort,
        isL2TPSupport = isL2tpSupport,
    )

    @Test
    fun `F the retained list never exceeds the total capacity`() {
        val manual = (0 until 250).map { row(host(it)) }
        val network = (0 until 500).map { row("net-$it.example") }
        val capped = capRetainedServers(
            rows = network + manual,
            manualHostNames = manual.mapTo(HashSet()) { it.hostName.trim() },
        )

        assertEquals("the capacity is a hard ceiling", MAX_RETAINED_SERVERS, capped.size)
        assertTrue(
            "every manual row must survive the cap",
            manual.all { m -> capped.any { it.hostName == m.hostName } },
        )
        assertEquals(
            "the leftover room goes to the collected rows",
            MAX_RETAINED_SERVERS - manual.size,
            capped.count { !it.hostName.startsWith("10.") },
        )
    }

    @Test
    fun `F manual rows cannot bypass the capacity`() {
        // More manual rows than the capacity itself: nothing is deleted (user
        // data is never pruned) but no collected row is admitted either.
        val manual = (0 until 60).map { row(host(it)) }
        val capped = capRetainedServers(
            rows = manual + (0 until 40).map { row("net-$it.example") },
            manualHostNames = manual.mapTo(HashSet()) { it.hostName.trim() },
            cap = 50,
        )

        assertEquals("all user rows kept, no collected rows added", 60, capped.size)
        assertTrue(
            "no collected row may be admitted while user rows exceed the cap",
            capped.none { it.hostName.startsWith("net-") },
        )
    }

    @Test
    fun `F collected rows are ranked by protocol breadth inside the cap`() {
        val rows = listOf(
            row("low.example", seTcpPort = 443),
            row("high.example", seTcpPort = 443, seUdpSupported = true, isL2tpSupport = true),
            row("mid.example", seTcpPort = 443, seUdpSupported = true),
        )
        val capped = capRetainedServers(rows = rows, manualHostNames = emptySet(), cap = 2)

        assertEquals(listOf("high.example", "mid.example"), capped.map { it.hostName })
    }

    // ================================================ G. already over the limit

    @Test
    fun `G data already over the quota is preserved and cannot get worse`() = runBlocking {
        // 60 persisted manual records against a 50 quota — the state a user
        // can be in after a capacity change, or from a build without the cap.
        val dao = FakeDao((0 until 60).map { entity(it) })
        val store = store(dao)

        val outcome = store.addDetailed(host(999), "443", VpnProtocolNames.SSTP, null, null)

        assertTrue("the add must be refused, got $outcome", outcome is AddOutcome.QuotaReached)
        assertEquals("nothing may be deleted", 60, dao.count())
        assertTrue(
            "the over-cap state must be reported honestly, not rounded down",
            (outcome as AddOutcome.QuotaReached).manualCount == 60,
        )
    }

    @Test
    fun `G an over-cap user can still edit and delete`() = runBlocking {
        val dao = FakeDao((0 until 60).map { entity(it) })
        val store = store(dao)

        // Editing an existing record takes no slot, so it must still work —
        // otherwise an over-cap user could not even fix their own data.
        assertTrue(
            "an edit must be allowed over the cap",
            store.addDetailed(host(0), "443", VpnProtocolNames.SSTP, "Edited", null)
                is AddOutcome.Stored,
        )
        assertEquals(60, dao.count())

        val firstId = dao.listAll().first { it.host == host(0) }.id
        store.remove(firstId)
        assertEquals("deleting is how the user recovers", 59, dao.count())
    }

    // ========================================================= H. concurrency

    @Test
    fun `H concurrent additions cannot exceed the quota`() = runBlocking {
        val quota = 10
        val dao = FakeDao()
        val store = store(dao, quota = quota)

        val outcomes = coroutineScope {
            (0 until 40).map { i ->
                async { store.addDetailed(host(i), "443", VpnProtocolNames.SSTP, null, null) }
            }.awaitAll()
        }

        val stored = outcomes.count { it is AddOutcome.Stored }
        val rejected = outcomes.count { it is AddOutcome.QuotaReached }
        assertEquals("exactly the quota may be stored", quota, stored)
        assertEquals("everything else must be refused", 40 - quota, rejected)
        assertEquals("and the persisted count must agree", quota, dao.count())
    }

    @Test
    fun `H a rejected addition leaves no partial record`() = runBlocking {
        val dao = FakeDao((0 until 50).map { entity(it) })
        val before = dao.listAll().map { it.host to it.updatedAt }.toSet()
        val store = store(dao)

        store.addDetailed(host(50), "443", VpnProtocolNames.SSTP, "Nope", "note")

        assertEquals("the table is byte-identical", before, dao.listAll().map { it.host to it.updatedAt }.toSet())
    }

    // ==================================================== import surface quota

    private fun item(name: String) = VPNGateItem(
        hostName = name,
        ip = "203.0.113.7",
        countryLong = null,
        countryShort = null,
        logType = null,
        operator = null,
        message = null,
        openVpnConfigData = null,
    )

    @Test
    fun `the CSV import surface is bounded by its independent quota`() = runBlocking {
        val file = tempFolder.newFile("imported.json")
        val store = ManualImportStore(file)
        val admission = ManualServerAdmission(
            quota = 3,
            totalCapacity = MAX_RETAINED_SERVERS,
            count = { store.items().size },
        )

        val result = store.addWithinQuota(
            listOf(item("a.example"), item("b.example"), item("c.example"),
                item("d.example"), item("e.example")),
            admission,
        )

        assertEquals("only the rows that fit are stored", 3, result.added)
        assertEquals("nothing was updated", 0, result.updated)
        assertEquals("the overflow is reported, not silently dropped", 2, result.quotaRejected)
        assertEquals(3, store.items().size)
        assertEquals(3, result.quota)
        assertEquals(MAX_RETAINED_SERVERS, result.totalCapacity)
    }

    @Test
    fun `duplicate hosts inside one batch consume one quota slot`() = runBlocking {
        val file = tempFolder.newFile("imported-with-batch-duplicates.json")
        val store = ManualImportStore(file)
        val admission = ManualServerAdmission(
            quota = 2,
            totalCapacity = MAX_RETAINED_SERVERS,
            count = { store.items().size },
        )

        val result = store.addWithinQuota(
            listOf(
                item("a.example"),
                item("a.example").copy(operator = "updated duplicate"),
                item("b.example"),
                item("c.example"),
            ),
            admission,
        )

        assertEquals("two unique hosts fit", 2, result.added)
        assertEquals("the repeated host updates the first row", 1, result.updated)
        assertEquals("only the third unique host is rejected", 1, result.quotaRejected)
        assertEquals("the persisted count is the number of unique hosts", 2, store.items().size)
        assertEquals(2, result.manualCount)
    }

    @Test
    fun `a duplicate import consumes no quota slot`() = runBlocking {
        val file = tempFolder.newFile("imported.json")
        val store = ManualImportStore(file)
        val admission = ManualServerAdmission(
            quota = 2,
            totalCapacity = MAX_RETAINED_SERVERS,
            count = { store.items().size },
        )

        store.addWithinQuota(listOf(item("a.example"), item("b.example")), admission)
        val second = store.addWithinQuota(listOf(item("a.example"), item("b.example")), admission)

        assertEquals("no new records", 0, second.added)
        assertEquals("both were updates", 2, second.updated)
        assertEquals("and neither was refused", 0, second.quotaRejected)
        assertEquals(2, store.items().size)
    }

    @Test
    fun `an import that only updates is admitted even at the quota`() = runBlocking {
        val file = tempFolder.newFile("imported.json")
        val store = ManualImportStore(file)
        val admission = ManualServerAdmission(
            quota = 2,
            totalCapacity = MAX_RETAINED_SERVERS,
            count = { store.items().size },
        )

        store.addWithinQuota(listOf(item("a.example"), item("b.example")), admission)
        // Full quota, one new row: the update applies, the new row is refused.
        val mixed = store.addWithinQuota(
            listOf(item("a.example"), item("c.example")),
            admission,
        )

        assertEquals("the new row must be refused", 0, mixed.added)
        assertEquals("the duplicate must still apply", 1, mixed.updated)
        assertEquals(1, mixed.quotaRejected)
        assertEquals("the file still holds exactly the quota", 2, store.items().size)
        assertNotNull(
            "the existing row is still there",
            store.items().firstOrNull { it.hostName == "a.example" },
        )
    }
    @Test
    fun `manual form and CSV each receive an independent ten-percent quota`() = runBlocking {
        val manualDao = FakeDao()
        val manualAdmission = ManualServerAdmission(
            quota = manualServerQuota(),
            totalCapacity = MAX_RETAINED_SERVERS,
            count = { manualDao.listAll().size },
        )
        val manualStore = ManualServerStore(manualDao, manualAdmission)
        repeat(manualServerQuota()) { index ->
            val outcome = manualStore.addDetailed(host(index), "443", VpnProtocolNames.SSTP, null, null)
            assertTrue("manual row $index should fit: $outcome", outcome is AddOutcome.Stored)
        }

        val csvStore = ManualImportStore(tempFolder.newFile("independent-csv.json"))
        val csvAdmission = ManualServerAdmission(
            quota = csvServerQuota(),
            totalCapacity = MAX_RETAINED_SERVERS,
            count = { csvStore.items().size },
        )
        val csvRows = (0 until csvServerQuota() + 5).map { item("csv-$it.example") }
        val csvResult = csvStore.addWithinQuota(csvRows, csvAdmission)

        assertEquals("manual form keeps its full independent quota", 50, manualDao.count())
        assertEquals("CSV gets its own full ten-percent quota", 50, csvResult.added)
        assertEquals("only the CSV overflow is rejected", 5, csvResult.quotaRejected)
        assertEquals(50, csvStore.items().size)
        assertEquals("both sources may use 20% combined", 100, manualDao.count() + csvStore.items().size)
    }
}
