package vn.unlimit.vpngate.repository

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * T-NEW-78..80 — source-shape regression for v1.0.49 (§1.6.42)
 * EMERGENCY-LADDER-WIRING.
 *
 * ## Why a source-shape test and not a behavioural one
 *
 * The defect lives in `VpnServerRepository.refreshLocked`, which needs a fully
 * wired repository (a real `App.instance`, `GlobalVpnTracker`, bound/unbound
 * `HttpFetcher`s, the Room DAOs) and, on the emergency rung, a real network
 * fetch through `EmergencySourceFetcher`. This module's unit tests run on a
 * plain JVM (no Robolectric, no instrumentation): `GlobalVpnTracker` cannot
 * initialise here, and `emergencyRecords(fetcher)` performs an HTTP GET, so neither
 * `refreshLocked` nor the emergency fetch can be driven end-to-end in this
 * harness. The contract is therefore pinned textually — the same approach
 * `SelfExclusionRemovedTest` and `AutoModeControllerTest` already use.
 *
 * ## What is actually being protected
 *
 * Emergency sources are bootstrap-only. They may populate an empty local
 * server list on first launch, after the user removes every server, or after
 * app data is cleared. They must not be queried as a routine fallback when
 * the local list already contains VPN Gate or enabled manual servers. The
 * shared fetch seam enforces this for both repository and updater callers.
 *
 * The earlier "PHYSICAL -> TUNNEL -> EMERGENCY on every network failure"
 * interpretation is explicitly retired by the product owner.
 *
 *  1. `hasEmergencySources()` was a stub returning `false` (v1.0.45), so the
 *     ladder logged `skip=EMERGENCY (none configured)` on every refresh even
 *     when the v1.0.46 seeded default emergency source existed. It now
 *     consults the `emergency_source_config` DAO.
 *  2. Even when configured, the rung was never attempted by `refreshLocked`:
 *     on primary failure it returned the last-known-good snapshot (non-null),
 *     which intercepted the fallthrough, so `ServerListUpdater`'s
 *     updater-level fallback could issue a second, unbound request after the
 *     repository had already attempted the rung. The updater-level hook is now
 *     intentionally absent; the repository performs one route-bound attempt.
 *  3. The fetch is the existing v1.0.21 path (`EmergencySourceFetcher` +
 *     `EmergencyCsvParser`), reused — never duplicated.
 *
 * These tests pin exactly that triad of properties.
 */
class EmergencyLadderWiringTest {

    // ---------------------------------------------------------------- paths

    private fun read(relativePath: String): String {
        for (candidate in listOf(
            relativePath,
            "app/$relativePath",
            "../$relativePath",
            "../../$relativePath",
            "../../../$relativePath",
        )) {
            val file = File(candidate)
            if (file.isFile) return file.readText(Charsets.UTF_8)
        }
        error("source file not found: $relativePath (cwd=${File(".").absolutePath})")
    }

    private fun repository(): String =
        read("src/main/java/vn/unlimit/vpngate/repository/VpnServerRepository.kt")

    private fun updates(): String =
        read("src/main/java/vn/unlimit/vpngate/repository/ServerListUpdates.kt")

    // ------------------------------------------------------- T-NEW-78

    /**
     * T-NEW-78 — emergency bootstrap is gated by an empty local list as well as
     * by at least one enabled emergency source. The local-list check includes
     * enabled manual servers and fails closed if the state cannot be read.
     */
    @Test
    fun `T-NEW-78 no configured source keeps the EMERGENCY skip and skips the fetch`() {
        val repo = repository()

        assertTrue(
            "the bootstrap-ineligible skip must remain in the ladder",
            repo.contains("skip=EMERGENCY (bootstrap not eligible or no source configured)"),
        )

        assertTrue(
            "the EMERGENCY branch must be gated by hasEmergencySources()",
            repo.contains("if (hasEmergencySources())"),
        )

        assertTrue(
            "when sources ARE configured the rung must attempt the fetch",
            repo.contains("ServerListUpdates.emergencyRecords(selectedFetcher)"),
        )

        assertTrue(
            "the emergency decision must consult the configured-source DAO",
            repo.contains("emergencySourceConfigDao") && repo.contains("listAll()"),
        )
        assertTrue(
            "the repository must use the shared empty-list policy",
            repo.contains("EmergencyBootstrapPolicy.shouldFetch") &&
                repo.contains("app.vpnGateItemDao.count()"),
        )
        assertTrue(
            "enabled legacy manual servers must be included in the shared policy",
            repo.contains("app.manualServerDao.listEnabled()") &&
                repo.contains("EmergencyBootstrapPolicy.shouldFetch"),
        )
        assertTrue(
            "imported manual servers must also suppress emergency bootstrap",
            repo.contains("app.manualImportStore?.items()?.size") &&
                repo.contains("EmergencyBootstrapPolicy.shouldFetch"),
        )
    }

    // ------------------------------------------------------- T-NEW-79

