package vn.unlimit.softether.engine.consumer

import android.Manifest
import android.content.pm.PackageManager
import android.util.Log
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.softether.android.SeNative
import vn.unlimit.softether.engine.OfficialSoftEtherDnsBackend
import vn.unlimit.softether.engine.OfficialSoftEtherDnsResolver
import vn.unlimit.softether.engine.OfficialSoftEtherSocketProtector
import java.io.File

/**
 * Runs isolated native lifecycle cases without an Activity, external network,
 * VPN permission, or TUN descriptor. The Session case uses loopback only.
 * Invoke with adb shell am instrument -w.
 */
@RunWith(AndroidJUnit4::class)
class SoftEtherHeadlessRuntimeTest {
    private fun runOfflineRuntimeLifecycleMatrix(context: Context) {
        SeNative.loadNativeLibrary()

        // Release must be idempotent even when no initialization has occurred.
        Log.i(TAG, "LIFECYCLE_CASE_1_RELEASE_WITHOUT_INIT_BEGIN")
        SeNative.nativeRelease()
        SeNative.nativeRelease()
        Log.i(TAG, "LIFECYCLE_CASE_1_RELEASE_WITHOUT_INIT_PASS")
        logProcThreadCensus("case1-double-release-without-init")

        Log.i(TAG, "LIFECYCLE_CASE_2_INIT_RELEASE_BEGIN")
        val baseline = readProcThreads()
        logProcThreadCensus("case2-before-init")
        val first = SeNative.runCfgSmokeTest(context, onStage = { stage ->
            Log.i(TAG, "LIFECYCLE_CASE_2_STAGE: $stage")
        })
        assertTrue(first.startsWith("PASS:"))
        Log.i(TAG, "LIFECYCLE_CASE_2_INIT_RELEASE_PASS: $first")
        logProcThreadCensus("case2-after-release", baseline)
        // An additional release after a complete lifecycle must also be safe.
        SeNative.nativeRelease()
        Log.i(TAG, "LIFECYCLE_CASE_2_RELEASE_TWICE_PASS")
        logProcThreadCensus("case2-after-second-release", baseline)

        // Deliberately stop between InitMayaqua and InitCedar. This exercises
        // cleanup of a partially initialized native subsystem.
        Log.i(TAG, "LIFECYCLE_CASE_3_PARTIAL_INIT_RELEASE_BEGIN")
        val hamcore = File(context.filesDir, "hamcore.se2")
        assertTrue("hamcore asset must have been installed by case 2", hamcore.isFile && hamcore.length() > 0L)
        val partialBaseline = readProcThreads()
        SeNative.nativeSetPaths(hamcore.absolutePath, context.cacheDir.absolutePath)
        SeNative.nativeInitMayaqua()
        Log.i(TAG, "LIFECYCLE_CASE_3_MAYAQUA_ONLY_READY")
        SeNative.nativeRelease()
        SeNative.nativeRelease()
        Log.i(TAG, "LIFECYCLE_CASE_3_PARTIAL_INIT_DOUBLE_RELEASE_PASS")
        logProcThreadCensus("case3-after-double-release", partialBaseline)
        Log.i(TAG, "LIFECYCLE_CASE_3_PARTIAL_INIT_RELEASE_PASS")

        // Inject a managed exception after native InitMayaqua has completed but
        // before InitCedar begins. This safely exercises the Kotlin finally path
        // without corrupting hamcore or invoking SoftEther's fatal Alert path.
        Log.i(TAG, "LIFECYCLE_CASE_5_INJECTED_POST_MAYAQUA_FAILURE_BEGIN")
        val failureBaseline = readProcThreads()
        var injectedFailureObserved = false
        var releaseCompleted = false
        try {
            SeNative.runCfgSmokeTest(
                context,
                onStage = { stage ->
                    if (stage == "Native runtime release completed.") {
                        releaseCompleted = true
                    }
                    Log.i(TAG, "LIFECYCLE_CASE_5_STAGE: $stage")
                },
                afterMayaquaInitialized = {
                    Log.i(TAG, "LIFECYCLE_CASE_5_INJECTING_MANAGED_FAILURE")
                    throw IllegalStateException("VPNM_TEST_POST_MAYAQUA_FAILURE")
                }
            )
        } catch (failure: IllegalStateException) {
            injectedFailureObserved = failure.message == "VPNM_TEST_POST_MAYAQUA_FAILURE"
        }
        assertTrue("Injected post-Mayaqua failure was not observed", injectedFailureObserved)
        assertTrue("nativeRelease did not complete after injected failure", releaseCompleted)
        Log.i(TAG, "LIFECYCLE_CASE_5_POST_MAYAQUA_EXCEPTION_CLEANUP_PASS")
        logProcThreadCensus("case5-after-injected-post-mayaqua-failure", failureBaseline)

        Log.i(TAG, "LIFECYCLE_CASE_4_REPEATED_INIT_RELEASE_BEGIN")
        repeat(2) { index ->
            val runBaseline = readProcThreads()
            val result = SeNative.runCfgSmokeTest(context, onStage = { stage ->
                Log.i(TAG, "LIFECYCLE_CASE_4_RUN_${index + 1}_STAGE: $stage")
            })
            assertTrue("repeat ${index + 1} failed: $result", result.startsWith("PASS:"))
            Log.i(TAG, "LIFECYCLE_CASE_4_RUN_${index + 1}_PASS: $result")
            logProcThreadCensus("case4-run-${index + 1}-after-release", runBaseline)
        }
        Log.i(TAG, "LIFECYCLE_MATRIX_PASS")
    }

