package vn.unlimit.routing;

import org.junit.Test;

import static org.junit.Assert.*;

public class SessionEventIdentityTest {
    @Test public void sameSessionIdentityIsEqual() {
        SessionEventIdentity a = new SessionEventIdentity("openvpn", "owner-A", 7L);
        SessionEventIdentity b = new SessionEventIdentity("openvpn", "owner-A", 7L);
        assertEquals(a, b);
        assertEquals(a.hashCode(), b.hashCode());
    }

    @Test public void replacementOwnerIsDifferentEvenOnSameEngine() {
        SessionEventIdentity a = new SessionEventIdentity("openvpn", "owner-A", 7L);
        SessionEventIdentity b = new SessionEventIdentity("openvpn", "owner-B", 8L);
        assertNotEquals(a, b);
    }

    @Test public void generationPreventsTokenReuseFromAliasing() {
        SessionEventIdentity a = new SessionEventIdentity("sstp", "reused-token", 10L);
        SessionEventIdentity b = new SessionEventIdentity("sstp", "reused-token", 11L);
        assertNotEquals(a, b);
    }

    @Test(expected = IllegalArgumentException.class)
    public void blankOwnerIsRejected() {
        new SessionEventIdentity("softether", "  ", 1L);
    }

    @Test(expected = IllegalArgumentException.class)
    public void nonPositiveGenerationIsRejected() {
        new SessionEventIdentity("softether", "owner-A", 0L);
    }
}
