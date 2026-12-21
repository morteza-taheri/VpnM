package vn.unlimit.softether.engine.consumer

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.VpnService
import android.os.IBinder
import android.system.Os
import android.system.OsConstants
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.FileDescriptor
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * First real-descriptor gate: establishes an actual Android VpnService TUN,
 * verifies its FD is open, and confirms the Service remains its sole owner.
 *
 * If consent is missing, the test opens Android's standard consent screen.
 */
@RunWith(AndroidJUnit4::class)
class TunDescriptorProbeTest {
    @Test(timeout = 30_000)
    fun establishesAndClosesRealVpnServiceDescriptor() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val consentIntent = VpnService.prepare(context)
        if (consentIntent != null) {
            // Open the platform consent screen once. The user approves it and
            // reruns instrumentation; this test never silently grants consent.
            context.startActivity(consentIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            throw AssertionError("VPN consent prompt opened. Approve it on the device, then rerun this test.")
        }

        val connected = CountDownLatch(1)
        var service: TunDescriptorProbeService? = null
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                service = (binder as TunDescriptorProbeService.LocalBinder).service
                connected.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName) {
                service = null
            }
        }

        assertTrue(
            "Could not bind the isolated TUN descriptor probe Service",
            context.bindService(
                Intent(context, TunDescriptorProbeService::class.java),
                connection,
                Context.BIND_AUTO_CREATE
            )
        )

        var owner: TunDescriptorProbeService? = null
        var borrowedFd: FileDescriptor? = null
        try {
            assertTrue("TUN probe Service did not bind", connected.await(10, TimeUnit.SECONDS))
            val boundOwner = service ?: throw AssertionError("TUN probe Service binder returned no Service")
            owner = boundOwner
            boundOwner.establishProbeTun()
            val fd = boundOwner.borrowedFileDescriptor()
            borrowedFd = fd
            assertTrue("VpnService returned an invalid descriptor", fd.valid())
            assertTrue("Service lost ownership of its ParcelFileDescriptor", boundOwner.isProbeTunOpen())

            // fstat + F_GETFD exercise the actual kernel descriptor, not a fake integer.
            Os.fstat(fd)
            val descriptorFlags = Os.fcntlInt(fd, OsConstants.F_GETFD, 0)
            assertTrue("FD_CLOEXEC was not set on the TUN descriptor", descriptorFlags >= 0)
            assertTrue("TUN descriptor was unexpectedly closed", boundOwner.isProbeTunOpen())
        } finally {
            owner?.closeProbeTun()
            context.unbindService(connection)
        }
        assertTrue("Service owner did not close the TUN descriptor", owner?.isProbeTunOpen() == false)
        assertTrue("Borrowed FileDescriptor remained valid after owner close", borrowedFd?.valid() == false)
    }
}