    /**
     * T-NEW-79 — with a configured source the ladder no longer unconditionally
     * skips: the EMERGENCY branch now reaches the v1.0.21 fetch path, and the
     * seam `emergencyRecords(fetcher)` is exposed by `ServerListUpdates`.
     */
    @Test
    fun `T-NEW-79 a configured source wires the EMERGENCY rung to the v1_0_21 fetch path`() {
        val repo = repository()
        val updates = updates()

        assertTrue(
            "the ladder must call the emergency fetch seam",
            repo.contains("ServerListUpdates.emergencyRecords(selectedFetcher)"),
        )

        assertTrue(
            "the rung must report that it attempted the emergency path",
            repo.contains("[ladder] path=emergency source="),
        )

        assertTrue(
            "ServerListUpdates must expose the records-returning seam",
            updates.contains("fun emergencyRecords(fetcher: HttpFetcher)"),
        )

        assertTrue(
            "the seam must be module-visible so the ladder can call it without duplication",
            updates.contains("internal suspend fun emergencyRecords(fetcher: HttpFetcher)"),
        )
    }

    // ------------------------------------------------------- T-NEW-80

    /**
     * T-NEW-80 — the EMERGENCY rung, when attempted, folds its records into the
     * SAME `collected` pipeline as PHYSICAL/TUNNEL, so the data still passes
     * through `DatasetIntegrity` on write (no privileged path), and the fetch
     * logic is the shared v1.0.21 path (not a second copy).
     */
    @Test
    fun `T-NEW-80 emergency records flow through the integrity-gated pipeline and are not duplicated`() {
        val repo = repository()
        val updates = updates()

        assertTrue(
            "the emergency records must be added to the shared collected list",
            repo.contains("records.addAll(emergency)"),
        )

        assertTrue(
            "the shared collected list is what merge/validate/score consume next",
            repo.contains("VpnServerMerger.mergeRecords(records)"),
        )

        // No duplication: the v1.0.21 fetch logic (EmergencySourceFetcher
        // instantiation) appears exactly once in ServerListUpdates — inside
        // emergencyRecords(fetcher) must inject the selected route-bound transport.
        val fetcherCalls = updates.split("EmergencySourceFetcher(fetcher)").size - 1
        assertEquals(
            "EmergencySourceFetcher must use the selected route-bound HttpFetcher",
            fetcherCalls,
            1,
        )

        assertTrue(
            "emergency fetch must receive the exact fetcher selected for this refresh",
            repo.contains("emergencyFetcherFor(primary, physicalFetcher, boundFetcher)") &&
                repo.contains("internal fun emergencyFetcherFor(") &&
                repo.contains("CollectorPath.PHYSICAL -> physicalFetcher") &&
                repo.contains("CollectorPath.TUNNEL, CollectorPath.FOREIGN_VPN -> boundFetcher") &&
                repo.contains("emergencyFetcher?.let { selectedFetcher ->"),
        )
        assertTrue(
            "a missing VPN-bound fetcher must not fall back to an unbound emergency client",
            repo.contains("a missing VPN-bound fetcher never degrades to an unbound request"),
        )
        assertTrue(
            "the updater-level emergency callback must not issue a second unbound request",
            !updates.contains("emergencyFetch = {") && !updates.contains("private suspend fun emergencyDataset()"),
        )
    }
    // ------------------------------------------------------- T-NEW-81

    /**
     * T-NEW-81 — the first collector refresh awaits the serialized default
     * source seed before it reads the enabled-source table. This pins the
     * startup ordering that previously allowed a first-launch race.
     */
    @Test
    fun `T-NEW-81 emergency source seeding completes before the first DAO check`() {
        val app = read("src/main/java/vn/unlimit/vpngate/App.kt")
        val repo = repository()
        val check = repo.substringAfter("private suspend fun hasEmergencySources()")
        assertTrue("App must expose an awaited seed operation", app.contains("suspend fun ensureEmergencyDefaultSeeded()"))
        assertTrue("startup and first refresh must share a mutex", app.contains("emergencySeedMutex.lock()"))
        assertTrue("the repository must await seeding", check.contains("app.ensureEmergencyDefaultSeeded()"))
        assertTrue(
            "the DAO must only be queried after seeding",
            check.indexOf("app.ensureEmergencyDefaultSeeded()") < check.indexOf("listAll()"),
        )
    }

    // ------------------------------------------------------- T-NEW-82

    /**
     * T-NEW-82 — pin the shared fetch boundary too. The legacy
     * ServerListUpdater emergency hook must not bypass the bootstrap policy
     * enforced by VpnServerRepository's ladder.
     */
    @Test
    fun `T-NEW-82 shared emergency fetch refuses a populated local list`() {
        val updates = updates()
        val emergency = updates.substringAfter("internal suspend fun emergencyRecords(fetcher: HttpFetcher)")

        assertTrue("the shared fetch seam must inspect persisted VPN Gate rows",
            emergency.contains("app.vpnGateItemDao.count()"))
        assertTrue("the shared fetch seam must inspect enabled legacy manual rows",
            emergency.contains("app.manualServerDao.listEnabled()"))
        assertTrue("the shared fetch seam must inspect imported manual rows",
            emergency.contains("app.manualImportStore?.items()?.size"))
        assertTrue("a populated list must return before source URLs are read",
            emergency.indexOf("EmergencyBootstrapPolicy.shouldFetch") in
                0 until emergency.indexOf("app.emergencySourceConfigDao.listAll()"))
        assertTrue("an existing local list must be explicitly skipped",
            emergency.contains("Emergency bootstrap skipped: local server list is not empty"))
        assertTrue("cancellation must propagate through the shared fetch seam",
            emergency.contains("catch (e: CancellationException)") && emergency.contains("throw e"))
        val repoSource = repository()
        assertTrue("cancellation must propagate through the repository eligibility check",
            repoSource.contains("catch (error: CancellationException)") &&
                repoSource.contains("throw error"))
    }

}
