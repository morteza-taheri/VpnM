package vn.unlimit.vpngate.automode

import org.junit.Assert.assertEquals
import org.junit.Test
import vn.unlimit.softether.TeardownCompletion

class AutoModeDisconnectScopeTest {

    @Test
    fun softEtherAttemptsCanOnlyStopSoftEther() {
        assertEquals(
            setOf(AutoModeDisconnectTarget.SOFTETHER),
            disconnectTargetsFor(AutoModeProtocol.SOFTETHER_TCP),
        )
        assertEquals(
            setOf(AutoModeDisconnectTarget.SOFTETHER),
            disconnectTargetsFor(AutoModeProtocol.SOFTETHER_UDP),
        )
    }

    @Test
    fun openVpnAttemptsCanOnlyStopOpenVpn() {
        assertEquals(
            setOf(AutoModeDisconnectTarget.OPENVPN),
            disconnectTargetsFor(AutoModeProtocol.OPENVPN_TCP),
        )
        assertEquals(
            setOf(AutoModeDisconnectTarget.OPENVPN),
            disconnectTargetsFor(AutoModeProtocol.OPENVPN_UDP),
        )
    }

    @Test
    fun sstpAttemptsCanOnlyStopSstp() {
        assertEquals(
            setOf(AutoModeDisconnectTarget.SSTP),
            disconnectTargetsFor(AutoModeProtocol.MS_SSTP),
        )
    }

    @Test
    fun unknownOrNonAutomatableProtocolFailsClosed() {
        assertEquals(emptySet<AutoModeDisconnectTarget>(), disconnectTargetsFor(null))
        assertEquals(
            emptySet<AutoModeDisconnectTarget>(),
            disconnectTargetsFor(AutoModeProtocol.L2TP_IPSEC),
        )
    }

    @Test
    fun adapterDispatchesOnlyTargetsSelectedByTheAttemptProtocol() {
        val sourceFile = java.io.File(
            "src/main/java/vn/unlimit/vpngate/automode/AndroidConnectionAdapter.kt",
        )
        assertEquals("adapter source must be readable from the app module test CWD", true, sourceFile.exists())
        val source = sourceFile.readText()
        val dispatchStart = source.indexOf(
            "private fun dispatchDisconnectIntents(\n            snapshot: AutoModeDisconnectSnapshot",
        )
        val dispatchEnd = source.indexOf("\n        /**", dispatchStart)
        assertEquals("immutable scoped dispatch implementation must exist", true, dispatchStart >= 0)
        assertEquals("dispatch body must end at its following KDoc", true, dispatchEnd > dispatchStart)
        val dispatch = source.substring(dispatchStart, dispatchEnd)

        assertEquals(true, dispatch.contains("val targets = disconnectTargetsFor(snapshot.protocol)"))
        assertEquals(true, dispatch.contains("if (AutoModeDisconnectTarget.SOFTETHER in targets)"))
        assertEquals(true, dispatch.contains("if (AutoModeDisconnectTarget.OPENVPN in targets)"))
        assertEquals(true, dispatch.contains("if (AutoModeDisconnectTarget.SSTP in targets)"))
        assertEquals(
            "no caller may invoke the old unscoped zero-argument broadcast",
            false,
            Regex("dispatchDisconnectIntents\\(\\s*\\)").containsMatchIn(source),
        )
    }

    @Test
    fun staleTeardownCannotPublishDisconnectingOverAnotherProtocol() {
        assertEquals(
            false,
            shouldPublishDisconnectingFor(AutoModeProtocol.SOFTETHER_TCP, "OpenVPN"),
        )
        assertEquals(
            false,
            shouldPublishDisconnectingFor(AutoModeProtocol.OPENVPN_UDP, "SSTP"),
        )
        assertEquals(
            true,
            shouldPublishDisconnectingFor(AutoModeProtocol.MS_SSTP, "SSTP"),
        )
    }

