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
    public void lateSessionAEventsCannotChangeSnapshotAfterBActivation() {
        OpenVpnSessionStatusGate<String> gate = new OpenVpnSessionStatusGate<>();
        SessionEventIdentity a = identity("owner-a", 1);
        SessionEventIdentity b = identity("owner-b", 2);

        Assert.assertTrue(gate.activate(a, "A:CONNECTING"));
        Assert.assertTrue(gate.publish(a, "A:CONNECTED"));
        Assert.assertTrue(gate.activate(b, "B:CONNECTING"));

        Assert.assertFalse(gate.publish(a, "A:LATE_DISCONNECTED"));
        Assert.assertEquals(b, gate.getSnapshot().getIdentity());
        Assert.assertEquals("B:CONNECTING", gate.getSnapshot().getValue());

        // A listener registered after the late event reads the same B snapshot.
        OpenVpnSessionStatusGate.Snapshot<String> replay = gate.getSnapshot();
        Assert.assertEquals(b, replay.getIdentity());
        Assert.assertEquals("B:CONNECTING", replay.getValue());
    }

    @Test
    public void currentSessionBEventsArePublished() {
        OpenVpnSessionStatusGate<String> gate = new OpenVpnSessionStatusGate<>();
        SessionEventIdentity b = identity("owner-b", 2);

        Assert.assertTrue(gate.activate(b, "B:CONNECTING"));
        Assert.assertTrue(gate.publish(b, "B:CONNECTED"));
        Assert.assertEquals("B:CONNECTED", gate.getSnapshot().getValue());
    }

    @Test
    public void retiringAAfterReplacementCannotRetireB() {
        OpenVpnSessionStatusGate<String> gate = new OpenVpnSessionStatusGate<>();
        SessionEventIdentity a = identity("owner-a", 1);
        SessionEventIdentity b = identity("owner-b", 2);

        Assert.assertTrue(gate.activate(a, "A"));
        Assert.assertTrue(gate.activate(b, "B"));
        Assert.assertFalse(gate.retire(a));
        Assert.assertTrue(gate.isCurrent(b));
        Assert.assertEquals("B", gate.getSnapshot().getValue());
    }


    @Test
    public void concurrentLatePublicationCannotOverwriteReplacementSnapshot() throws Exception {
        for (int iteration = 0; iteration < 100; iteration++) {
            OpenVpnSessionStatusGate<String> gate = new OpenVpnSessionStatusGate<>();
            SessionEventIdentity a = identity("owner-a", 1);
            SessionEventIdentity b = identity("owner-b", 2);
            Assert.assertTrue(gate.activate(a, "A"));
            CountDownLatch start = new CountDownLatch(1);

            Thread latePublisher = new Thread(() -> {
                await(start);
                gate.publish(a, "A:LATE");
            });
            Thread replacement = new Thread(() -> {
                await(start);
                gate.activate(b, "B:CONNECTING");
            });

            latePublisher.start();
            replacement.start();
            start.countDown();
            latePublisher.join();
            replacement.join();

            Assert.assertEquals(b, gate.getSnapshot().getIdentity());
            Assert.assertEquals("B:CONNECTING", gate.getSnapshot().getValue());
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted while coordinating status race test", interrupted);
        }
    }

    @Test
    public void identitylessAndForeignEngineEventsAreRejected() {
        OpenVpnSessionStatusGate<String> gate = new OpenVpnSessionStatusGate<>();
        SessionEventIdentity b = identity("owner-b", 2);
        SessionEventIdentity otherEngine = new SessionEventIdentity("sstp", "owner-s", 1);

        Assert.assertTrue(gate.activate(b, "B"));
        Assert.assertFalse(gate.publish(null, "unowned"));
        Assert.assertFalse(gate.activate(otherEngine, "SSTP"));
        Assert.assertEquals("B", gate.getSnapshot().getValue());
    }
}
