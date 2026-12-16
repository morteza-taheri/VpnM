package de.blinkt.openvpn.core;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class OpenVpnManagementThreadInputLimitTest {

    @Test
    public void stopsParsingBufferedCommandsAfterSessionShutdown() {
        assertFalse(OpenVpnManagementThread.shouldContinueManagementInput(true));
    }

    @Test
    public void continuesParsingWhileSessionIsActive() {
        assertTrue(OpenVpnManagementThread.shouldContinueManagementInput(false));
    }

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
    public void acceptsTrailingCrWhenCrlfIsSplitAtExactLimit() {
        String partial = repeat('x', OpenVpnManagementThread.MAX_MANAGEMENT_LINE_LENGTH) + "\r";
        assertTrue(OpenVpnManagementThread.isManagementPartialLineLengthAllowed(partial));
    }

    @Test
    public void rejectsNonCrCharacterBeyondManagementLineLimit() {
        String partial = repeat('x', OpenVpnManagementThread.MAX_MANAGEMENT_LINE_LENGTH) + "x";
        assertFalse(OpenVpnManagementThread.isManagementPartialLineLengthAllowed(partial));
    }

    @Test
    public void rejectsMoreThanOneCharacterBeyondLimitEvenWhenEndingInCr() {
        String partial = repeat('x', OpenVpnManagementThread.MAX_MANAGEMENT_LINE_LENGTH) + "x\r";
        assertFalse(OpenVpnManagementThread.isManagementPartialLineLengthAllowed(partial));
    }

    @Test
    public void acceptsPartialInputAtConfiguredLimit() {
        String partial = repeat('x', OpenVpnManagementThread.MAX_MANAGEMENT_LINE_LENGTH);
        assertTrue(OpenVpnManagementThread.isManagementPartialLineLengthAllowed(partial));
    }

    private static String repeat(char value, int count) {
        StringBuilder result = new StringBuilder(count);
        for (int i = 0; i < count; i++)
            result.append(value);
        return result.toString();
    }

    @Test
    public void rejectsNegativeLength() {
        assertFalse(OpenVpnManagementThread.isManagementLineLengthAllowed(-1));
    }
}
