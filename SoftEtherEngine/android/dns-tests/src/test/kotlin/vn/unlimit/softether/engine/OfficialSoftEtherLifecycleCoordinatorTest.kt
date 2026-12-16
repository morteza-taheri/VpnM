package vn.unlimit.softether.engine

import vn.unlimit.softether.contract.OfficialSoftEtherProcessLease

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OfficialSoftEtherLifecycleCoordinatorTest {
    private class TestProcessLease : OfficialSoftEtherProcessLease {
        override fun acquire() = true
        override fun markNativeEntered() = Unit
        override fun markConnected() = Unit
        override fun markTeardownRequested() = Unit
        override fun confirmTeardown() = true
    }

    private fun createCoordinator(
        ops: OfficialSoftEtherLifecycleOperations,
        lease: OfficialSoftEtherProcessLease = TestProcessLease()
    ) = OfficialSoftEtherLifecycleCoordinator(ops, lease)

    private class FakeOperations : OfficialSoftEtherLifecycleOperations {
        val calls = mutableListOf<String>()
        var prepareRuntime = true
        var socketInstall = true
        var dnsInstall = true
        var nativeStart = true
        var nativeStopJoin = true
        var dnsClear = true
        var socketClear = true

        override fun prepareNativeRuntime(): Boolean {
            calls += "prepare-native"
            return prepareRuntime
        }

        override fun installSocketProtection(): Boolean {
            calls += "install-socket"
            return socketInstall
        }

        override fun installDnsResolver(): Boolean {
            calls += "install-dns"
            return dnsInstall
        }

        override fun startNativeSession(): Boolean {
            calls += "start-native"
            return nativeStart
        }

        override fun stopAndJoinNativeWorkers(): Boolean {
            calls += "stop-join-native"
            return nativeStopJoin
        }

        override fun clearDnsResolver(): Boolean {
            calls += "clear-dns"
            return dnsClear
        }

        override fun clearSocketProtection(): Boolean {
            calls += "clear-socket"
            return socketClear
        }

        override fun releaseNativeRuntime(): Boolean = true
    }

    @Test fun successfulStartAndStopUseStrictLifetimeOrder() {
        val ops = FakeOperations()
        val coordinator = createCoordinator(ops)

        assertTrue(coordinator.start())
        assertEquals(OfficialSoftEtherLifecycleState.RUNNING, coordinator.state)
        assertTrue(coordinator.stop())
        assertEquals(OfficialSoftEtherLifecycleState.STOPPED, coordinator.state)
        assertEquals(
            listOf(
                "prepare-native", "install-socket", "install-dns", "start-native",
                "stop-join-native", "clear-dns", "clear-socket"
            ),
            ops.calls
        )
    }

    @Test fun dnsInstallFailureClearsOnlyPreviouslyInstalledSocketGate() {
        val ops = FakeOperations().apply { dnsInstall = false }
        val coordinator = createCoordinator(ops)

        assertFalse(coordinator.start())
        assertEquals(OfficialSoftEtherLifecycleState.FAILED, coordinator.state)
        assertEquals(listOf("prepare-native", "install-socket", "install-dns", "clear-socket"), ops.calls)
    }

    @Test fun failedNativeStartStillRequiresStopAndJoinBeforeClear() {
        val ops = FakeOperations().apply { nativeStart = false }
        val coordinator = createCoordinator(ops)

        assertFalse(coordinator.start())
        assertEquals(OfficialSoftEtherLifecycleState.FAILED, coordinator.state)
        assertEquals(
            listOf(
                "prepare-native", "install-socket", "install-dns", "start-native",
                "stop-join-native", "clear-dns", "clear-socket"
            ),
            ops.calls
        )
    }

    @Test fun failedStopJoinRetainsBothCallbackRegistrations() {
        val ops = FakeOperations().apply { nativeStopJoin = false }
        val coordinator = createCoordinator(ops)

        assertTrue(coordinator.start())
        assertFalse(coordinator.stop())
        assertEquals(OfficialSoftEtherLifecycleState.FAILED_RETAINED, coordinator.state)
        assertEquals(
            listOf(
                "prepare-native", "install-socket", "install-dns", "start-native", "stop-join-native"
            ),
            ops.calls
        )

        ops.nativeStopJoin = true
        assertTrue(coordinator.stop())
        assertEquals(OfficialSoftEtherLifecycleState.STOPPED, coordinator.state)
        assertEquals(
            listOf(
                "prepare-native", "install-socket", "install-dns", "start-native",
                "stop-join-native", "stop-join-native", "clear-dns", "clear-socket"
            ),
            ops.calls
        )
    }

    @Test fun dnsClearFailureRetainsSocketGateUntilRetry() {
        val ops = FakeOperations().apply { dnsClear = false }
        val coordinator = createCoordinator(ops)

        assertTrue(coordinator.start())
        assertFalse(coordinator.stop())
        assertEquals(OfficialSoftEtherLifecycleState.FAILED_RETAINED, coordinator.state)
        assertEquals(
            listOf(
                "prepare-native", "install-socket", "install-dns", "start-native",
                "stop-join-native", "clear-dns"
            ),
            ops.calls
        )

        ops.dnsClear = true
        assertTrue(coordinator.stop())
        assertEquals(OfficialSoftEtherLifecycleState.STOPPED, coordinator.state)
        assertEquals(
            listOf(
                "prepare-native", "install-socket", "install-dns", "start-native",
                "stop-join-native", "clear-dns", "clear-dns", "clear-socket"
            ),
            ops.calls
        )
    }

    @Test fun failedSocketClearRetainsSocketOwnershipForRetry() {
        val ops = FakeOperations().apply { socketClear = false }
        val coordinator = createCoordinator(ops)

        assertTrue(coordinator.start())
        assertFalse(coordinator.stop())
        assertEquals(OfficialSoftEtherLifecycleState.FAILED_RETAINED, coordinator.state)

        ops.socketClear = true
        assertTrue(coordinator.stop())
        assertEquals(OfficialSoftEtherLifecycleState.STOPPED, coordinator.state)
        assertEquals(2, ops.calls.count { it == "clear-socket" })
    }

    @Test fun stopBeforeStartIsIdempotentAndPreventsLaterStart() {
        val ops = FakeOperations()
        val coordinator = createCoordinator(ops)

        assertTrue(coordinator.stop())
        assertEquals(OfficialSoftEtherLifecycleState.STOPPED, coordinator.state)
        assertFalse(coordinator.start())
        assertEquals(emptyList(), ops.calls)
    }

    @Test fun failedSocketClearAfterDnsInstallFailureCanBeRetried() {
        val ops = FakeOperations().apply {
            dnsInstall = false
            socketClear = false
        }
        val coordinator = createCoordinator(ops)

        assertFalse(coordinator.start())
        assertEquals(OfficialSoftEtherLifecycleState.FAILED_RETAINED, coordinator.state)
        assertFalse(coordinator.start())
        assertEquals(
            listOf("prepare-native", "install-socket", "install-dns", "clear-socket"),
            ops.calls
        )

        ops.socketClear = true
        assertTrue(coordinator.stop())
        assertEquals(OfficialSoftEtherLifecycleState.STOPPED, coordinator.state)
        assertEquals(2, ops.calls.count { it == "clear-socket" })
    }

    @Test fun concurrentStopWaitsForStartAndThenStopsTheStartedSession() {
        val enteredNativeStart = java.util.concurrent.CountDownLatch(1)
        val allowNativeStartToReturn = java.util.concurrent.CountDownLatch(1)
        val ops = object : OfficialSoftEtherLifecycleOperations {
            val calls = java.util.Collections.synchronizedList(mutableListOf<String>())

            override fun prepareNativeRuntime(): Boolean {
                calls += "prepare-native"
                return true
            }
            override fun installSocketProtection(): Boolean {
                calls += "install-socket"
                return true
            }
            override fun installDnsResolver(): Boolean {
                calls += "install-dns"
                return true
            }
            override fun startNativeSession(): Boolean {
                calls += "start-native-enter"
                enteredNativeStart.countDown()
                check(allowNativeStartToReturn.await(5, java.util.concurrent.TimeUnit.SECONDS))
                calls += "start-native-exit"
                return true
            }
            override fun stopAndJoinNativeWorkers(): Boolean {
                calls += "stop-join-native"
                return true
            }
            override fun clearDnsResolver(): Boolean {
                calls += "clear-dns"
                return true
            }
            override fun clearSocketProtection(): Boolean {
                calls += "clear-socket"
                return true
            }
            override fun releaseNativeRuntime(): Boolean = true
        }
        val coordinator = createCoordinator(ops)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            val start = pool.submit<Boolean> { coordinator.start() }
            assertTrue(enteredNativeStart.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val stop = pool.submit<Boolean> { coordinator.stop() }

            allowNativeStartToReturn.countDown()

            assertTrue(start.get(5, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue(stop.get(5, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(OfficialSoftEtherLifecycleState.STOPPED, coordinator.state)
            assertEquals(
                listOf(
                    "prepare-native", "install-socket", "install-dns", "start-native-enter",
                    "start-native-exit", "stop-join-native", "clear-dns", "clear-socket"
                ),
                ops.calls.toList()
            )
        } finally {
            allowNativeStartToReturn.countDown()
            pool.shutdownNow()
        }
    }

    @Test fun cleanDnsInstallFailureCanBeRetried() {
        val ops = FakeOperations().apply { dnsInstall = false }
        val coordinator = createCoordinator(ops)

        assertFalse(coordinator.start())
        assertEquals(OfficialSoftEtherLifecycleState.FAILED, coordinator.state)

        ops.dnsInstall = true
        assertTrue(coordinator.start())
        assertEquals(OfficialSoftEtherLifecycleState.RUNNING, coordinator.state)
        assertEquals(
            listOf(
                "prepare-native", "install-socket", "install-dns", "clear-socket",
                "prepare-native", "install-socket", "install-dns", "start-native"
            ),
            ops.calls
        )
        assertTrue(coordinator.stop())
    }

    @Test fun cleanNativeStartupFailureCanBeRetried() {
        val ops = FakeOperations().apply { nativeStart = false }
        val coordinator = createCoordinator(ops)

        assertFalse(coordinator.start())
        assertEquals(OfficialSoftEtherLifecycleState.FAILED, coordinator.state)

        ops.nativeStart = true
        assertTrue(coordinator.start())
        assertEquals(OfficialSoftEtherLifecycleState.RUNNING, coordinator.state)
        assertEquals(
            listOf(
                "prepare-native", "install-socket", "install-dns", "start-native",
                "stop-join-native", "clear-dns", "clear-socket",
                "prepare-native", "install-socket", "install-dns", "start-native"
            ),
            ops.calls
        )
        assertTrue(coordinator.stop())
    }

    @Test fun socketInstallFailureCanBeRetriedWithoutLeakingARegistration() {
        val ops = FakeOperations().apply { socketInstall = false }
        val coordinator = createCoordinator(ops)

        assertFalse(coordinator.start())
        assertEquals(OfficialSoftEtherLifecycleState.FAILED, coordinator.state)

        ops.socketInstall = true
        assertTrue(coordinator.start())
        assertEquals(OfficialSoftEtherLifecycleState.RUNNING, coordinator.state)
        assertEquals(
            listOf(
                "prepare-native", "install-socket", "prepare-native", "install-socket",
                "install-dns", "start-native"
            ),
            ops.calls
        )
        assertTrue(coordinator.stop())
    }


    @Test fun processLeaseBracketsCallbacksNativeSessionAndCallbackTeardown() {
        val events = mutableListOf<String>()
        val lease = object : OfficialSoftEtherProcessLease {
            override fun acquire(): Boolean { events += "lease-acquire"; return true }
            override fun markNativeEntered() { events += "lease-native-entered" }
            override fun markConnected() { events += "lease-connected" }
            override fun markTeardownRequested() { events += "lease-teardown" }
            override fun confirmTeardown(): Boolean { events += "lease-confirm"; return true }
        }
        val ops = object : OfficialSoftEtherLifecycleOperations {
            override fun prepareNativeRuntime(): Boolean { events += "prepare-native"; return true }
            override fun installSocketProtection(): Boolean { events += "install-socket"; return true }
            override fun installDnsResolver(): Boolean { events += "install-dns"; return true }
            override fun startNativeSession(): Boolean { events += "start-native"; return true }
            override fun stopAndJoinNativeWorkers(): Boolean { events += "stop-join"; return true }
            override fun releaseTunDescriptor(): Boolean { events += "release-tun"; return true }
            override fun clearDnsResolver(): Boolean { events += "clear-dns"; return true }
            override fun clearSocketProtection(): Boolean { events += "clear-socket"; return true }
            override fun releaseNativeRuntime(): Boolean { events += "release-runtime"; return true }
        }
        val coordinator = createCoordinator(ops, lease)

        assertTrue(coordinator.start())
        assertTrue(coordinator.stop())
        assertEquals(
            listOf(
                "lease-acquire", "prepare-native",
                "install-socket", "install-dns",
                "lease-native-entered", "start-native", "lease-connected",
                "lease-teardown", "stop-join", "release-tun", "clear-dns", "clear-socket", "release-runtime",
                "lease-confirm"
            ),
            events
        )
    }


    @Test fun failedRuntimeReleaseRetainsStrictLeaseAndRetriesAfterCallbacksAreCleared() {
        val ops = object : OfficialSoftEtherLifecycleOperations {
            val calls = mutableListOf<String>()
            var releaseAttempts = 0
            override fun prepareNativeRuntime() = true
            override fun installSocketProtection() = true
            override fun installDnsResolver() = true
            override fun startNativeSession() = true
            override fun stopAndJoinNativeWorkers(): Boolean { calls += "stop-join"; return true }
            override fun clearDnsResolver(): Boolean { calls += "clear-dns"; return true }
            override fun clearSocketProtection(): Boolean { calls += "clear-socket"; return true }
            override fun releaseNativeRuntime(): Boolean {
                calls += "release-runtime"
                return ++releaseAttempts > 1
            }
        }
        var leaseConfirmations = 0
        val lease = object : OfficialSoftEtherProcessLease {
            override fun acquire() = true
            override fun markNativeEntered() = Unit
            override fun markConnected() = Unit
            override fun markTeardownRequested() = Unit
            override fun confirmTeardown(): Boolean { leaseConfirmations++; return true }
        }
        val coordinator = createCoordinator(ops, lease)

        assertTrue(coordinator.start())
        assertFalse(coordinator.stop())
        assertEquals(OfficialSoftEtherLifecycleState.FAILED_RETAINED, coordinator.state)
        assertEquals(0, leaseConfirmations)
        assertEquals(listOf("stop-join", "clear-dns", "clear-socket", "release-runtime"), ops.calls)

        assertTrue(coordinator.stop())
        assertEquals(OfficialSoftEtherLifecycleState.STOPPED, coordinator.state)
        assertEquals(1, leaseConfirmations)
        assertEquals(
            listOf("stop-join", "clear-dns", "clear-socket", "release-runtime", "release-runtime"),
            ops.calls
        )
    }

    @Test fun rejectedProcessLeasePreventsEveryCallbackAndNativeOperation() {
        val ops = FakeOperations()
        val events = mutableListOf<String>()
        val lease = object : OfficialSoftEtherProcessLease {
            override fun acquire(): Boolean { events += "lease-acquire"; return false }
            override fun markNativeEntered() { error("must not mark native entry") }
            override fun markConnected() { error("must not mark connected") }
            override fun markTeardownRequested() { error("must not request teardown") }
            override fun confirmTeardown(): Boolean { error("must not release an unowned lease") }
        }
        val coordinator = createCoordinator(ops, lease)

        assertFalse(coordinator.start())
        assertEquals(OfficialSoftEtherLifecycleState.FAILED, coordinator.state)
        assertEquals(listOf("lease-acquire"), events)
        assertEquals(emptyList(), ops.calls)
    }

    @Test fun failedLeaseConfirmationRetainsAdmissionUntilRetryConfirmsIt() {
        val ops = FakeOperations()
        var confirmCalls = 0
        val lease = object : OfficialSoftEtherProcessLease {
            override fun acquire() = true
            override fun markNativeEntered() = Unit
            override fun markConnected() = Unit
            override fun markTeardownRequested() = Unit
            override fun confirmTeardown(): Boolean = ++confirmCalls > 1
        }
        val coordinator = createCoordinator(ops, lease)

        assertTrue(coordinator.start())
        assertFalse(coordinator.stop())
        assertEquals(OfficialSoftEtherLifecycleState.FAILED_RETAINED, coordinator.state)
        assertEquals(1, ops.calls.count { it == "stop-join-native" })
        assertEquals(1, ops.calls.count { it == "clear-dns" })
        assertEquals(1, ops.calls.count { it == "clear-socket" })

        assertTrue(coordinator.stop())
        assertEquals(OfficialSoftEtherLifecycleState.STOPPED, coordinator.state)
        assertEquals(2, confirmCalls)
        assertEquals(1, ops.calls.count { it == "stop-join-native" })
        assertEquals(1, ops.calls.count { it == "clear-dns" })
        assertEquals(1, ops.calls.count { it == "clear-socket" })
    }


    @Test fun failedNativeEntryMarkerPreventsNativeStartupAndCleansCallbacks() {
        val ops = FakeOperations()
        var confirmed = false
        val lease = object : OfficialSoftEtherProcessLease {
            override fun acquire() = true
            override fun markNativeEntered() { error("native entry marker unavailable") }
            override fun markConnected() = Unit
            override fun markTeardownRequested() = Unit
            override fun confirmTeardown(): Boolean { confirmed = true; return true }
        }
        val coordinator = createCoordinator(ops, lease)

        assertFalse(coordinator.start())
        assertEquals(OfficialSoftEtherLifecycleState.FAILED, coordinator.state)
        assertFalse(ops.calls.contains("start-native"))
        assertEquals(listOf("prepare-native", "install-socket", "install-dns", "clear-dns", "clear-socket"), ops.calls)
        assertTrue(confirmed)
    }

    @Test fun failedConnectedMarkerStopsAndJoinsTheAlreadyStartedNativeSession() {
        val ops = FakeOperations()
        var confirmed = false
        val lease = object : OfficialSoftEtherProcessLease {
            override fun acquire() = true
            override fun markNativeEntered() = Unit
            override fun markConnected() { error("connected marker unavailable") }
            override fun markTeardownRequested() = Unit
            override fun confirmTeardown(): Boolean { confirmed = true; return true }
        }
        val coordinator = createCoordinator(ops, lease)

        assertFalse(coordinator.start())
        assertEquals(OfficialSoftEtherLifecycleState.FAILED, coordinator.state)
        assertEquals(
            listOf(
                "prepare-native", "install-socket", "install-dns", "start-native",
                "stop-join-native", "clear-dns", "clear-socket"
            ),
            ops.calls
        )
        assertTrue(confirmed)
    }


    @Test fun cancellationDuringNativeStartFailsStartAndRunsFullCleanup() {
        val enteredNativeStart = java.util.concurrent.CountDownLatch(1)
        val allowNativeStartToReturn = java.util.concurrent.CountDownLatch(1)
        val cancellationRequested = java.util.concurrent.atomic.AtomicBoolean(false)
        val calls = java.util.Collections.synchronizedList(mutableListOf<String>())
        val ops = object : OfficialSoftEtherLifecycleOperations {
            override fun prepareNativeRuntime(): Boolean {
                calls += "prepare-native"
                return true
            }
            override fun installSocketProtection(): Boolean {
                calls += "install-socket"
                return true
            }
            override fun installDnsResolver(): Boolean {
                calls += "install-dns"
                return true
            }
            override fun startNativeSession(): Boolean {
                calls += "start-native-enter"
                enteredNativeStart.countDown()
                check(allowNativeStartToReturn.await(5, java.util.concurrent.TimeUnit.SECONDS))
                calls += "start-native-exit"
                return !cancellationRequested.get()
            }
            override fun stopAndJoinNativeWorkers(): Boolean {
                calls += "stop-join-native"
                return true
            }
            override fun clearDnsResolver(): Boolean {
                calls += "clear-dns"
                return true
            }
            override fun clearSocketProtection(): Boolean {
                calls += "clear-socket"
                return true
            }
            override fun releaseNativeRuntime(): Boolean {
                calls += "release-runtime"
                return true
            }
        }
        val coordinator = createCoordinator(ops)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            val start = pool.submit<Boolean> { coordinator.start() }
            assertTrue(enteredNativeStart.await(5, java.util.concurrent.TimeUnit.SECONDS))

            // Mirrors the owner's lock-free cancellation signal: it must be
            // writable while coordinator.start() is inside native startup.
            cancellationRequested.set(true)
            allowNativeStartToReturn.countDown()

            assertFalse(start.get(5, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(OfficialSoftEtherLifecycleState.FAILED, coordinator.state)
            assertEquals(
                listOf(
                    "prepare-native", "install-socket", "install-dns", "start-native-enter",
                    "start-native-exit", "stop-join-native", "clear-dns",
                    "clear-socket", "release-runtime"
                ),
                calls.toList()
            )
            assertTrue(coordinator.stop())
            // A fully cleaned failed start remains FAILED (and retryable); stop is idempotent.
            assertEquals(OfficialSoftEtherLifecycleState.FAILED, coordinator.state)
        } finally {
            allowNativeStartToReturn.countDown()
            pool.shutdownNow()
        }
    }

    @Test fun cancellationDoesNotReleaseResourcesWhenNativeJoinFails() {
        // A cancelled start can still have partially entered native code.
        // Model that partial-start obligation and make join fail closed.
        val ops = FakeOperations().apply {
            nativeStart = false
            nativeStopJoin = false
        }
        val coordinator = createCoordinator(ops)

        assertFalse(coordinator.start())
        assertEquals(OfficialSoftEtherLifecycleState.FAILED_RETAINED, coordinator.state)
        assertFalse(ops.calls.contains("clear-dns"))
        assertFalse(ops.calls.contains("clear-socket"))
        assertTrue(ops.calls.contains("stop-join-native"))
    }



    @Test fun failedTunReleaseRetainsCallbacksRuntimeAndProcessLeaseUntilRetry() {
        val events = mutableListOf<String>()
        var tunReleaseAttempts = 0
        var leaseConfirmations = 0
        val lease = object : OfficialSoftEtherProcessLease {
            override fun acquire(): Boolean { events += "lease-acquire"; return true }
            override fun markNativeEntered() { events += "lease-native-entered" }
            override fun markConnected() { events += "lease-connected" }
            override fun markTeardownRequested() { events += "lease-teardown" }
            override fun confirmTeardown(): Boolean {
                events += "lease-confirm"
                leaseConfirmations++
                return true
            }
        }
        val ops = object : OfficialSoftEtherLifecycleOperations {
            override fun prepareNativeRuntime(): Boolean { events += "prepare-native"; return true }
            override fun installSocketProtection(): Boolean { events += "install-socket"; return true }
            override fun installDnsResolver(): Boolean { events += "install-dns"; return true }
            override fun startNativeSession(): Boolean { events += "start-native"; return true }
            override fun stopAndJoinNativeWorkers(): Boolean { events += "stop-join"; return true }
            override fun releaseTunDescriptor(): Boolean {
                events += "release-tun"
                return ++tunReleaseAttempts > 1
            }
            override fun clearDnsResolver(): Boolean { events += "clear-dns"; return true }
            override fun clearSocketProtection(): Boolean { events += "clear-socket"; return true }
            override fun releaseNativeRuntime(): Boolean { events += "release-runtime"; return true }
        }
        val coordinator = createCoordinator(ops, lease)

        assertTrue(coordinator.start())
        assertFalse(coordinator.stop())
        assertEquals(OfficialSoftEtherLifecycleState.FAILED_RETAINED, coordinator.state)
        assertEquals(0, leaseConfirmations)
        assertEquals(
            listOf(
                "lease-acquire", "prepare-native", "install-socket", "install-dns",
                "lease-native-entered", "start-native", "lease-connected",
                "lease-teardown", "stop-join", "release-tun"
            ),
            events
        )

        // Retry must not repeat native disconnect, and must not clear callbacks
        // or release the process lease until descriptor release succeeds.
        assertTrue(coordinator.stop())
        assertEquals(OfficialSoftEtherLifecycleState.STOPPED, coordinator.state)
        assertEquals(1, leaseConfirmations)
        assertEquals(
            listOf(
                "lease-acquire", "prepare-native", "install-socket", "install-dns",
                "lease-native-entered", "start-native", "lease-connected",
                "lease-teardown", "stop-join", "release-tun", "release-tun",
                "clear-dns", "clear-socket", "release-runtime", "lease-confirm"
            ),
            events
        )
    }

    @Test fun failedTunReleaseNeverClearsNativeCallbacksPrematurely() {
        val events = mutableListOf<String>()
        val ops = object : OfficialSoftEtherLifecycleOperations {
            override fun prepareNativeRuntime(): Boolean = true
            override fun installSocketProtection(): Boolean = true
            override fun installDnsResolver(): Boolean = true
            override fun startNativeSession(): Boolean = true
            override fun stopAndJoinNativeWorkers(): Boolean { events += "stop-join"; return true }
            override fun releaseTunDescriptor(): Boolean { events += "release-tun"; return false }
            override fun clearDnsResolver(): Boolean { events += "clear-dns"; return true }
            override fun clearSocketProtection(): Boolean { events += "clear-socket"; return true }
            override fun releaseNativeRuntime(): Boolean { events += "release-runtime"; return true }
        }
        val coordinator = createCoordinator(ops)

        assertTrue(coordinator.start())
        assertFalse(coordinator.stop())
        assertEquals(OfficialSoftEtherLifecycleState.FAILED_RETAINED, coordinator.state)
        assertEquals(listOf("stop-join", "release-tun"), events)
        assertFalse(events.contains("clear-dns"))
        assertFalse(events.contains("clear-socket"))
        assertFalse(events.contains("release-runtime"))
    }

    @Test fun nativeRuntimePreparationRunsBeforeAnyCallbackInstallOrNativeStart() {
        val ops = FakeOperations()
        val coordinator = createCoordinator(ops)

        assertTrue(coordinator.start())
        assertEquals(
            listOf("prepare-native", "install-socket", "install-dns", "start-native"),
            ops.calls
        )
        assertEquals(OfficialSoftEtherLifecycleState.RUNNING, coordinator.state)
        assertTrue(coordinator.stop())
    }

    @Test fun failedNativeRuntimePreparationSkipsCallbacksAndCanBeRetried() {
        val ops = FakeOperations().apply { prepareRuntime = false }
        val coordinator = createCoordinator(ops)

        assertFalse(coordinator.start())
        assertEquals(OfficialSoftEtherLifecycleState.FAILED, coordinator.state)
        // No JNI callback install and no session start after a failed prepare.
        assertEquals(listOf("prepare-native"), ops.calls)

        ops.prepareRuntime = true
        assertTrue(coordinator.start())
        assertEquals(OfficialSoftEtherLifecycleState.RUNNING, coordinator.state)
        assertEquals(
            listOf(
                "prepare-native",
                "prepare-native", "install-socket", "install-dns", "start-native"
            ),
            ops.calls
        )
        assertTrue(coordinator.stop())
    }

}
