package dev.cooldown.engine;

/**
 * Common interface implemented by all rate-limiting algorithms.
 *
 * <p>Timestamps are passed explicitly in integer milliseconds so all algorithms
 * remain pure, deterministic, and easy to test without sleeping. Only the HTTP
 * layer reads the system clock.
 */
public interface RateLimiter {

    /**
     * Evaluates a single request for the given client at the specified timestamp (ms).
     */
    Decision allow(String clientId, long timestampMs);

    /**
     * Evaluates a single request and returns full metadata for API/UI telemetry.
     */
    RateLimitCheckResult check(String clientId, long timestampMs);

    String algorithmId();

    boolean resetClient(String clientId);

    void resetAll();

    MemoryStats getMemoryStats();
}
