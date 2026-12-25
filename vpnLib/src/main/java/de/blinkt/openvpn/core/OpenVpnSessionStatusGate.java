package de.blinkt.openvpn.core;

import vn.unlimit.routing.SessionEventIdentity;

/**
 * Synchronized admission policy for the process-global OpenVPN status bus.
 * The caller serializes activation/publication/dispatch with its publication lock.
 */
public final class OpenVpnSessionStatusGate {
    private SessionEventIdentity activeIdentity;

    public synchronized boolean activate(SessionEventIdentity identity) {
        if (identity == null || !"openvpn".equals(identity.getEngineKey())) return false;
        activeIdentity = identity;
        return true;
    }

    public synchronized boolean retire(SessionEventIdentity identity) {
        if (!isCurrentLocked(identity)) return false;
        activeIdentity = null;
        return true;
    }

    public synchronized boolean isCurrent(SessionEventIdentity identity) {
        return isCurrentLocked(identity);
    }

    public synchronized SessionEventIdentity currentIdentity() {
        return activeIdentity;
    }

    private boolean isCurrentLocked(SessionEventIdentity identity) {
        return identity != null && activeIdentity != null && activeIdentity.equals(identity);
    }
}
