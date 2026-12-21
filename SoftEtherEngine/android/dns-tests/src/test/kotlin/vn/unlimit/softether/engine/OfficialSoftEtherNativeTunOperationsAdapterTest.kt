package vn.unlimit.softether.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OfficialSoftEtherNativeTunOperationsAdapterTest {
    private class FakeNativeApi(
        private val calls: MutableList<String>,
        var failDisconnectOnce: Boolean = false,
        var attachResult: Boolean = true,
        var disconnectResult: Boolean = true
    ) : OfficialSoftEtherNativeTunApi {
        override fun setTunFd(handle: Long, fd: Int): Boolean {
            calls += "native-attach:$handle:$fd"
            return attachResult
        }

        override fun disconnect(handle: Long): Boolean {
            calls += "native-disconnect:$handle"
            if (failDisconnectOnce) {
                failDisconnectOnce = false
                error("simulated JNI disconnect failure")
            }
            if (!disconnectResult) {
                disconnectResult = true
                return false
            }
            return true
        }
    }

    @Test
    fun coordinatorUsesBorrowedFdAndReleasesServiceTunOnlyAfterNativeJoin() {
        val calls = mutableListOf<String>()
        val adapter = OfficialSoftEtherNativeTunOperationsAdapter(
            currentTunFd = { 73 },
            nativeApi = FakeNativeApi(calls),
            releaseServiceTun = {
                calls += "service-release"
                true
            }
        )
        val coordinator = OfficialSoftEtherTunCoordinator(adapter)

        assertTrue(coordinator.onSessionStarted(21))
        assertTrue(coordinator.attachTun(73))
        assertTrue(coordinator.stop())
        assertEquals(
            listOf("native-attach:21:73", "native-disconnect:21", "service-release"),
            calls
        )
    }

    @Test
    fun acceptsNonZeroOpaqueHandleWithSignBitSet() {
        val calls = mutableListOf<String>()
        val handle = Long.MIN_VALUE + 23L
        val adapter = OfficialSoftEtherNativeTunOperationsAdapter(
            currentTunFd = { 79 },
            nativeApi = FakeNativeApi(calls),
            releaseServiceTun = { calls += "service-release"; true }
        )

        assertTrue(handle < 0L)
        assertTrue(adapter.attachTunFd(handle, 79))
        assertTrue(adapter.disconnectAndJoin(handle))
        assertEquals(
            listOf("native-attach:$handle:79", "native-disconnect:$handle"),
            calls
        )
    }

    @Test
    fun zeroHandleIsRejectedByNativeTunAdapter() {
        val calls = mutableListOf<String>()
        val adapter = OfficialSoftEtherNativeTunOperationsAdapter(
            currentTunFd = { 80 },
            nativeApi = FakeNativeApi(calls),
            releaseServiceTun = { calls += "service-release"; true }
        )

        assertFalse(adapter.attachTunFd(0L, 80))
        assertFalse(adapter.disconnectAndJoin(0L))
        assertTrue(calls.isEmpty())
    }

    @Test
    fun staleDescriptorIsRejectedBeforeCallingNativeCode() {
        val calls = mutableListOf<String>()
        val adapter = OfficialSoftEtherNativeTunOperationsAdapter(
            currentTunFd = { 74 },
            nativeApi = FakeNativeApi(calls),
            releaseServiceTun = { calls += "service-release"; true }
        )

        assertFalse(adapter.attachTunFd(handle = 22, fd = 73))
        assertTrue(calls.isEmpty())
    }

    @Test
    fun nativeAttachRejectionDisconnectsBeforeServiceTunRelease() {
        val calls = mutableListOf<String>()
        val adapter = OfficialSoftEtherNativeTunOperationsAdapter(
            currentTunFd = { 77 },
            nativeApi = FakeNativeApi(calls, attachResult = false),
            releaseServiceTun = { calls += "service-release"; true }
        )
        val coordinator = OfficialSoftEtherTunCoordinator(adapter)

        assertTrue(coordinator.onSessionStarted(25))
        assertFalse(coordinator.attachTun(77))
        assertTrue(coordinator.stop())
        assertEquals(
            listOf("native-attach:25:77", "native-disconnect:25", "service-release"),
            calls
        )
    }

    @Test
    fun nativeDisconnectFalseRetainsTunUntilConfirmedRetry() {
        val calls = mutableListOf<String>()
        val adapter = OfficialSoftEtherNativeTunOperationsAdapter(
            currentTunFd = { 78 },
            nativeApi = FakeNativeApi(calls, disconnectResult = false),
            releaseServiceTun = { calls += "service-release"; true }
        )
        val coordinator = OfficialSoftEtherTunCoordinator(adapter)

        assertTrue(coordinator.onSessionStarted(26))
        assertTrue(coordinator.attachTun(78))
        assertFalse(coordinator.stop())
        assertEquals(listOf("native-attach:26:78", "native-disconnect:26"), calls)

        assertTrue(coordinator.stop())
        assertEquals(
            listOf("native-attach:26:78", "native-disconnect:26", "native-disconnect:26", "service-release"),
            calls
        )
    }

    @Test
    fun nativeDisconnectExceptionRetainsAttachmentUntilRetrySucceeds() {
        val calls = mutableListOf<String>()
        val adapter = OfficialSoftEtherNativeTunOperationsAdapter(
            currentTunFd = { 75 },
            nativeApi = FakeNativeApi(calls, failDisconnectOnce = true),
            releaseServiceTun = {
                calls += "service-release"
                true
            }
        )
        val coordinator = OfficialSoftEtherTunCoordinator(adapter)

        assertTrue(coordinator.onSessionStarted(23))
        assertTrue(coordinator.attachTun(75))
        assertFalse(coordinator.stop())
        assertEquals(
            listOf("native-attach:23:75", "native-disconnect:23"),
            calls
        )

        assertTrue(coordinator.stop())
        assertEquals(
            listOf(
                "native-attach:23:75",
                "native-disconnect:23",
                "native-disconnect:23",
                "service-release"
            ),
            calls
        )
    }

    @Test
    fun failedNativeAttachStillDisconnectsBeforeServiceRelease() {
        val calls = mutableListOf<String>()
        val api = object : OfficialSoftEtherNativeTunApi {
            override fun setTunFd(handle: Long, fd: Int): Boolean {
                calls += "native-attach:$handle:$fd"
                error("simulated partial JNI attach failure")
            }
            override fun disconnect(handle: Long): Boolean {
                calls += "native-disconnect:$handle"
                return true
            }
        }
        val adapter = OfficialSoftEtherNativeTunOperationsAdapter(
            currentTunFd = { 76 },
            nativeApi = api,
            releaseServiceTun = {
                calls += "service-release"
                true
            }
        )
        val coordinator = OfficialSoftEtherTunCoordinator(adapter)

        assertTrue(coordinator.onSessionStarted(24))
        assertFalse(coordinator.attachTun(76))
        assertTrue(coordinator.stop())
        assertEquals(
            listOf("native-attach:24:76", "native-disconnect:24", "service-release"),
            calls
        )
    }
}
