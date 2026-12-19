package de.blinkt.openvpn.core;

import android.app.ActivityManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Handler;
import android.os.IBinder;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.lang.reflect.Field;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Exercises the real Android Service startId contract used by notification disconnect.
 *
 * The command Handler is deliberately blocked while DISCONNECT_VPN and a newer
 * START_SERVICE are delivered. When the queued disconnect finally calls
 * stopSelf(disconnectStartId), Android must keep the service alive because the
 * newer startId has already been accepted.
 */
@RunWith(AndroidJUnit4.class)
public class OpenVPNServiceStartIdInstrumentationTest {

    private static final int RACE_REPETITIONS = 3;

    @Test
    public void olderNotificationDisconnectMustNotStopNewerServiceStart() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        Intent bindIntent = new Intent(context, OpenVPNService.class)
                .setAction(OpenVPNService.START_SERVICE);

        CountDownLatch connected = new CountDownLatch(1);
        ServiceConnection connection = new ServiceConnection() {
            @Override
            public void onServiceConnected(ComponentName name, IBinder binder) {
                connected.countDown();
            }

            @Override
            public void onServiceDisconnected(ComponentName name) {
            }
        };

        assertTrue("Could not bind OpenVPNService",
                context.bindService(bindIntent, connection, Context.BIND_AUTO_CREATE));
        assertTrue("OpenVPNService did not bind",
                connected.await(5, TimeUnit.SECONDS));

        Handler commandHandler = findCommandHandlerFromBinder(context, bindIntent);
        CountDownLatch[] activeReleaseBlocker = {new CountDownLatch(0)};