    @Test
    fun explicitDisconnectStartsAdapterTeardownUndispatchedBeforeReturning() {
        val sourceFile = java.io.File(
            "src/main/java/vn/unlimit/vpngate/automode/AutoModeController.kt",
        )
        assertEquals(true, sourceFile.exists())
        val source = sourceFile.readText()
        val start = source.indexOf("fun disconnectNow()")
        val end = source.indexOf("\n    /**", start)
        assertEquals(true, start >= 0 && end > start)
        val disconnect = source.substring(start, end)
        assertEquals(
            "the old attempt identity must be captured before a new run can be scheduled",
            true,
            disconnect.contains("scope.launch(start = CoroutineStart.UNDISPATCHED) { adapter.disconnect() }"),
        )
    }

    @Test
    fun skipKeepsAttemptOwnerUntilSuspendingTeardownCanConfirmRelease() {
        val sourceFile = java.io.File(
            "src/main/java/vn/unlimit/vpngate/automode/AndroidConnectionAdapter.kt",
        )
        assertEquals(true, sourceFile.exists())
        val source = sourceFile.readText()
        // Anchor to the declaration, not a KDoc reference such as [skipCurrent()].
        val start = source.indexOf("    fun skipCurrent() {")
        val end = source.indexOf("\n    @Volatile\n    private var activeTunnelWait", start)
        assertEquals(true, start >= 0 && end > start)
        val skip = source.substring(start, end)
        assertEquals(true, skip.contains("val snapshot = synchronized(attemptIdentityLock)"))
        assertEquals(true, skip.contains("captureAutoModeDisconnectSnapshot("))
        assertEquals(true, skip.contains("dispatchDisconnectIntents(snapshot)"))
        assertEquals(
            "skip must not clear ownership before controller.disconnect() awaits teardown",
            false,
            skip.contains("currentProtocol = null"),
        )
    }
    @Test
    fun connectingStateIsPublishedOnlyAfterServiceLaunchIsAccepted() {
        val sourceFile = java.io.File(
            "src/main/java/vn/unlimit/vpngate/automode/AndroidConnectionAdapter.kt",
        )
        assertEquals(true, sourceFile.exists())
        val source = sourceFile.readText()

        val connectStart = source.indexOf("override suspend fun connect(")
        val requestStart = source.indexOf("override fun requestDisconnect()", connectStart)
        assertEquals(true, connectStart >= 0 && requestStart > connectStart)
        val connect = source.substring(connectStart, requestStart)
        assertEquals(
            "a cancelled Main-dispatch must not leave a phantom global CONNECTING state",
            false,
            connect.contains("GlobalVpnTracker.reportConnecting"),
        )

        fun assertPublishedAfter(functionName: String, nextFunction: String, launchCall: String, protocol: String) {
            val start = source.indexOf("private fun $functionName(")
            val end = source.indexOf("private fun $nextFunction(", start)
            assertEquals("function $functionName must exist", true, start >= 0)
            assertEquals("function $nextFunction must delimit $functionName", true, end > start)
            val body = source.substring(start, end)
            val launch = body.indexOf(launchCall)
            val publish = body.indexOf("GlobalVpnTracker.reportConnecting(\"$protocol\"")
            assertEquals("service launch must precede CONNECTING publication for $protocol", true, launch >= 0 && publish > launch)
        }

        assertPublishedAfter(
            "connectSoftEther", "connectOpenVpn",
            "startForegroundCompatible(intent, SoftEtherVpnService::class.java)", "SoftEther",
        )
        // OpenVPN's CPU-heavy profile parsing is prepared off Main; the
        // returned launch action is invoked by connectOpenVpn on Main.
        val openVpnPrepareStart = source.indexOf("private suspend fun prepareOpenVpnLaunch(")
        val openVpnPrepareEnd = source.indexOf("private fun connectOpenVpn(", openVpnPrepareStart)
        assertEquals(true, openVpnPrepareStart >= 0 && openVpnPrepareEnd > openVpnPrepareStart)
        val openVpnPrepare = source.substring(openVpnPrepareStart, openVpnPrepareEnd)
        val profileStore = openVpnPrepare.indexOf("ProfileManager.setTemporaryProfile(context, profile)")
        val openVpnLaunch = openVpnPrepare.indexOf("VPNLaunchHelper.startOpenVpnWithOwner(profile, context, null, true,")
        val openVpnPublish = openVpnPrepare.indexOf("GlobalVpnTracker.reportConnecting(\"OpenVPN\"")
        assertEquals(
            "OpenVPN profile storage and service launch must precede CONNECTING publication",
            true,
            profileStore >= 0 && openVpnLaunch > profileStore && openVpnPublish > openVpnLaunch,
        )
        val openVpnConnectorStart = source.indexOf("private fun connectOpenVpn(")
        val openVpnConnectorEnd = source.indexOf("private fun connectSstp(", openVpnConnectorStart)
        val openVpnConnector = source.substring(openVpnConnectorStart, openVpnConnectorEnd)
        assertEquals(true, openVpnConnector.contains("preparedLaunch.invoke()"))
        val sstpStart = source.indexOf("private fun connectSstp(")
        val sstpEnd = source.indexOf("private fun startService(", sstpStart)
        assertEquals(true, sstpStart >= 0 && sstpEnd > sstpStart)
        val sstp = source.substring(sstpStart, sstpEnd)
        val sstpLaunch = sstp.indexOf("startForegroundCompatible(intent, SstpVpnService::class.java)")
        val sstpPublish = sstp.indexOf("GlobalVpnTracker.reportConnecting(\"SSTP\"")
        assertEquals(true, sstpLaunch >= 0 && sstpPublish > sstpLaunch)
    }

