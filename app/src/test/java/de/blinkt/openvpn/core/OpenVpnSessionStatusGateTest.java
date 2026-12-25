package de.blinkt.openvpn.core;

import org.junit.Assert;
import org.junit.Test;

import java.util.concurrent.CountDownLatch;

import vn.unlimit.routing.SessionEventIdentity;

public class OpenVpnSessionStatusGateTest {
    private SessionEventIdentity identity(String owner, long generation) {
        return new SessionEventIdentity("openvpn", owner, generation);
    }

    @Test
    public void staleAEventsAndRetirementCannotAffectReplacementB() {
        OpenVpnSessionStatusGate<Boolean> gate = new OpenVpnSessionStatusGate<>();
        SessionEventIdentity a = identity("owner-a", 1);
        SessionEventIdentity b = identity("owner-b", 2);

        Assert.assertTrue(gate.activate(a, Boolean.TRUE));
        Assert.assertTrue(gate.activate(b, Boolean.TRUE));
        Assert.assertFalse(gate.isCurrent(a));
        Assert.assertFalse(gate.publish(a, Boolean.FALSE));
        Assert.assertFalse(gate.retire(a));
        Assert.assertTrue(gate.isCurrent(b));
        Assert.assertEquals(b, gate.currentIdentity());
    }

    @Test
    public void rejectsNullAndForeignEngineIdentities() {
        OpenVpnSessionStatusGate<Boolean> gate = new OpenVpnSessionStatusGate<>();
        Assert.assertFalse(gate.activate(null, Boolean.TRUE));
        Assert.assertFalse(gate.activate(new SessionEventIdentity("sstp", "owner-s", 1), Boolean.TRUE));
        Assert.assertNull(gate.currentIdentity());
        Assert.assertFalse(gate.isCurrent(null));
    }

    @Test
    public void matchingRetirementClearsOnlyCurrentSession() {
        OpenVpnSessionStatusGate<Boolean> gate = new OpenVpnSessionStatusGate<>();
        SessionEventIdentity a = identity("owner-a", 1);
        Assert.assertTrue(gate.activate(a, Boolean.TRUE));
        Assert.assertTrue(gate.retire(a));
        Assert.assertNull(gate.currentIdentity());
        Assert.assertFalse(gate.retire(a));
    }

    @Test
    public void concurrentLateAEventCannotReplaceB() throws Exception {
        for (int iteration = 0; iteration < 100; iteration++) {
            OpenVpnSessionStatusGate<Boolean> gate = new OpenVpnSessionStatusGate<>();
            SessionEventIdentity a = identity("owner-a", 1);
            SessionEventIdentity b = identity("owner-b", 2);
            Assert.assertTrue(gate.activate(a, Boolean.TRUE));
            CountDownLatch start = new CountDownLatch(1);
            Thread stale = new Thread(() -> {
                await(start);
                gate.isCurrent(a);
                gate.publish(a, Boolean.FALSE);
                gate.retire(a);
            });
            Thread replacement = new Thread(() -> {
                await(start);
                gate.activate(b, Boolean.TRUE);
                gate.publish(b, Boolean.TRUE);
            });
            stale.start();
            replacement.start();
            start.countDown();
            stale.join();
            replacement.join();
            Assert.assertEquals(b, gate.currentIdentity());
            Assert.assertEquals(Boolean.TRUE, gate.getSnapshot().getValue());
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted while coordinating session race test", interrupted);
        }
    }
}
