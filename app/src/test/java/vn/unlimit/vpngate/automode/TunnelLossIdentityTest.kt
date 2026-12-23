package vn.unlimit.vpngate.automode

import de.blinkt.openvpn.core.ConnectionStatus
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import vn.unlimit.softether.SoftEtherVpnService

/**
 * BLOCK v1.0.81 (review finding #4) — a tunnel loss must be reported by the
 * stack that is actually carrying the session, and by no other.
 *
 * The defect this pins down: [TunnelStateWatcher] forwarded every stack's
 * terminal event to `onTunnelLost` with no identity check. Terminal events
 * arrive late by nature (a teardown of the previous attempt finishes after the
 * next tunnel is already up), so a stale SoftEther `STATE_DISCONNECTED` could
 * tear down a freshly connected OpenVPN or SSTP session. That is one of the
 * mechanisms behind "connects, then immediately disconnects".
 */
class TunnelLossIdentityTest {

    private var losses = 0
    private var lossHandlerLease = 0L
    private var activeAttemptId = 0L

    /**
     * NOTE: `TunnelStateWatcher.detach()` must NOT be used here.
     *
     * It calls `SoftEtherVpnService.removeStateListener(...)`, which forces that
     * service class to initialise; its initialiser builds a `Handler` on the
     * main looper and throws in a plain JVM test. `beginAttempt`/`endAttempt`
     * touch only the watcher's own fields, which is all this test needs.
     */
    @Before
    fun setUp() {
        losses = 0
        lossHandlerLease = TunnelStateWatcher.installTunnelLossHandler { _ -> { losses++ } }
    }

    @After
    fun tearDown() {
        if (activeAttemptId != 0L) {
            TunnelStateWatcher.endAttempt(activeAttemptId)
            activeAttemptId = 0L
        }
        if (lossHandlerLease != 0L) {
            TunnelStateWatcher.clearTunnelLossHandler(lossHandlerLease)
            lossHandlerLease = 0L
        }
        losses = 0
    }

    private fun arm(protocol: AutoModeProtocol) {
        activeAttemptId = TunnelStateWatcher.beginAttempt(protocol = protocol, onUp = { })
    }

    @Test
    fun `watcher lifecycle and callback locks follow a deadlock-safe order`() {
        val source = sourceOf("src/main/java/vn/unlimit/vpngate/automode/TunnelStateWatcher.kt")

        for (signature in listOf(
            "fun beginAttempt(",
            "fun endAttempt(expectedAttemptId: Long): Boolean",
            "override fun onSoftEtherStateChanged(state: String, assignedIp: String)",
            "override fun updateState(",
            "fun rewindTeardownSequenceForTests()",
            "fun armTeardown(expectedAttemptId: Int, onResult: (TeardownCompletion) -> Unit): Long",
            "fun disarmTeardown(token: Long)",
            "private fun deliver(result: TeardownCompletion)",
            "override fun onSoftEtherNativeBusy(sessionId: Int, owner: String)",
        )) {
            val index = source.indexOf(signature)
            assertTrue("missing watcher API: $signature", index >= 0)
            val prefix = source.substring(maxOf(0, index - 40), index)
            assertTrue(
                "$signature must be synchronized with attach/detach and lease updates",
                prefix.contains("@Synchronized"),
            )
        }
        assertFalse(
            "lease clearing must not acquire the watcher monitor: stop holds transitionLock while callbacks hold this monitor",
            Regex("@Synchronized\\s+fun clearTunnelLossHandler\\(").containsMatchIn(source),
        )
        assertTrue(
            "lease clearing must delegate to the registry's independently synchronized clear",
            source.contains("""fun clearTunnelLossHandler(lease: Long): Boolean =
        lossHandlerRegistry.clear(lease)"""),
        )
        assertTrue(
            "SSTP preference callbacks must share the attempt lifecycle monitor",
            source.contains("synchronized(this@TunnelStateWatcher)"),
        )
        assertTrue(
            "listener registration must use a lifecycle monitor, not the watcher callback monitor",
            source.contains("private val lifecycleLock = Any()") &&
                source.contains("synchronized(lifecycleLock)"),
        )
        assertFalse(
            "attach/detach must not hold the watcher callback monitor while calling VpnStatus",
            Regex("@Synchronized\\s+fun (attach|detach)\\(").containsMatchIn(source),
        )
        assertEquals(
            "attempt callback publication must be serialized with callback delivery",
            2,
            Regex("@Synchronized set\\(value\\)").findAll(source).count(),
        )
        assertTrue(
            "teardown waiter arm/disarm/delivery must be atomic with one another",
            listOf(
                "fun rewindTeardownSequenceForTests()",
                "fun armTeardown(expectedAttemptId: Int, onResult: (TeardownCompletion) -> Unit): Long",
                "fun disarmTeardown(token: Long)",
                "private fun deliver(result: TeardownCompletion)",
                "override fun onSoftEtherNativeBusy(sessionId: Int, owner: String)",
            ).all { signature ->
                val index = source.indexOf(signature)
                index >= 0 && source.substring(maxOf(0, index - 40), index).contains("@Synchronized")
            },
        )
    }

