package dev.cooldown.engine;

import java.util.concurrent.ConcurrentHashMap;

/**
 * Token Bucket rate limiter using exact integer milli-token arithmetic (1000 = 1 token)
 * with a carry remainder so high-frequency sub-millitoken refills never drift.
 * O(1) time, O(1) space per client.
 *
 * <p>Thread safety: {@link ConcurrentHashMap} provides safe per-client state storage;
 * {@code synchronized (state)} ensures lazy token refill and token consumption execute
 * atomically for a given player without blocking unrelated players.
 */
public final class TokenBucketLimiter implements RateLimiter {
    public static final String ALGORITHM_ID = "token-bucket";
    private static final long SCALE = Validation.MILLI_TOKEN_SCALE;

    private static final class ClientState {
        long tokensMilli;
        long refillRemainder;
        long lastRefillMs;

        ClientState(long initialTokensMilli, long startMs) {
            this.tokensMilli = initialTokensMilli;
            this.refillRemainder = 0L;
            this.lastRefillMs = startMs;
        }
    }

    private final int capacity;
    private final long capacityMilli;
    private final long refillMilliPerSecond;
    private final ConcurrentHashMap<String, ClientState> clients = new ConcurrentHashMap<>();

    public TokenBucketLimiter(int capacity, double refillRatePerSecond) {
        Validation.validateTokenBucketConfig(capacity, refillRatePerSecond);
        this.capacity = capacity;
        this.capacityMilli = capacity * SCALE;
        this.refillMilliPerSecond = Math.round(refillRatePerSecond * SCALE);
    }

    @Override
    public Decision allow(String clientId, long timestampMs) {
        return check(clientId, timestampMs).decision();
    }

    @Override
    public RateLimitCheckResult check(String clientId, long timestampMs) {
        Validation.assertValidClientId(clientId);
        Validation.assertTimestampMs(timestampMs);

        ClientState state = clients.computeIfAbsent(clientId, k -> new ClientState(capacityMilli, timestampMs));

        synchronized (state) {
            if (timestampMs > state.lastRefillMs) {
                long elapsedMs = timestampMs - state.lastRefillMs;
                long totalNumerator = elapsedMs * refillMilliPerSecond + state.refillRemainder;
                long addedMilli = totalNumerator / SCALE;
                long nextRemainder = totalNumerator % SCALE;

                long refilled = state.tokensMilli + addedMilli;
                if (refilled >= capacityMilli) {
                    state.tokensMilli = capacityMilli;
                    state.refillRemainder = 0L;
                } else {
                    state.tokensMilli = refilled;
                    state.refillRemainder = nextRemainder;
                }
                state.lastRefillMs = timestampMs;
            }

            if (state.tokensMilli >= SCALE) {
                state.tokensMilli -= SCALE;
                int remaining = (int) (state.tokensMilli / SCALE);
                long resetAtMs = timestampMs + computeTimeToTargetMs(state, capacityMilli);
                return new RateLimitCheckResult(
                        new Decision(true, remaining, capacity, 0L),
                        ALGORITHM_ID,
                        clientId,
                        timestampMs,
                        resetAtMs,
                        null,
                        null,
                        round3(((double) state.tokensMilli) / SCALE)
                );
            }

            long retryAfterMs = Math.max(1L, computeTimeToTargetMs(state, SCALE));
            long resetAtMs = timestampMs + computeTimeToTargetMs(state, capacityMilli);
            return new RateLimitCheckResult(
                    new Decision(false, 0, capacity, retryAfterMs),
                    ALGORITHM_ID,
                    clientId,
                    timestampMs,
                    resetAtMs,
                    null,
                    null,
                    round3(((double) state.tokensMilli) / SCALE)
            );
        }
    }

    private long computeTimeToTargetMs(ClientState state, long targetMilli) {
        long neededMilli = targetMilli - state.tokensMilli;
        if (neededMilli <= 0L) return 0L;
        long neededNumerator = neededMilli * SCALE - state.refillRemainder;
        if (neededNumerator <= 0L) return 0L;
        // Integer ceiling division: (a + b - 1) / b
        return (neededNumerator + refillMilliPerSecond - 1L) / refillMilliPerSecond;
    }

    private static double round3(double v) {
        return Math.round(v * 1000.0) / 1000.0;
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