    /**
     * Exercises the actual pinned Cedar Session + VLanAndroid worker lifecycle
     * without an external host, VPN permission or TUN descriptor. The only
     * connection target is loopback 127.0.0.1:1; the test Service acknowledges
     * the JNI socket-protection callback but does not establish a VPN route.
     */
    @Test(timeout = 30_000)
    fun nativeSessionLoopbackStartStopJoinsWorkers() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        SeNative.loadNativeLibrary()
        assertTrue(
            "Isolated POC must declare android.permission.INTERNET for AF_INET socket creation",
            context.checkSelfPermission(Manifest.permission.INTERNET) == PackageManager.PERMISSION_GRANTED
        )
        Log.i(TAG, "LIFECYCLE_CASE_6_INTERNET_PERMISSION_PASS")

        val connected = java.util.concurrent.CountDownLatch(1)
        var probeService: NativeSessionProbeService? = null
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                probeService = (binder as NativeSessionProbeService.LocalBinder).service
                connected.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName) = Unit
        }
        assertTrue(
            "Could not bind the local native-session probe Service",
            context.bindService(
                Intent(context, NativeSessionProbeService::class.java),
                connection,
                Context.BIND_AUTO_CREATE
            )
        )

        var initAttempted = false
        var socketInstalled = false
        var dnsInstalled = false
        var handle = 0L
        val protector = OfficialSoftEtherSocketProtector()
        val dnsCallbackCount = java.util.concurrent.atomic.AtomicInteger(0)
        val dnsResolver = OfficialSoftEtherDnsResolver(OfficialSoftEtherDnsBackend { hostname ->
            if (hostname.trimEnd('.').equals("vpnm-loopback.invalid", ignoreCase = true)) {
                dnsCallbackCount.incrementAndGet()
                arrayOf(byteArrayOf(127, 0, 0, 1))
            } else {
                null
            }
        })
        val service = try {
            assertTrue("Probe Service did not bind", connected.await(10, java.util.concurrent.TimeUnit.SECONDS))
            probeService ?: throw AssertionError("Probe Service binder returned no Service")
        } catch (failure: Throwable) {
            runCatching { context.unbindService(connection) }
            throw failure
        }

        val before = readProcThreads()
        try {
            // Asset installation is a prerequisite, not a side effect of
            // the later CFG smoke test. Prepare it before the first filesystem
            // assertion and before any native initialization.
            val hamcore = SeNative.ensureHamcoreInstalled(context)
            assertTrue("Official hamcore asset is missing after installation", hamcore.isFile && hamcore.length() > 0L)

            // Install both callback gates before any process-global native
            // initialization. This is the required ownership order: no Cedar or
            // Mayaqua worker may create an outbound socket before protection exists.
            assertTrue("Native socket callback installation failed", protector.install(service))
            socketInstalled = true
            assertTrue("Native DNS callback installation failed", dnsResolver.install())
            dnsInstalled = true
            Log.i(TAG, "LIFECYCLE_CASE_6_CALLBACKS_INSTALLED_BEFORE_NATIVE_INIT")

            // Run every lifecycle/CFG smoke initialization only after the
            // socket and DNS callback gates are installed. Keep this matrix
            // inside the same test so JUnit method ordering cannot initialize
            // Mayaqua before the process-global protection hooks exist.
            runOfflineRuntimeLifecycleMatrix(context)

            SeNative.nativeSetPaths(hamcore.absolutePath, context.cacheDir.absolutePath)
            // Arm cleanup before entering any process-global native initializer.
            initAttempted = true
            SeNative.nativeInitMayaqua()
            SeNative.nativeInitCedar()
            SeNative.nativeCreateCedar()
            Log.i(TAG, "LIFECYCLE_CASE_6_NATIVE_INIT_PASS")

            // Exercise the real NewTcpPair() implementation used by RUDPInitSock:
            // listener bind, protected 127.0.0.1 connect, accept, and pair teardown.
            // Unlike the port-1 probe below, this requires a live local listener.
            val tcpPairBaseline = service.socketCallbackCount()
            Log.i(TAG, "LIFECYCLE_CASE_6_TCP_PAIR_BEGIN")
            assertTrue(
                "Mayaqua NewTcpPair failed with the Android socket-protection callback installed",
                protector.runNativeTcpPairProbe()
            )
            val tcpPairCallbacks = service.socketCallbackCount() - tcpPairBaseline
            assertTrue(
                "NewTcpPair's outbound loopback connect did not reach the JNI socket-protection callback",
                tcpPairCallbacks > 0
            )
            Log.i(TAG, "LIFECYCLE_CASE_6_TCP_PAIR_PASS callbacks=$tcpPairCallbacks")

            // First exercise the exact Mayaqua BindConnectTimeoutIPv4 path
            // independently of Cedar Session scheduling. This distinguishes a
            // missing/bypassed Network.c hook from a Session that never dials.
            val directTcpBaseline = service.socketCallbackCount()
            Log.i(TAG, "LIFECYCLE_CASE_6_TCP_HOOK_DIRECT_BEGIN")
            assertTrue(
                "Native Mayaqua loopback TCP probe could not run",
                protector.runNativeTcpLoopbackProbe()
            )
            val directTcpCallbacks = service.socketCallbackCount() - directTcpBaseline
            assertTrue(
                "Mayaqua BindConnectTimeoutIPv4 did not reach the JNI socket-protection callback",
                directTcpCallbacks > 0
            )
            Log.i(
                TAG,
                "LIFECYCLE_CASE_6_TCP_HOOK_DIRECT_PASS count=$directTcpCallbacks"
            )

            // Exercise an IPv6 TCP descriptor through the native/JNI callback gate.
            // The exact production IPv6 connector insertion is separately guarded
            // by the patcher's pinned-source anchor and native build.
            val tcp6Baseline = service.socketCallbackCount()
            Log.i(TAG, "LIFECYCLE_CASE_6_TCP6_HOOK_DIRECT_BEGIN")
            assertTrue("Native IPv6 TCP callback probe failed", protector.runNativeTcp6LoopbackProbe())
            val tcp6Callbacks = service.socketCallbackCount() - tcp6Baseline
            assertTrue("IPv6 TCP descriptor did not reach the JNI socket-protection callback", tcp6Callbacks > 0)
            Log.i(TAG, "LIFECYCLE_CASE_6_TCP6_HOOK_DIRECT_PASS count=$tcp6Callbacks")

            // Exercise both ephemeral UDP constructors independently. Each
            // probe uses port=0 and must reach protectAndBindSocket before bind.
            val udp4Baseline = service.socketCallbackCount()
            Log.i(TAG, "LIFECYCLE_CASE_6_UDP4_HOOK_DIRECT_BEGIN")
            assertTrue("Mayaqua UDP4 loopback probe could not run", protector.runNativeUdpLoopbackProbe(false))
            val udp4Callbacks = service.socketCallbackCount() - udp4Baseline
            assertTrue("Mayaqua NewUDP4 did not reach the JNI socket-protection callback", udp4Callbacks > 0)
            Log.i(TAG, "LIFECYCLE_CASE_6_UDP4_HOOK_DIRECT_PASS count=$udp4Callbacks")

            val udp6Baseline = service.socketCallbackCount()
            Log.i(TAG, "LIFECYCLE_CASE_6_UDP6_HOOK_DIRECT_BEGIN")
            assertTrue("Mayaqua UDP6 loopback probe could not run", protector.runNativeUdpLoopbackProbe(true))
            val udp6Callbacks = service.socketCallbackCount() - udp6Baseline
            assertTrue("Mayaqua NewUDP6 did not reach the JNI socket-protection callback", udp6Callbacks > 0)
            Log.i(TAG, "LIFECYCLE_CASE_6_UDP6_HOOK_DIRECT_PASS count=$udp6Callbacks")

            val defaults = SeNative.nativeCfgDefault("VpnM loopback Session lifecycle probe")
            val triples = SeNative.nativeCfgParse(defaults)
                ?: throw AssertionError("Official parser rejected the loopback probe defaults")
            var hostUpdated = false
            var portUpdated = false
            for (i in triples.indices step 3) {
                when (triples[i]) {
                    "AccountDatabase/Account0/ClientOption/Hostname" -> {
                        triples[i + 2] = "vpnm-loopback.invalid"
                        hostUpdated = true
                    }
                    "AccountDatabase/Account0/ClientOption/Port" -> {
                        triples[i + 2] = "1"
                        portUpdated = true
                    }
                }
            }
            assertTrue("Could not set loopback host in official CFG", hostUpdated)
            assertTrue("Could not set loopback port in official CFG", portUpdated)
            val cfg = SeNative.nativeCfgCompose(triples)
            assertTrue("Official loopback CFG composition failed", cfg.isNotBlank())

            val socketCallbackBaseline = service.socketCallbackCount()
            val dnsCallbackBaseline = dnsCallbackCount.get()
            Log.i(TAG, "LIFECYCLE_CASE_6_NATIVE_SESSION_CONNECT_BEGIN target=vpnm-loopback.invalid:1")
            handle = SeNative.nativeConnect(cfg, false)
            assertTrue("Official nativeConnect returned a null Session handle", handle != 0L)

            val deadline = SystemClock.elapsedRealtime() + 8_000L
            while ((service.socketCallbackCount() == socketCallbackBaseline ||
                    dnsCallbackCount.get() == dnsCallbackBaseline) &&
                SystemClock.elapsedRealtime() < deadline
            ) {
                SystemClock.sleep(50L)
            }
            assertTrue(
                "Cedar Session did not reach the VpnM DNS callback",
                dnsCallbackCount.get() > dnsCallbackBaseline
            )
            Log.i(
                TAG,
                "LIFECYCLE_CASE_6_DNS_CALLBACK_PASS count=${dnsCallbackCount.get() - dnsCallbackBaseline}"
            )
            assertTrue(
                "Cedar Session did not reach the VpnM socket-protection callback",
                service.socketCallbackCount() > socketCallbackBaseline
            )
            Log.i(
                TAG,
                "LIFECYCLE_CASE_6_SOCKET_CALLBACK_PASS count=${service.socketCallbackCount() - socketCallbackBaseline}"
            )
        } finally {
            // nativeDisconnect is a one-shot handle teardown. It must be
            // invoked exactly once; a failed join keeps callback admission and
            // the bound callback host alive so native workers cannot call into
            // released Java objects.
            var workersStopped = handle == 0L
            var cleanupFailure: Throwable? = null
            if (handle != 0L) {
                workersStopped = runCatching { SeNative.nativeDisconnect(handle) }
                    .onFailure { cleanupFailure = it }
                    .getOrDefault(false)
                if (workersStopped) {
                    handle = 0L
                } else if (cleanupFailure == null) {
                    cleanupFailure = AssertionError(
                        "nativeDisconnect did not confirm worker termination; retaining callback/runtime ownership"
                    )
                }
            }

            if (workersStopped) {
                // Callback gates are cleared only after every native worker
                // has joined, and before process-global Cedar/Mayaqua release.
                if (dnsInstalled) {
                    val cleared = runCatching {
                        dnsResolver.clearAfterNativeWorkersStopped()
                    }.onFailure { cleanupFailure = it }.getOrDefault(false)
                    if (cleared) dnsInstalled = false
                    else if (cleanupFailure == null) {
                        cleanupFailure = AssertionError("DNS callback lifetime barrier failed")
                    }
                }
                if (socketInstalled) {
                    val cleared = runCatching {
                        protector.clearAfterNativeWorkersStopped()
                    }.onFailure { cleanupFailure = it }.getOrDefault(false)
                    if (cleared) socketInstalled = false
                    else if (cleanupFailure == null) {
                        cleanupFailure = AssertionError("Socket callback lifetime barrier failed")
                    }
                }

                val callbacksClosed = !dnsInstalled && !socketInstalled
                if (callbacksClosed && initAttempted) {
                    val released = runCatching {
                        SeNative.nativeRelease()
                        true
                    }.onFailure { cleanupFailure = it }.getOrDefault(false)
                    if (released) initAttempted = false
                }
                if (callbacksClosed && !initAttempted) {
                    runCatching { context.unbindService(connection) }
                        .onFailure { if (cleanupFailure == null) cleanupFailure = it }
                }
            }

            if (cleanupFailure != null) {
                throw AssertionError("Fail-closed native-session teardown failed", cleanupFailure)
            }
            if (!workersStopped || dnsInstalled || socketInstalled || initAttempted) {
                throw AssertionError(
                    "Native-session teardown incomplete: workersStopped=$workersStopped " +
                        "dnsCallbackPending=$dnsInstalled socketCallbackPending=$socketInstalled " +
                        "runtimeReleasePending=$initAttempted"
                )
            }
        }

        SystemClock.sleep(250L)
        logProcThreadCensus("case6-after-native-session-stop-and-release", before)
        Log.i(TAG, "LIFECYCLE_CASE_6_NATIVE_SESSION_START_STOP_PASS")
    }

    /**
     * Linux /proc view includes native pthreads that Thread.getAllStackTraces()
     * cannot enumerate. TIDs are included so before/after sets can be compared.
     */
    private fun readProcThreads(): Map<String, String> {
        val taskDir = File("/proc/self/task")
        val entries = taskDir.listFiles()
            ?: throw AssertionError("Cannot read /proc/self/task")
        val result = entries.mapNotNull { task ->
            val comm = runCatching { File(task, "comm").readText().trim() }.getOrNull()
            if (comm == null) null else task.name to comm
        }.toMap()
        assertTrue("/proc/self/task returned no readable threads", result.isNotEmpty())
        return result
    }

    private fun logProcThreadCensus(stage: String, baseline: Map<String, String>? = null) {
        val current = readProcThreads()
        val entries = current.toSortedMap().entries.joinToString("|") { (tid, name) -> "$tid:$name" }
        val added = baseline?.let { before ->
            (current.keys - before.keys).sorted().joinToString("|") { tid -> "$tid:${current[tid]}" }
        } ?: "not-compared"
        val removed = baseline?.let { before ->
            (before.keys - current.keys).sorted().joinToString(",")
        } ?: "not-compared"
        Log.i(TAG, "PROC_THREAD_CENSUS stage=$stage total=${current.size} addedSinceBaseline=$added removedSinceBaseline=$removed entries=$entries")
    }

    private companion object {
        const val TAG = "VpnMSoftEtherHeadless"
    }
}
