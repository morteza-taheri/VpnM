package de.blinkt.openvpn.core;

/** Pure owner-token policy for OpenVPN service stop requests. */
public final class OpenVpnSessionOwnerPolicy {
    private String owner;

    public OpenVpnSessionOwnerPolicy(String initialOwner) {
        owner = initialOwner == null || initialOwner.trim().isEmpty() ? null : initialOwner;
    }

    public synchronized String currentOwner() {
        return owner;
    }

    public synchronized boolean admit(String newOwner, boolean admissionAccepted) {
        if (!admissionAccepted || newOwner == null || newOwner.trim().isEmpty()) return false;
        owner = newOwner;
        return true;
    }

    public synchronized boolean owns(String expectedOwner) {
        return expectedOwner != null && !expectedOwner.trim().isEmpty()
                && expectedOwner.equals(owner);
    }

    public synchronized boolean clearIfOwner(String expectedOwner) {
        if (!owns(expectedOwner)) return false;
        owner = null;
        return true;
    }
}
