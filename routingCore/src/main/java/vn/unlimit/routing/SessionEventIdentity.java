package vn.unlimit.routing;

import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Immutable identity of one concrete VPN service session.
 *
 * <p>This value must be captured by the session that creates a callback and
 * carried unchanged until delivery. Consumers must never reconstruct it by
 * reading a service's current owner after a callback has been queued.</p>
 *
 * <p>{@code ownerToken} distinguishes admitted owners; {@code generation}
 * distinguishes successive lifetimes even if a token is accidentally reused.
 * Generations are allocated per engine from a process-wide monotonic counter,
 * so destroying and recreating an Android service object cannot reset ordering.
 * The engine key is stable and independent of UI/protocol display names.</p>
 */
public final class SessionEventIdentity {
    private static final ConcurrentHashMap<String, AtomicLong> ENGINE_GENERATIONS =
            new ConcurrentHashMap<>();

    /** Allocate a process-monotonic generation for a new service session. */
    public static long nextGeneration(String engineKey) {
        String key = requireNonBlank(engineKey, "engineKey");
        return ENGINE_GENERATIONS.computeIfAbsent(key, ignored -> new AtomicLong(0L)).incrementAndGet();
    }

    private final String engineKey;
    private final String ownerToken;
    private final long generation;

    public SessionEventIdentity(String engineKey, String ownerToken, long generation) {
        this.engineKey = requireNonBlank(engineKey, "engineKey");
        this.ownerToken = requireNonBlank(ownerToken, "ownerToken");
        if (generation <= 0L) {
            throw new IllegalArgumentException("generation must be positive");
        }
        this.generation = generation;
    }

    private static String requireNonBlank(String value, String name) {
        if (value == null || value.trim().isEmpty()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
        return value;
    }

    public String getEngineKey() {
        return engineKey;
    }

    public String getOwnerToken() {
        return ownerToken;
    }

    public long getGeneration() {
        return generation;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) return true;
        if (!(other instanceof SessionEventIdentity)) return false;
        SessionEventIdentity that = (SessionEventIdentity) other;
        return generation == that.generation
                && engineKey.equals(that.engineKey)
                && ownerToken.equals(that.ownerToken);
    }

    @Override
    public int hashCode() {
        return Objects.hash(engineKey, ownerToken, generation);
    }

    @Override
    public String toString() {
        return "SessionEventIdentity{engineKey='" + engineKey
                + "', generation=" + generation + "}";
    }
}