    private fun sourceOf(relativePath: String): String {
        for (path in listOf(relativePath, "../$relativePath", "app/$relativePath")) {
            val file = java.io.File(path)
            if (file.isFile) return file.readText(Charsets.UTF_8)
        }
        error("source file not found: $relativePath (cwd=${java.io.File(".").absolutePath})")
    }

    @Test
    fun `a stale loss-handler lease cannot clear its replacement`() {
        val registry = TunnelLossHandlerRegistry()
        val calls = mutableListOf<String>()
        val firstHandler: () -> Unit = { calls += "first" }
        val replacementHandler: () -> Unit = { calls += "replacement" }

        val firstLease = registry.install { firstHandler }
        val replacementLease = registry.install { replacementHandler }

        assertFalse("stale owner must not clear the replacement", registry.clear(firstLease))
        assertTrue("replacement handler must remain installed", registry.currentHandler() === replacementHandler)
        registry.currentHandler()?.invoke()
        assertEquals(listOf("replacement"), calls)

        assertTrue("current owner can clear its own lease", registry.clear(replacementLease))
        assertEquals(null, registry.currentHandler())
    }

    @Test
    fun `a late SoftEther disconnect does not tear down an OpenVPN session`() {
        arm(AutoModeProtocol.OPENVPN_TCP)
        // OpenVPN reports CONNECTED: it is now the stack carrying the session.
        val openVpnIdentity = vn.unlimit.routing.SessionEventIdentity("openvpn", "openvpn-loss-test", 1L)
        TunnelStateWatcher.updateState(
            "CONNECTED", "", 0, ConnectionStatus.LEVEL_CONNECTED, null, openVpnIdentity,
        )

        // A SoftEther teardown from the PREVIOUS attempt finishes late.
        TunnelStateWatcher.onSoftEtherSessionStateChanged(
            SoftEtherVpnService.STATE_DISCONNECTED, "",
            vn.unlimit.routing.SessionEventIdentity("softether", "old-softether-owner", 2L),
        )

        assertEquals(
            "a foreign stack's terminal event must not report a loss",
            0,
            losses,
        )
    }

    @Test
    fun `the connected stack still reports its own loss`() {
        arm(AutoModeProtocol.OPENVPN_TCP)
        val identity = vn.unlimit.routing.SessionEventIdentity("openvpn", "openvpn-own-loss", 3L)
        TunnelStateWatcher.updateState(
            "CONNECTED", "", 0, ConnectionStatus.LEVEL_CONNECTED, null, identity,
        )

        TunnelStateWatcher.updateState(
            "DISCONNECTED", "", 0, ConnectionStatus.LEVEL_NOTCONNECTED, null, identity,
        )

        assertEquals("the owning stack's terminal event must report a loss", 1, losses)
    }

