package dev.cooldown.engine;

import java.util.concurrent.ConcurrentHashMap;

/**
 * Sliding Window Counter rate limiter (approximation of a true sliding window).
 * O(1) time, O(1) space per client.
 *
 * <p>Evaluates {@code previousCount * (1 - elapsedFraction) + currentCount + 1 <= limit}
 * using exact {@code long} integer multiplication so floating-point error never flips
 * a boundary decision.
 *
 * <p>Thread safety: {@link ConcurrentHashMap} isolates players for concurrent access;
 * {@code synchronized (state)} serializes window rollovers and counter updates only
 * for the same player so parallel bursts cannot bypass the limit.
 */
public final class SlidingWindowLimiter implements RateLimiter {
    public static final String ALGORITHM_ID = "sliding-window-counter";

    private static final class ClientState {
        long currentWindowStartMs;
        int currentCount;
        int previousCount;

        ClientState(long windowStartMs) {
            this.currentWindowStartMs = windowStartMs;
            this.currentCount = 0;
            this.previousCount = 0;
        }
    }

    private final int limit;
    private final long windowMs;
    private final ConcurrentHashMap<String, ClientState> clients = new ConcurrentHashMap<>();

    public SlidingWindowLimiter(int limit, long windowMs) {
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
            if (alignedWindowStart > state.currentWindowStartMs) {
                long windowsPassed = (alignedWindowStart - state.currentWindowStartMs) / windowMs;
                if (windowsPassed == 1L) {
                    state.previousCount = state.currentCount;
                } else {
                    // More than one full window passed with no requests: previous window is empty.
                    state.previousCount = 0;
                }
                state.currentCount = 0;
                state.currentWindowStartMs = alignedWindowStart;
            }

            long elapsedInWindow = Math.min(windowMs, Math.max(0L, timestampMs - state.currentWindowStartMs));
            long remainingWeightMs = windowMs - elapsedInWindow;
            long resetAtMs = state.currentWindowStartMs + windowMs;

            // Exact integer form of:
            //   previousCount * (1 - elapsedInWindow / windowMs) + (currentCount + 1) <= limit
            long weightedPrevScaled = state.previousCount * remainingWeightMs;
            double estimatedCount = ((double) weightedPrevScaled) / windowMs + state.currentCount;
            long lhsScaled = weightedPrevScaled + (state.currentCount + 1L) * windowMs;
            long rhsScaled = limit * windowMs;

            if (lhsScaled <= rhsScaled) {
                state.currentCount += 1;
                double newEstimated = round4(estimatedCount + 1.0);
                int remaining = (int) (Math.max(0L, rhsScaled - lhsScaled) / windowMs);
                return new RateLimitCheckResult(
                        new Decision(true, remaining, limit, 0L),
                        ALGORITHM_ID,
                        clientId,
                        timestampMs,
                        resetAtMs,
                        newEstimated,
                        state.currentWindowStartMs,
                        null
                );
            }

            long retryAfterMs = computeRetryAfterMs(state, timestampMs);
            return new RateLimitCheckResult(
                    new Decision(false, 0, limit, retryAfterMs),
                    ALGORITHM_ID,
                    clientId,
                    timestampMs,
                    resetAtMs,
                    round4(estimatedCount),
                    state.currentWindowStartMs,
                    null
            );
        }
    }

    private long computeRetryAfterMs(ClientState state, long nowMs) {
        long nextWindowStartMs = state.currentWindowStartMs + windowMs;

        if (state.currentCount < limit && state.previousCount > 0) {
            long allowedWeightScaled = (limit - (state.currentCount + 1L)) * windowMs;
            long maxRemainingWeightMs = allowedWeightScaled / state.previousCount;
            long elapsedNeededMs = windowMs - maxRemainingWeightMs;
            return Math.max(1L, state.currentWindowStartMs + elapsedNeededMs - nowMs);
        }

        int carriedCount = state.currentCount;
        if (carriedCount == 0) {
            return Math.max(1L, nextWindowStartMs - nowMs);
        }
        long allowedNextWeightScaled = (limit - 1L) * windowMs;
        long maxNextRemainingWeightMs = allowedNextWeightScaled / carriedCount;
        long elapsedInNextWindowMs = Math.max(0L, windowMs - maxNextRemainingWeightMs);
        return Math.max(1L, nextWindowStartMs + elapsedInNextWindowMs - nowMs);
    }

    private static double round4(double v) {
        return Math.round(v * 10_000.0) / 10_000.0;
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
