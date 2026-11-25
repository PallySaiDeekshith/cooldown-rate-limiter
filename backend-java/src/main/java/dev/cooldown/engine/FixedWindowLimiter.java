package dev.cooldown.engine;

import java.util.concurrent.ConcurrentHashMap;

/**
 * Fixed Window Counter rate limiter — O(1) time, O(1) space per client.
 *
 * <p>Thread safety: {@link ConcurrentHashMap} makes client lookups/creations lock-free
 * across different players, and {@code synchronized (state)} makes each individual
 * player's read-modify-write window check atomic so concurrent requests from the
 * same player cannot race past the limit. Different players never block each other.
 *
 * <p>Timestamps are passed explicitly into {@link #allow(String, long)}; this class
 * never reads the system clock.
 */
public final class FixedWindowLimiter implements RateLimiter {
    public static final String ALGORITHM_ID = "fixed-window";

    private static final class ClientState {
        int count;
        long windowStartMs;

        ClientState(long windowStartMs) {
            this.windowStartMs = windowStartMs;
            this.count = 0;
        }
    }

    private final int limit;
    private final long windowMs;
    private final ConcurrentHashMap<String, ClientState> clients = new ConcurrentHashMap<>();

    public FixedWindowLimiter(int limit, long windowMs) {
        Validation.validateWindowConfig(limit, windowMs);
        this.limit = limit;
        this.windowMs = windowMs;
    }

    @Override
    public Decision allow(String clientId, long timestampMs) {
        return check(clientId, timestampMs).decision();
    }

    @Override
    public RateLimitCheckResult check(String clientId, long timestampMs) {
        Validation.assertValidClientId(clientId);
        Validation.assertTimestampMs(timestampMs);

        long alignedWindowStart = Math.floorDiv(timestampMs, windowMs) * windowMs;
        ClientState state = clients.computeIfAbsent(clientId, k -> new ClientState(alignedWindowStart));

        synchronized (state) {
            if (alignedWindowStart > state.windowStartMs) {
                state.windowStartMs = alignedWindowStart;
                state.count = 0;
            }
            // If alignedWindowStart < state.windowStartMs (backwards clock skew),
            // retain the newer active window to avoid resetting limits via rollback.

            long resetAtMs = state.windowStartMs + windowMs;
            if (state.count < limit) {
                state.count += 1;
                int remaining = Math.max(0, limit - state.count);
                return new RateLimitCheckResult(
                        new Decision(true, remaining, limit, 0L),
                        ALGORITHM_ID,
                        clientId,
                        timestampMs,
                        resetAtMs,
                        null,
                        state.windowStartMs,
                        null
                );
            }

            long retryAfterMs = Math.max(1L, resetAtMs - timestampMs);
            return new RateLimitCheckResult(
                    new Decision(false, 0, limit, retryAfterMs),
                    ALGORITHM_ID,
                    clientId,
                    timestampMs,
                    resetAtMs,
                    null,
                    state.windowStartMs,
                    null
            );
        }
    }

    @Override
    public String algorithmId() {
        return ALGORITHM_ID;
    }

    @Override
    public boolean resetClient(String clientId) {
        return clients.remove(clientId) != null;
    }

    @Override
    public void resetAll() {
        clients.clear();
    }

    @Override
    public MemoryStats getMemoryStats() {
        int tracked = clients.size();
        return new MemoryStats(tracked, tracked, tracked == 0 ? 0.0 : 1.0);
    }
}
