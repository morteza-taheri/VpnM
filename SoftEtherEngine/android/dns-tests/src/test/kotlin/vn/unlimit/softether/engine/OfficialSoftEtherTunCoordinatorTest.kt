package vn.unlimit.softether.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OfficialSoftEtherTunCoordinatorTest {
    private class FakeOperations : OfficialSoftEtherTunOperations {
        val calls = mutableListOf<String>()
        var attachResult = true
        var disconnectResult = true
        var closeResult = true

        override fun attachTunFd(handle: Long, fd: Int): Boolean {
            calls += "attach:$handle:$fd"
            return attachResult
        }
        override fun disconnectAndJoin(handle: Long): Boolean {
            calls += "disconnect:$handle"
            return disconnectResult
        }
        override fun closeServiceTun(): Boolean {
            calls += "close-service-tun"
            return closeResult
        }
    }

    @Test fun attachesOnlyAfterSessionAndDisconnectsBeforeClosingTun() {
        val ops = FakeOperations()
        val owner = OfficialSoftEtherTunCoordinator(ops)

        assertFalse(owner.attachTun(42))
        assertTrue(owner.onSessionStarted(7))
        assertTrue(owner.attachTun(42))
        assertEquals(OfficialSoftEtherTunState.TUN_ATTACHED, owner.state)
        assertTrue(owner.stop())
        assertEquals(OfficialSoftEtherTunState.STOPPED, owner.state)
        assertEquals(
            listOf("attach:7:42", "disconnect:7", "close-service-tun"),
            ops.calls
        )
    }

    @Test fun acceptsNonZeroOpaqueHandleWithSignBitSet() {
        val ops = FakeOperations()
        val owner = OfficialSoftEtherTunCoordinator(ops)
        val handle = Long.MIN_VALUE + 42L

        assertTrue(handle < 0L)
        assertTrue(owner.onSessionStarted(handle))
        assertTrue(owner.attachTun(53))
        assertTrue(owner.stop())
        assertEquals(
            listOf("attach:$handle:53", "disconnect:$handle", "close-service-tun"),
            ops.calls
        )
    }

    @Test fun rejectsInvalidAndDuplicateSessionOrTunAttachment() {
        val ops = FakeOperations()
        val owner = OfficialSoftEtherTunCoordinator(ops)

        assertFalse(owner.onSessionStarted(0))
        assertTrue(owner.onSessionStarted(9))
        assertFalse(owner.onSessionStarted(10))
        assertFalse(owner.attachTun(-1))
        assertTrue(owner.attachTun(51))
        assertFalse(owner.attachTun(52))
        assertEquals(listOf("attach:9:51"), ops.calls)
    }

    @Test fun failedAttachStillDisconnectsBeforeReleasingPossiblyPublishedFd() {
        val ops = FakeOperations().apply { attachResult = false }
        val owner = OfficialSoftEtherTunCoordinator(ops)

        assertTrue(owner.onSessionStarted(11))
        assertFalse(owner.attachTun(61))
        assertEquals(OfficialSoftEtherTunState.FAILED_RETAINED, owner.state)
        assertTrue(owner.stop())
        assertEquals(
            listOf("attach:11:61", "disconnect:11", "close-service-tun"),
            ops.calls
        )
    }

    @Test fun failedNativeDisconnectRetainsTunAndDoesNotCloseIt() {
        val ops = FakeOperations().apply { disconnectResult = false }
        val owner = OfficialSoftEtherTunCoordinator(ops)

        assertTrue(owner.onSessionStarted(12))
        assertTrue(owner.attachTun(62))
        assertFalse(owner.stop())
        assertEquals(OfficialSoftEtherTunState.FAILED_RETAINED, owner.state)
        assertEquals(listOf("attach:12:62", "disconnect:12"), ops.calls)

        ops.disconnectResult = true
        assertTrue(owner.stop())
        assertEquals(
            listOf(
                "attach:12:62", "disconnect:12", "disconnect:12", "close-service-tun"
            ),
            ops.calls
        )
    }

    @Test fun failedServiceTunReleaseCanBeRetriedWithoutDisconnectingTwice() {
        val ops = FakeOperations().apply { closeResult = false }
        val owner = OfficialSoftEtherTunCoordinator(ops)

        assertTrue(owner.onSessionStarted(13))
        assertTrue(owner.attachTun(63))
        assertFalse(owner.stop())
        assertEquals(OfficialSoftEtherTunState.FAILED_RETAINED, owner.state)

        ops.closeResult = true
        assertTrue(owner.stop())
        assertEquals(
            listOf(
                "attach:13:63", "disconnect:13",
                "close-service-tun", "close-service-tun"
            ),
            ops.calls
        )
        assertEquals(OfficialSoftEtherTunState.STOPPED, owner.state)
    }

    @Test fun sessionWithoutTunCanStopWithoutClosingServiceDescriptor() {
        val ops = FakeOperations()
        val owner = OfficialSoftEtherTunCoordinator(ops)

        assertTrue(owner.onSessionStarted(14))
        assertTrue(owner.stop())
        assertEquals(listOf("disconnect:14"), ops.calls)
    }

    @Test fun stopBeforeSessionIsIdempotentAndPreventsLateSessionAdoption() {
        val ops = FakeOperations()
        val owner = OfficialSoftEtherTunCoordinator(ops)

        assertTrue(owner.stop())
        assertEquals(OfficialSoftEtherTunState.STOPPED, owner.state)
        assertFalse(owner.onSessionStarted(15))
        assertTrue(ops.calls.isEmpty())
    }

    @Test fun concurrentStopCannotCloseTunBeforeAttachReturns() {
        val enteredAttach = java.util.concurrent.CountDownLatch(1)
        val allowAttachToReturn = java.util.concurrent.CountDownLatch(1)
        val ops = object : OfficialSoftEtherTunOperations {
            val calls = java.util.Collections.synchronizedList(mutableListOf<String>())
            override fun attachTunFd(handle: Long, fd: Int): Boolean {
                calls += "attach-enter"
                enteredAttach.countDown()
                check(allowAttachToReturn.await(5, java.util.concurrent.TimeUnit.SECONDS))
                calls += "attach-exit"
                return true
            }
            override fun disconnectAndJoin(handle: Long): Boolean {
                calls += "disconnect"
                return true
            }
            override fun closeServiceTun(): Boolean {
                calls += "close"
                return true
            }
        }
        val owner = OfficialSoftEtherTunCoordinator(ops)
        assertTrue(owner.onSessionStarted(16))
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            val attach = pool.submit<Boolean> { owner.attachTun(70) }
            assertTrue(enteredAttach.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val stop = pool.submit<Boolean> { owner.stop() }
            allowAttachToReturn.countDown()

            assertTrue(attach.get(5, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue(stop.get(5, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(
                listOf("attach-enter", "attach-exit", "disconnect", "close"),
                ops.calls.toList()
            )
            assertEquals(OfficialSoftEtherTunState.STOPPED, owner.state)
        } finally {
            allowAttachToReturn.countDown()
            pool.shutdownNow()
        }
    }
}
