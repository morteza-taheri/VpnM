package vn.unlimit.vpngate.automode

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AutoModeDisconnectSnapshotTest {

    @Test
    fun staleWaiterCannotPublishVerdictForReplacementWatcher() {
        assertEquals(true, armedAttemptOwnsVerdict(11L, 11L))
        assertEquals(false, armedAttemptOwnsVerdict(11L, 12L))
        assertEquals(false, armedAttemptOwnsVerdict(null, 12L))
        assertEquals(false, armedAttemptOwnsVerdict(11L, null))
    }

    @Test
    fun armedOutcomeUsesWaitLocalVerdictsNotAdapterWideMutableFlags() {
        val sourceFile = java.io.File(
            "src/main/java/vn/unlimit/vpngate/automode/AndroidConnectionAdapter.kt",
        )
        assertEquals(true, sourceFile.exists())
        val source = sourceFile.readText()
        val outcomeStart = source.indexOf("override suspend fun awaitArmedOutcome(")
        val outcomeEnd = source.indexOf("private fun logClassification(", outcomeStart)
        assertEquals(true, outcomeStart >= 0 && outcomeEnd > outcomeStart)
        val outcome = source.substring(outcomeStart, outcomeEnd)
        assertEquals(true, outcome.contains("awaitArmedTunnelResult(protocol, timeoutMs)"))
        assertEquals(true, outcome.contains("terminalFailure = waitResult.terminalFailure"))
        assertEquals(true, outcome.contains("nativeBusyRefusal = waitResult.nativeBusyRefusal"))
        assertEquals(false, outcome.contains("terminalFailure = lastArmedFailure"))
        assertEquals(false, outcome.contains("nativeBusyRefusal = lastArmedBusyRefused"))
    }

    @Test
    fun capturesProtocolAndAllOwnerTokensAsOneImmutableRequest() {
        val snapshot = captureAutoModeDisconnectSnapshot(
            protocol = AutoModeProtocol.SOFTETHER_TCP,
            softEtherOwnerToken = "softether-old",
            sstpOwnerToken = "sstp-old",
            openVpnOwnerToken = "openvpn-old",
        )

        assertEquals(
            AutoModeDisconnectSnapshot(
                protocol = AutoModeProtocol.SOFTETHER_TCP,
                softEtherOwnerToken = "softether-old",
                sstpOwnerToken = "sstp-old",
                openVpnOwnerToken = "openvpn-old",
            ),
            snapshot,
        )
    }

    @Test
    fun missingProtocolDoesNotCreateAnUnscopedDisconnect() {
        assertNull(
            captureAutoModeDisconnectSnapshot(
                protocol = null,
                softEtherOwnerToken = "softether-owner",
                sstpOwnerToken = "sstp-owner",
                openVpnOwnerToken = "openvpn-owner",
            ),
        )
    }

    @Test
    fun snapshotRemainsBoundToOriginalOwnerAfterNewAttemptIsCaptured() {
        val queued = captureAutoModeDisconnectSnapshot(
            protocol = AutoModeProtocol.OPENVPN_UDP,
            softEtherOwnerToken = null,
            sstpOwnerToken = null,
            openVpnOwnerToken = "openvpn-attempt-A",
        )!!
        val newerAttempt = captureAutoModeDisconnectSnapshot(
            protocol = AutoModeProtocol.MS_SSTP,
            softEtherOwnerToken = null,
            sstpOwnerToken = "sstp-attempt-B",
            openVpnOwnerToken = null,
        )!!

        assertEquals(AutoModeProtocol.OPENVPN_UDP, queued.protocol)
        assertEquals("openvpn-attempt-A", queued.openVpnOwnerToken)
        assertEquals(AutoModeProtocol.MS_SSTP, newerAttempt.protocol)
        assertEquals("sstp-attempt-B", newerAttempt.sstpOwnerToken)
    }

    @Test
    fun staleSoftEtherTeardownCannotClearReplacementWithSameProtocol() {
        val old = AutoModeDisconnectSnapshot(
            AutoModeProtocol.SOFTETHER_TCP, "softether-old", null, null,
        )
        assertEquals(
            false,
            disconnectSnapshotStillOwnsCurrentAttempt(
                old, AutoModeProtocol.SOFTETHER_TCP, "softether-new", null, null,
            ),
        )
        assertEquals(
            true,
            disconnectSnapshotStillOwnsCurrentAttempt(
                old, AutoModeProtocol.SOFTETHER_TCP, "softether-old", null, null,
            ),
        )
    }

    @Test
    fun staleOpenVpnAndSstpTeardownsCannotClearSameProtocolReplacements() {
        val oldOpenVpn = AutoModeDisconnectSnapshot(
            AutoModeProtocol.OPENVPN_TCP, null, null, "openvpn-old",
        )
        assertEquals(
            false,
            disconnectSnapshotStillOwnsCurrentAttempt(
                oldOpenVpn, AutoModeProtocol.OPENVPN_TCP, null, null, "openvpn-new",
            ),
        )
        val oldSstp = AutoModeDisconnectSnapshot(
            AutoModeProtocol.MS_SSTP, null, "sstp-old", null,
        )
        assertEquals(
            false,
            disconnectSnapshotStillOwnsCurrentAttempt(
                oldSstp, AutoModeProtocol.MS_SSTP, null, "sstp-new", null,
            ),
        )
    }

    @Test
    fun staleTeardownCannotClearDifferentProtocolAttempt() {
        val old = AutoModeDisconnectSnapshot(
            AutoModeProtocol.OPENVPN_UDP, null, null, "openvpn-old",
        )
        assertEquals(
            false,
            disconnectSnapshotStillOwnsCurrentAttempt(
                old, AutoModeProtocol.MS_SSTP, null, "sstp-new", null,
            ),
        )
    }

    @Test
    fun teardownHelpersNeverReadMutableOwnerTokensAsDefaultArguments() {
        val sourceFile = java.io.File(
            "src/main/java/vn/unlimit/vpngate/automode/AndroidConnectionAdapter.kt",
        )
        assertEquals(true, sourceFile.exists())
        val source = sourceFile.readText()

        val dispatchStart = source.indexOf("private fun dispatchDisconnectIntents(\n            protocol:")
        val dispatchEnd = source.indexOf(") {", dispatchStart)
        val reportStart = source.indexOf("private fun reportDisconnectingIfCurrentOwner(")
        val reportEnd = source.indexOf(") {", reportStart)
        assertEquals(true, dispatchStart >= 0 && dispatchEnd > dispatchStart)
        assertEquals(true, reportStart >= 0 && reportEnd > reportStart)

        val signatures = listOf(
            source.substring(dispatchStart, dispatchEnd),
            source.substring(reportStart, reportEnd),
        )
        for (signature in signatures) {
            assertEquals(false, signature.contains("= softEtherSessionOwnerToken"))
            assertEquals(false, signature.contains("= sstpSessionOwnerToken"))
            assertEquals(false, signature.contains("= openVpnSessionOwnerToken"))
        }
    }

    @Test
    fun adapterSerializesConnectLaunchAndDisconnectIdentitySnapshots() {
        val sourceFile = java.io.File(
            "src/main/java/vn/unlimit/vpngate/automode/AndroidConnectionAdapter.kt",
        )
        assertEquals(true, sourceFile.exists())
        val source = sourceFile.readText()

        assertEquals(true, source.contains("private val attemptIdentityLock = Any()"))
        val connectStart = source.indexOf("override suspend fun connect(candidate:")
        val connectEnd = source.indexOf("override fun requestDisconnect()", connectStart)
        assertEquals(true, connectStart >= 0 && connectEnd > connectStart)
        val connect = source.substring(connectStart, connectEnd)
        assertEquals(true, connect.contains("synchronized(attemptIdentityLock)"))
        assertEquals(true, connect.contains("currentProtocol = protocol"))
        assertEquals(true, connect.contains("connectSoftEther("))
        assertEquals(true, connect.contains("connectOpenVpn("))
        assertEquals(true, connect.contains("connectSstp("))

        val requestStart = source.indexOf("override fun requestDisconnect()")
        val requestEnd = source.indexOf("private fun dispatchDisconnectIntents(", requestStart)
        val request = source.substring(requestStart, requestEnd)
        assertEquals(true, request.contains("synchronized(attemptIdentityLock)"))
        val stopInvalidation = request.indexOf("activeControllerAttemptKey = null")
        val stopSnapshot = request.indexOf("captureAutoModeDisconnectSnapshot(")
        assertEquals(
            "global stop must invalidate preparation and capture the teardown owner atomically",
            true,
            stopInvalidation >= 0 && stopSnapshot > stopInvalidation &&
                request.contains("val captured = synchronized(attemptIdentityLock)") &&
                request.contains("hadActiveControllerAttempt to snapshot") &&
                request.contains("val hadActiveControllerAttempt = captured.first") &&
                request.contains("val snapshot = captured.second"),
        )
        assertEquals(
            "invalidation must not happen in a separate critical section before snapshot",
            false,
            request.contains("synchronized(attemptIdentityLock) { activeControllerAttemptKey = null }"),
        )

        val recoveryStart = source.indexOf("override fun requestRecoveryTeardown()")
        val recoveryEnd = source.indexOf("private val teardownDispatched", recoveryStart)
        assertEquals(true, recoveryStart >= 0 && recoveryEnd > recoveryStart)
        val recovery = source.substring(recoveryStart, recoveryEnd)
        assertEquals(
            "native recovery teardown must invalidate preparation before capturing its owner",
            true,
            recovery.contains("activeControllerAttemptKey = null") &&
                recovery.indexOf("activeControllerAttemptKey = null") < recovery.indexOf("captureAutoModeDisconnectSnapshot(") &&
                recovery.contains("synchronized(attemptIdentityLock)"),
        )

        val skipStart = source.indexOf("fun skipCurrent()")
        val skipEnd = source.indexOf("private var activeTunnelWait", skipStart)
        val skip = source.substring(skipStart, skipEnd)
        assertEquals(true, skip.contains("synchronized(attemptIdentityLock)"))

        val disconnectStart = source.indexOf("override suspend fun disconnect()")
        val disconnectEnd = source.indexOf("override fun lastTeardownWasResolved()", disconnectStart)
        val disconnect = source.substring(disconnectStart, disconnectEnd)
        assertEquals(true, disconnect.contains("synchronized(attemptIdentityLock)"))
    }

    @Test
    fun olderControllerAttemptCannotRearmAfterNewerAttemptOrStop() {
        assertEquals(true, isNewerAutoModeAttemptKey(0L, 1L))
        assertEquals(true, isNewerAutoModeAttemptKey(1L, 2L))
        assertEquals(false, isNewerAutoModeAttemptKey(2L, 1L))
        assertEquals(false, isNewerAutoModeAttemptKey(2L, 2L))
        assertEquals(false, isNewerAutoModeAttemptKey(2L, 0L))
    }

    @Test
    fun watcherArmChecksAndAdvancesHighWaterMarkBeforePublishingActiveKey() {
        val sourceFile = java.io.File(
            "src/main/java/vn/unlimit/vpngate/automode/AndroidConnectionAdapter.kt",
        )
        assertEquals(true, sourceFile.exists())
        val source = sourceFile.readText()
        val field = source.indexOf("private var highestControllerAttemptKey: Long = 0L")
        val armStart = source.indexOf("override fun armTunnelWatch(attemptKey: Long")
        val armEnd = source.indexOf("override fun armTunnelWatch(protocol:", armStart)
        assertEquals(true, field >= 0 && armStart >= 0 && armEnd > armStart)
        val arm = source.substring(armStart, armEnd)
        val guard = arm.indexOf("isNewerAutoModeAttemptKey(highestControllerAttemptKey, attemptKey)")
        val highWaterUpdate = arm.indexOf("highestControllerAttemptKey = attemptKey")
        val activeUpdate = arm.indexOf("activeControllerAttemptKey = attemptKey")
        val watcherArm = arm.indexOf("armTunnelWatch(protocol)")
        assertEquals(true, guard >= 0 && guard < highWaterUpdate)
        assertEquals(true, highWaterUpdate < activeUpdate && activeUpdate < watcherArm)
        assertEquals(true, source.indexOf("highestControllerAttemptKey = 0L", field + 1) < 0)
    }

}
