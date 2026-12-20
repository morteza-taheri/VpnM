package vn.unlimit.softether.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class PhysicalNetworkSocketBindingGateTest {
    @Test
    fun successfulProtectAndBindUsesTheCurrentNetwork() {
        val gate = PhysicalNetworkSocketBindingGate<String>(Any())
        gate.updateSelectedNetwork("wifi")
        var protectedFd = -1
        var boundNetwork: String? = null
        var boundFd = -1

        val accepted = gate.protectAndBind(
            fd = 27,
            protect = { fd ->
                protectedFd = fd
                true
            },
            bind = { network, fd ->
                boundNetwork = network
                boundFd = fd
            },
        )

        assertTrue(accepted)
        assertEquals(27, protectedFd)
        assertEquals("wifi", boundNetwork)
        assertEquals(27, boundFd)
        assertEquals("wifi", gate.currentNetwork())
    }

    @Test
    fun underlayChangeDuringBinderBindRejectsStaleSocket() {
        val lock = Any()
        val gate = PhysicalNetworkSocketBindingGate<String>(lock)
        gate.updateSelectedNetwork("wifi")

        val bindEntered = CountDownLatch(1)
        val releaseBind = CountDownLatch(1)
        val selectionUpdated = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        var bindResult = true

        val binder = Thread {
            try {
                bindResult = gate.protectAndBind(
                    fd = 41,
                    protect = { it == 41 },
                    bind = { network, fd ->
                        assertEquals("wifi", network)
                        assertEquals(41, fd)
                        bindEntered.countDown()
                        check(releaseBind.await(2, TimeUnit.SECONDS))
                    },
                )
            } catch (t: Throwable) {
                failure.set(t)
            }
        }
        binder.start()
        assertTrue("socket bind did not enter", bindEntered.await(2, TimeUnit.SECONDS))

        // Selection can progress while Android Binder work is in flight.
        val selector = Thread {
            gate.updateSelectedNetwork("cellular")
            selectionUpdated.countDown()
        }
        selector.start()
        assertTrue("network selection was blocked by Binder call", selectionUpdated.await(2, TimeUnit.SECONDS))

        releaseBind.countDown()
        binder.join(2_000)
        selector.join(2_000)
        failure.get()?.let { throw AssertionError("worker failed", it) }

        // The native callback receives false and must close this stale fd.
        assertFalse(bindResult)
        assertEquals("cellular", gate.currentNetwork())
    }

    @Test
    fun missingNetworkInvalidFdAndProtectFailureNeverBind() {
        val gate = PhysicalNetworkSocketBindingGate<String>(Any())
        var bindCalls = 0

        assertFalse(gate.protectAndBind(10, { true }, { _, _ -> bindCalls++ }))
        gate.updateSelectedNetwork("wifi")
        assertFalse(gate.protectAndBind(-1, { true }, { _, _ -> bindCalls++ }))
        assertFalse(gate.protectAndBind(10, { false }, { _, _ -> bindCalls++ }))
        assertEquals(0, bindCalls)
    }

    @Test
    fun bindFailureIsClosedAndDoesNotPoisonNextSelection() {
        val gate = PhysicalNetworkSocketBindingGate<String>(Any())
        gate.updateSelectedNetwork("wifi")

        assertFalse(
            gate.protectAndBind(
                fd = 12,
                protect = { true },
                bind = { _, _ -> throw IllegalStateException("bind failed") },
            ),
        )

        val change = gate.updateSelectedNetwork("cellular")
        assertEquals("wifi", change?.previous)
        assertEquals("cellular", change?.current)
        assertNull(gate.updateSelectedNetwork("cellular"))
    }
}
