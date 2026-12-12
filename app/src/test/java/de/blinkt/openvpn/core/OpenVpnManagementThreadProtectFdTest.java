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
}