    @Test
    fun externalSkipContinuationChecksCancellationAndJobOwnershipBeforePublishing() {
        val sourceFile = java.io.File(
            "src/main/java/vn/unlimit/vpngate/automode/AutoModeController.kt",
        )
        assertEquals(true, sourceFile.exists())
        val source = sourceFile.readText()
        val start = source.indexOf("private fun skipFromExternal(ip: String?, host: String?)")
        val end = source.indexOf("\n    /**", start)
        assertEquals("external skip implementation must exist", true, start >= 0 && end > start)
        val body = source.substring(start, end)

        assertEquals(
            "the coroutine must be cancellable immediately after teardown returns",
            true,
            body.contains("currentCoroutineContext().ensureActive()"),
        )
        assertEquals(
            "the continuation must be installed before it can execute",
            true,
            body.contains("scope.launch(start = CoroutineStart.LAZY)"),
        )
        assertEquals(
            "candidate resolution must reject an explicit user stop",
            true,
            body.contains("skipInFlight && !userDisconnectRequested.get()"),
        )
        assertEquals(
            "candidate resolution must verify exact Job ownership",
            true,
            body.contains("job === continuationJob"),
        )
        assertEquals(
            "the no-candidate terminal state must be published under the same ownership lock",
            true,
            body.contains("setState(AutoModeState.Error(ERROR_NO_MORE_UNTRIED))") &&
                body.contains("job = null"),
        )
    }

    @Test
    fun missingSoftEtherCompletionIsUnresolvedAndCannotAuthorizeRetry() {
        assertEquals(
            TeardownCompletion.Outcome.NATIVE_UNRESOLVED,
            teardownOutcomeOrUnresolved(null),
        )
        assertEquals(
            TeardownCompletion.Outcome.NATIVE_UNRESOLVED,
            teardownOutcomeOrUnresolved(
                TeardownCompletion.of(
                    attemptId = 1,
                    sessionId = 1,
                    outcome = TeardownCompletion.Outcome.NATIVE_UNRESOLVED,
                ),
            ),
        )
    }

    @Test
    fun newerDisconnectObservationRejectsLateCompletionFromOlderOne() {
        val epoch = TeardownObservationEpoch()
        val first = epoch.begin()
        assertEquals(true, epoch.isCurrent(first))

        val second = epoch.begin()
        assertEquals(false, epoch.isCurrent(first))
        assertEquals(true, epoch.isCurrent(second))
    }

}
