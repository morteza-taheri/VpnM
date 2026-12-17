package de.blinkt.openvpn.core;

import org.junit.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class OpenVPNServiceProcessThreadTest {

    
    @Test
    public void managementExitOnlyMatchesTheExactActiveSession() {
        OpenVPNManagement first = (OpenVPNManagement) java.lang.reflect.Proxy.newProxyInstance(
                OpenVPNManagement.class.getClassLoader(),
                new Class<?>[]{OpenVPNManagement.class},
                (proxy, method, args) -> null);
        OpenVPNManagement second = (OpenVPNManagement) java.lang.reflect.Proxy.newProxyInstance(
                OpenVPNManagement.class.getClassLoader(),
                new Class<?>[]{OpenVPNManagement.class},
                (proxy, method, args) -> null);

        assertTrue(OpenVPNService.isManagementSessionCurrent(first, first));
        assertFalse(OpenVPNService.isManagementSessionCurrent(first, second));
        assertFalse(OpenVPNService.isManagementSessionCurrent(first, null));
        assertFalse(OpenVPNService.isManagementSessionCurrent(null, first));
    }


    @Test
    public void openVpn3StartupRequiresAnInitializedManagementRunner() {
        assertFalse(OpenVPNService.isManagementRunnerAvailable(true, null));
        assertTrue(OpenVPNService.isManagementRunnerAvailable(true, createManagementStub()));
        assertTrue(OpenVPNService.isManagementRunnerAvailable(false, null));
    }

    private static OpenVPNManagement createManagementStub() {
        return (OpenVPNManagement) java.lang.reflect.Proxy.newProxyInstance(
                OpenVPNManagement.class.getClassLoader(),
                new Class<?>[]{OpenVPNManagement.class},
                (proxy, method, args) -> null);
    }

    @Test
    public void openVpn3CompletionMustComeFromTheActiveProcessRunnerThread() {
        Thread activeRunner = new Thread();
        Thread retiredRunner = new Thread();

        assertTrue(OpenVPNService.isProcessRunnerCurrent(activeRunner, activeRunner));
        assertFalse(OpenVPNService.isProcessRunnerCurrent(activeRunner, retiredRunner));
        assertFalse(OpenVPNService.isProcessRunnerCurrent(activeRunner, null));
        assertFalse(OpenVPNService.isProcessRunnerCurrent(null, activeRunner));
    }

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
