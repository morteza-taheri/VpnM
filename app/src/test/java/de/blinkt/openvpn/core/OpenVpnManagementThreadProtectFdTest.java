package de.blinkt.openvpn.core;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class OpenVpnManagementThreadProtectFdTest {

    @Test
    public void successfulSocketProtectionAcknowledgesNeedOk() {
        assertEquals("ok", OpenVpnManagementThread.protectFdNeedOkStatus(true));
    }

    @Test
    public void failedSocketProtectionCancelsNeedOk() {
        assertEquals("cancel", OpenVpnManagementThread.protectFdNeedOkStatus(false));
    }

    @Test
    public void pendingDescriptorQueueAcceptsKernelLimit() {
        assertEquals(true, OpenVpnManagementThread.isPendingFileDescriptorCountAllowed(0,
                OpenVpnManagementThread.MAX_PENDING_MANAGEMENT_FDS));
    }

    @Test
    public void pendingDescriptorQueueRejectsOverflow() {
        assertEquals(false, OpenVpnManagementThread.isPendingFileDescriptorCountAllowed(
                OpenVpnManagementThread.MAX_PENDING_MANAGEMENT_FDS, 1));
    }

    @Test
    public void pendingDescriptorQueueRejectsNegativeCounts() {
        assertEquals(false, OpenVpnManagementThread.isPendingFileDescriptorCountAllowed(-1, 0));
        assertEquals(false, OpenVpnManagementThread.isPendingFileDescriptorCountAllowed(0, -1));
    }
}
