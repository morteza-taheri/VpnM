package de.blinkt.openvpn.core;

import vn.unlimit.routing.SessionEventIdentity;

/**
 * Synchronized admission gate for the process-global OpenVPN status snapshot.
 * A session's events are accepted only while its exact immutable identity is
 * active. Retiring an older identity can never clear a replacement session.
 */
public final class OpenVpnSessionStatusGate<T> {
    public static final class Snapshot<T> {
        private final SessionEventIdentity identity;
        private final T value;

        private Snapshot(SessionEventIdentity identity, T value) {
            this.identity = identity;
            this.value = value;
        }

        public SessionEventIdentity getIdentity() { return identity; }
        public T getValue() { return value; }
    }

    private SessionEventIdentity activeIdentity;
    private Snapshot<T> snapshot;

    public synchronized boolean activate(SessionEventIdentity identity, T initialValue) {
        if (identity == null || !"openvpn".equals(identity.getEngineKey())) return false;
        activeIdentity = identity;
        snapshot = new Snapshot<>(identity, initialValue);
        return true;
    }

    public synchronized boolean publish(SessionEventIdentity identity, T value) {
        if (!isCurrentLocked(identity)) return false;
        snapshot = new Snapshot<>(identity, value);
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

    public synchronized Snapshot<T> getSnapshot() {
        return snapshot;
    }

    private boolean isCurrentLocked(SessionEventIdentity identity) {
        return identity != null && activeIdentity != null && activeIdentity.equals(identity);
    }
}