    @Test
    fun `a loss is reported at most once per session`() {
        arm(AutoModeProtocol.SOFTETHER_TCP)
        val identity = vn.unlimit.routing.SessionEventIdentity("softether", "softether-loss-test", 4L)
        TunnelStateWatcher.onSoftEtherSessionStateChanged(
            SoftEtherVpnService.STATE_CONNECTED, "10.0.0.2", identity,
        )

        // The service publishes both DISCONNECTED and (on error paths) ERROR.
        TunnelStateWatcher.onSoftEtherSessionStateChanged(
            SoftEtherVpnService.STATE_DISCONNECTED, "", identity,
        )
        TunnelStateWatcher.onSoftEtherSessionStateChanged(
            SoftEtherVpnService.STATE_ERROR, "", identity,
        )

        assertEquals("a duplicated terminal event must not double-report", 1, losses)
    }

    @Test
    fun `an unconnected watcher never reports a loss`() {
        // No attempt armed, no CONNECTED seen: a stray terminal event from any
        // stack must be ignored rather than treated as "our tunnel died".
        TunnelStateWatcher.onSoftEtherStateChanged(SoftEtherVpnService.STATE_DISCONNECTED, "")
        TunnelStateWatcher.updateState(
            "DISCONNECTED", "", 0, ConnectionStatus.LEVEL_NOTCONNECTED, null,
        )

        assertEquals(0, losses)
    }

    @Test
    fun `the silence window absorbs a single timed-out probe`() {
        // BLOCK v1.0.81 (review finding #1). The worst legitimate gap caused by
        // ONE probe that times out is
        //   probeTimeout(3s) + retry(2s) + probeTimeout(3s) = 8s
        // and by one that times out on the slow path
        //   interval(8s) + probeTimeout(3s) + retry(2s) + probeTimeout(3s) = 16s.
        // The watchdog must not fire on that.
        val wd = TunnelLivenessWatchdog()
        wd.onProvenAlive(0L)

        var firedAt: Long? = null
        var t = 0L
        while (t <= 40_000L) {
            t += 1_000L
            if (wd.onSample(t)) {
                firedAt = t
                break
            }
        }

        assertTrue("the watchdog must eventually fire", firedAt != null)
        assertTrue(
            "must not fire on a 16 s probe gap, fired at ${firedAt}ms",
            firedAt!! >= 30_000L,
        )
        assertEquals(
            // The first unhealthy sample lands exactly ON the 30 s boundary
            // (silentFor >= timeout), so the threshold adds threshold-1 further
            // samples: 30 s + 2 s = 32 s.
            "the window plus hysteresis is 30 s + 2 samples",
            32_000L,
            firedAt,
        )
    }

    @Test
    fun `the documented invariant still holds`() {
        assertTrue(
            "interval + timeout must fit inside the silence window",
            TunnelLivenessProbe.DEFAULT_INTERVAL_MS +
                TunnelLivenessProbe.DEFAULT_PROBE_TIMEOUT_MS <
                TunnelLivenessWatchdog.DEFAULT_SILENCE_TIMEOUT_MS,
        )
        assertTrue(
            "a failed probe's worst gap must also fit",
            TunnelLivenessProbe.DEFAULT_INTERVAL_MS +
                TunnelLivenessProbe.DEFAULT_PROBE_TIMEOUT_MS +
                TunnelLivenessProbe.PROBE_RETRY_MS +
                TunnelLivenessProbe.DEFAULT_PROBE_TIMEOUT_MS <
                TunnelLivenessWatchdog.DEFAULT_SILENCE_TIMEOUT_MS,
        )
    }

    @Test
    fun `the probe offers more than one target`() {
        assertTrue(
            "one filtered endpoint must not be able to condemn every tunnel",
            TunnelLivenessProbe.DEFAULT_TARGETS.size >= 2,
        )
        assertFalse(
            "targets must be distinct",
            TunnelLivenessProbe.DEFAULT_TARGETS.size !=
                TunnelLivenessProbe.DEFAULT_TARGETS.toSet().size,
        )
    }
}
