package vn.unlimit.vpngate.automode

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AutoModeDisconnectSnapshotTest {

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
        assertEquals(true, connect.contains("connectSoftEther(conn"))
        assertEquals(true, connect.contains("connectOpenVpn(conn"))
        assertEquals(true, connect.contains("connectSstp(conn"))

        val requestStart = source.indexOf("override fun requestDisconnect()")
        val requestEnd = source.indexOf("private fun dispatchDisconnectIntents(", requestStart)
        val request = source.substring(requestStart, requestEnd)
        assertEquals(true, request.contains("synchronized(attemptIdentityLock)"))

        val skipStart = source.indexOf("fun skipCurrent()")
        val skipEnd = source.indexOf("private var activeTunnelWait", skipStart)
        val skip = source.substring(skipStart, skipEnd)
        assertEquals(true, skip.contains("synchronized(attemptIdentityLock)"))

        val disconnectStart = source.indexOf("override suspend fun disconnect()")
        val disconnectEnd = source.indexOf("override fun lastTeardownWasResolved()", disconnectStart)
        val disconnect = source.substring(disconnectStart, disconnectEnd)
        assertEquals(true, disconnect.contains("synchronized(attemptIdentityLock)"))
    }

}
