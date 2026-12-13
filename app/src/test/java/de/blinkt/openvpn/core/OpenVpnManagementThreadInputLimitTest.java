package de.blinkt.openvpn.core;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class OpenVpnManagementThreadInputLimitTest {

    @Test
    public void acceptsManagementLineAtConfiguredLimit() {
        assertTrue(OpenVpnManagementThread.isManagementLineLengthAllowed(
                OpenVpnManagementThread.MAX_MANAGEMENT_LINE_LENGTH));
    }

    @Test
    public void rejectsManagementLineAboveConfiguredLimit() {
        assertFalse(OpenVpnManagementThread.isManagementLineLengthAllowed(
                OpenVpnManagementThread.MAX_MANAGEMENT_LINE_LENGTH + 1));
    }

    @Test
    public void rejectsNegativeLength() {
        assertFalse(OpenVpnManagementThread.isManagementLineLengthAllowed(-1));
    }
}
