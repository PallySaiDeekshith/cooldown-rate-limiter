package dev.cooldown.engine;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Naive Sliding Window Log — BRUTE-FORCE BASELINE ONLY (not selectable for gaming APIs).
 *
 * <p>Stores every admitted request timestamp in an unpruned list and scans the entire
 * list on every request to count hits inside {@code (timestampMs - windowMs, timestampMs]}.
 * Time: O(n) per request. Space: O(n) per client.
 *
 * <p>Thread safety: {@link ConcurrentHashMap} partitions logs by client;
 * {@code synchronized (log)} keeps each player's scan + append atomic.
 */
public final class NaiveLogLimiter implements RateLimiter {
    public static final String ALGORITHM_ID = "naive-sliding-window-log";

    private final int limit;
    private final long windowMs;
    private final ConcurrentHashMap<String, List<Long>> clients = new ConcurrentHashMap<>();

    public NaiveLogLimiter(int limit, long windowMs) {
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

        List<Long> log = clients.computeIfAbsent(clientId, k -> new ArrayList<>());

        synchronized (log) {
            long lowerExclusive = timestampMs - windowMs;
            int activeCount = 0;
            long oldestActiveMs = timestampMs;

            // Deliberate full-list scan (no pruning) to serve as the O(n) exact baseline.
            for (int i = 0; i < log.size(); i++) {
                long ts = log.get(i);
                if (ts > lowerExclusive && ts <= timestampMs) {
                    activeCount++;
                    if (ts < oldestActiveMs) {
                        oldestActiveMs = ts;
                    }
                }
            }

            if (activeCount < limit) {
                log.add(timestampMs);
                int newCount = activeCount + 1;
                long effectiveOldest = activeCount == 0 ? timestampMs : oldestActiveMs;
                return new RateLimitCheckResult(
                        new Decision(true, Math.max(0, limit - newCount), limit, 0L),
                        ALGORITHM_ID,
                        clientId,
                        timestampMs,
                        effectiveOldest + windowMs,
                        null,
                        null,
                        null
                );
            }

            long resetAtMs = oldestActiveMs + windowMs;
            long retryAfterMs = Math.max(1L, resetAtMs - timestampMs);
            return new RateLimitCheckResult(
                    new Decision(false, 0, limit, retryAfterMs),
                    ALGORITHM_ID,
                    clientId,
                    timestampMs,
                    resetAtMs,
                    null,
                    null,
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
        long totalEntries = 0L;
        for (List<Long> log : clients.values()) {
            synchronized (log) {
                totalEntries += log.size();
            }
        }
        return new MemoryStats(tracked, totalEntries, tracked == 0 ? 0.0 : ((double) totalEntries) / tracked);
    }
}
