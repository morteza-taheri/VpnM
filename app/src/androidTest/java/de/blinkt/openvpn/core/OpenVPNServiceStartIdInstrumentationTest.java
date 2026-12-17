package de.blinkt.openvpn.core;

import android.app.ActivityManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.lang.reflect.Field;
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

    @Test
    public void olderNotificationDisconnectMustNotStopNewerServiceStart() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        Intent bindIntent = new Intent(context, OpenVPNService.class)
                .setAction(OpenVPNService.START_SERVICE);

        CountDownLatch connected = new CountDownLatch(1);
        CountDownLatch disconnected = new CountDownLatch(1);
        ServiceConnection connection = new ServiceConnection() {
            @Override
            public void onServiceConnected(ComponentName name, IBinder binder) {
                connected.countDown();
            }

            @Override
            public void onServiceDisconnected(ComponentName name) {
                disconnected.countDown();
            }
        };

        assertTrue("Could not bind OpenVPNService",
                context.bindService(bindIntent, connection, Context.BIND_AUTO_CREATE));
        assertTrue("OpenVPNService did not bind",
                connected.await(5, TimeUnit.SECONDS));

        Handler commandHandler = findCommandHandlerFromBinder(context, bindIntent);
        CountDownLatch blockerEntered = new CountDownLatch(1);
        CountDownLatch releaseBlocker = new CountDownLatch(1);
        CountDownLatch queueDrained = new CountDownLatch(1);

        try {
            assertTrue("Could not enqueue command-handler blocker", commandHandler.post(() -> {
                blockerEntered.countDown();
                try {
                    releaseBlocker.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }));
            assertTrue("Command-handler blocker did not start",
                    blockerEntered.await(5, TimeUnit.SECONDS));

            context.startService(new Intent(context, OpenVPNService.class)
                    .setAction(OpenVPNService.DISCONNECT_VPN));
            context.startService(new Intent(context, OpenVPNService.class)
                    .setAction(OpenVPNService.START_SERVICE));

            // Ensure Android delivered both onStartCommand calls before the
            // command queue is released; their work remains queued behind blocker.
            InstrumentationRegistry.getInstrumentation().waitForIdleSync();

            releaseBlocker.countDown();
            assertTrue("Queued service commands did not drain",
                    commandHandler.post(queueDrained::countDown));
            assertTrue("Command handler did not reach its barrier",
                    queueDrained.await(5, TimeUnit.SECONDS));

            // Drop the binding: a correctly handled newer start remains a started
            // service. If the old disconnect incorrectly stopped it, it disappears.
            context.unbindService(connection);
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
            assertTrue("Older disconnect startId stopped the newer OpenVPN service start",
                    stillStarted);
        } finally {
            releaseBlocker.countDown();
            try {
                context.unbindService(connection);
            } catch (IllegalArgumentException alreadyUnbound) {
                // The test unbound explicitly after checking the started state.
            }
            context.stopService(new Intent(context, OpenVPNService.class));
        }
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
