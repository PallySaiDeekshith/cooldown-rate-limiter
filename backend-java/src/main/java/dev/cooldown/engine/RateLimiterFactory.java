package dev.cooldown.engine;

public final class RateLimiterFactory {
    private RateLimiterFactory() {
    }

    public static RateLimiter create(
            String algorithmId,
            int limit,
            long windowMs,
            int capacity,
            double refillRatePerSecond
    ) {
        return switch (algorithmId) {
            case FixedWindowLimiter.ALGORITHM_ID -> new FixedWindowLimiter(limit, windowMs);
            case SlidingWindowLimiter.ALGORITHM_ID -> new SlidingWindowLimiter(limit, windowMs);
            case TokenBucketLimiter.ALGORITHM_ID -> new TokenBucketLimiter(capacity, refillRatePerSecond);
            case NaiveLogLimiter.ALGORITHM_ID -> new NaiveLogLimiter(limit, windowMs);
            default -> throw new RateLimitConfigException("Unknown algorithm: " + algorithmId);
        };
    }
}
