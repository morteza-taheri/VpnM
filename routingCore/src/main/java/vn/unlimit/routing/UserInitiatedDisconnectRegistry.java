package vn.unlimit.routing;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * One-shot, owner-scoped signal that a VPN session was stopped by an explicit
 * user action (for example, the Disconnect action in its foreground
 * notification). Auto Mode consumes this signal instead of treating that
 * terminal event as an unexpected tunnel loss.
 *
 * The registry lives in routingCore because all VPN service modules and the
 * app-side tunnel watcher share this module. A short TTL prevents stale
 * markers from accumulating if a service exits without publishing a terminal
 * event. Tokens are unique per session, so the marker cannot affect a
 * replacement session.
 */
public final class UserInitiatedDisconnectRegistry {
    public static final String EXTRA_USER_INITIATED_DISCONNECT =
            "vn.unlimit.routing.extra.USER_INITIATED_DISCONNECT";

    private static final long MARKER_TTL_NANOS = 60_000_000_000L;
    private static final ConcurrentHashMap<String, Long> MARKERS =
            new ConcurrentHashMap<>();

    private UserInitiatedDisconnectRegistry() {
    }

    public static void mark(String ownerToken) {
        String token = normalize(ownerToken);
        if (token == null) return;

        long now = System.nanoTime();
        pruneExpired(now);
        MARKERS.put(token, now + MARKER_TTL_NANOS);
    }

    /** Consumes the marker exactly once and only for the matching session owner. */
    public static boolean consume(String ownerToken) {
        String token = normalize(ownerToken);
        if (token == null) return false;

        Long expiresAt = MARKERS.remove(token);
        return expiresAt != null && expiresAt - System.nanoTime() >= 0L;
    }

    private static String normalize(String ownerToken) {
        if (ownerToken == null) return null;
        String token = ownerToken.trim();
        return token.isEmpty() ? null : token;
    }

    private static void pruneExpired(long now) {
        for (Map.Entry<String, Long> entry : MARKERS.entrySet()) {
            if (entry.getValue() - now < 0L) {
                MARKERS.remove(entry.getKey(), entry.getValue());
            }
        }
    }

    static void clearForTests() {
        MARKERS.clear();
    }
}
