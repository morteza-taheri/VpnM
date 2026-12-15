package de.blinkt.openvpn.core;

import org.junit.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class OpenVPNServiceProcessThreadTest {

    @Test
    public void nullAndTerminatedThreadsAreNotAlive() {
        assertFalse(OpenVPNService.isProcessThreadAlive(null));
        assertFalse(OpenVPNService.isProcessThreadAlive(new Thread()));
    }

    @Test
    public void runningThreadRemainsVisibleUntilItActuallyExits() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread processThread = new Thread(() -> {
            started.countDown();
            try {
                release.await();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }, "process-thread-liveness-test");

        processThread.start();
        try {
            assertTrue("test thread did not start", started.await(2, TimeUnit.SECONDS));
            assertTrue(OpenVPNService.isProcessThreadAlive(processThread));
        } finally {
            release.countDown();
            processThread.join(2000);
        }
        assertFalse(OpenVPNService.isProcessThreadAlive(processThread));
    }
}