        try {
            for (int iteration = 1; iteration <= RACE_REPETITIONS; iteration++) {
                CountDownLatch blockerEntered = new CountDownLatch(1);
                CountDownLatch releaseBlocker = new CountDownLatch(1);
                CountDownLatch queueDrained = new CountDownLatch(1);
                activeReleaseBlocker[0] = releaseBlocker;

                assertTrue("Could not enqueue command-handler blocker (iteration " + iteration + ")",
                        commandHandler.post(() -> {
                            blockerEntered.countDown();
                            try {
                                releaseBlocker.await(5, TimeUnit.SECONDS);
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                            }
                        }));
                assertTrue("Command-handler blocker did not start (iteration " + iteration + ")",
                        blockerEntered.await(5, TimeUnit.SECONDS));

                context.startService(new Intent(context, OpenVPNService.class)
                        .setAction(OpenVPNService.DISCONNECT_VPN));
                context.startService(new Intent(context, OpenVPNService.class)
                        .setAction(OpenVPNService.START_SERVICE));

                // Ensure Android delivered both onStartCommand calls before the
                // command queue is released; their work remains queued behind blocker.
                InstrumentationRegistry.getInstrumentation().waitForIdleSync();

                releaseBlocker.countDown();
                assertTrue("Queued service commands did not drain (iteration " + iteration + ")",
                        commandHandler.post(queueDrained::countDown));
                assertTrue("Command handler did not reach its barrier (iteration " + iteration + ")",
                        queueDrained.await(5, TimeUnit.SECONDS));

                // The binding is held across repetitions. A correctly handled newer
                // start remains started after the older disconnect's stopSelf(startId).
                List<ActivityManager.RunningServiceInfo> running =
                        ((ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE))
                                .getRunningServices(Integer.MAX_VALUE);
                boolean stillStarted = false;
                for (ActivityManager.RunningServiceInfo info : running) {
                    if (OpenVPNService.class.getName().equals(info.service.getClassName())) {
                        stillStarted = info.started;
                        break;
                    }
                }
                assertTrue("Older disconnect startId stopped the newer OpenVPN service start "
                        + "on repetition " + iteration + "/" + RACE_REPETITIONS, stillStarted);
            }
        } finally {
            activeReleaseBlocker[0].countDown();
            try {
                context.unbindService(connection);
            } catch (IllegalArgumentException alreadyUnbound) {
                // The binding may already have been removed by framework cleanup.
            }
            context.stopService(new Intent(context, OpenVPNService.class));
        }
    }

    @Test
    public void stopProcessTerminatesPublishedNativeChild() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        OpenVPNThread runner = new OpenVPNThread(
                null,
                new String[]{"/system/bin/sleep", "60"},
                context.getApplicationInfo().nativeLibraryDir,
                context.getCacheDir().getCanonicalPath());
        runner.setReplaceConnection();

        Field processField = OpenVPNThread.class.getDeclaredField("mProcess");
        processField.setAccessible(true);
        Thread processThread = new Thread(runner, "OpenVPNNativeStopInstrumentationTest");
        processThread.start();

        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            Process child = null;
            while (System.nanoTime() < deadline && processThread.isAlive()) {
                child = (Process) processField.get(runner);
                if (child != null)
                    break;
                Thread.sleep(25);
            }

            assertNotNull("OpenVPN child process did not publish its Process handle", child);
            runner.stopProcess();
            processThread.join(5000);

            assertTrue("OpenVPN runner did not exit after native child termination",
                    !processThread.isAlive());
            // A returned runner has completed waitFor(); exitValue() must therefore
            // be available and proves the child did not outlive its Java owner.
            child.exitValue();
        } finally {
            runner.stopProcess();
            processThread.join(5000);
        }
    }

    @Test
    public void managementSocketCanBeReboundAfterAcceptedSessionStops() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        OpenVPNService service = findServiceInstance(context);
        String socketName = context.getCacheDir().getAbsolutePath() + "/mgmtsocket";

        OpenVpnManagementThread management = new OpenVpnManagementThread(null, service);
        assertTrue("Could not bind the OpenVPN management socket",
                management.openManagementInterface(context));

        Thread readerThread = new Thread(management, "OpenVPNManagementSocketInstrumentationTest");
        LocalSocket client = new LocalSocket();
        OpenVpnManagementThread replacement = null;
        try {
            readerThread.start();
            client.connect(new LocalSocketAddress(
                    socketName, LocalSocketAddress.Namespace.FILESYSTEM));
            client.setSoTimeout(5000);
            BufferedReader greeting = new BufferedReader(new InputStreamReader(
                    client.getInputStream(), StandardCharsets.UTF_8));
            assertTrue("Management reader did not send its version greeting",
                    "version 3".equals(greeting.readLine()));

            // Stop while the management reader is blocked waiting for peer input.
            // Both the accepted socket and the filesystem listener owner must retire.
            management.stopVPN(false);
            readerThread.join(5000);
            assertTrue("Management reader remained alive after socket shutdown",
                    !readerThread.isAlive());

            replacement = new OpenVpnManagementThread(null, service);
            assertTrue("Management socket path could not be rebound after session teardown",
                    replacement.openManagementInterface(context));
        } finally {
            try {
                client.close();
            } catch (IOException ignored) {
            }
            management.stopVPN(false);
            readerThread.join(5000);
            if (replacement != null)
                replacement.stopVPN(false);
        }
    }

    private static OpenVPNService findServiceInstance(Context context) throws Exception {
        Intent bindIntent = new Intent(context, OpenVPNService.class)
                .setAction(OpenVPNService.START_SERVICE);
        final OpenVPNService[] result = new OpenVPNService[1];
        final CountDownLatch found = new CountDownLatch(1);
        ServiceConnection connection = new ServiceConnection() {
            @Override
            public void onServiceConnected(ComponentName name, IBinder binder) {
                try {
                    for (Field field : binder.getClass().getDeclaredFields()) {
                        if (OpenVPNService.class.isAssignableFrom(field.getType())) {
                            field.setAccessible(true);
                            result[0] = (OpenVPNService) field.get(binder);
                            break;
                        }
                    }
                } catch (Exception ignored) {
                    result[0] = null;
                } finally {
                    found.countDown();
                }
            }

            @Override
            public void onServiceDisconnected(ComponentName name) {
            }
        };
        if (!context.bindService(bindIntent, connection, Context.BIND_AUTO_CREATE))
            throw new AssertionError("Could not bind OpenVPNService for management socket test");
        if (!found.await(5, TimeUnit.SECONDS)) {
            context.unbindService(connection);
            throw new AssertionError("Timed out obtaining OpenVPNService instance");
        }
        context.unbindService(connection);
        assertNotNull("Could not obtain OpenVPNService instance", result[0]);
        return result[0];
    }

    private static Handler findCommandHandlerFromBinder(Context context, Intent bindIntent)
            throws Exception {
        // ServiceConnection callbacks provide only the public AIDL binder. The
        // anonymous local Stub keeps its owning service in a synthetic outer field;
        // reflect that test-only path to hold the real command Handler deterministically.
        // The test intentionally fails rather than silently testing a fake queue.
        final Handler[] result = new Handler[1];
        final CountDownLatch found = new CountDownLatch(1);
        ServiceConnection probe = new ServiceConnection() {
            @Override
            public void onServiceConnected(ComponentName name, IBinder binder) {
                try {
                    Field ownerField = null;
                    for (Field field : binder.getClass().getDeclaredFields()) {
                        if (OpenVPNService.class.isAssignableFrom(field.getType())) {
                            ownerField = field;
                            break;
                        }
                    }
                    if (ownerField != null) {
                        ownerField.setAccessible(true);
                        Object service = ownerField.get(binder);
                        Field handlerField = OpenVPNService.class.getDeclaredField("mCommandHandler");
                        handlerField.setAccessible(true);
                        result[0] = (Handler) handlerField.get(service);
                    }
                } catch (Exception ignored) {
                    result[0] = null;
                } finally {
                    found.countDown();
                }
            }

            @Override
            public void onServiceDisconnected(ComponentName name) {
            }
        };
        if (!context.bindService(bindIntent, probe, Context.BIND_AUTO_CREATE))
            throw new AssertionError("Could not bind OpenVPNService for Handler access");
        if (!found.await(5, TimeUnit.SECONDS)) {
            context.unbindService(probe);
            throw new AssertionError("Timed out obtaining OpenVPN command Handler");
        }
        context.unbindService(probe);
        assertNotNull("Could not obtain real OpenVPNService command Handler", result[0]);
        return result[0];
    }
}
