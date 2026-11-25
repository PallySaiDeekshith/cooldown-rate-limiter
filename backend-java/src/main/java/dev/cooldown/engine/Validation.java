package dev.cooldown.engine;

public final class Validation {
    public static final long MILLI_TOKEN_SCALE = 1000L;

    private Validation() {
    }

    public static void assertValidClientId(String clientId) {
        if (clientId == null || clientId.trim().isEmpty()) {
            throw new RateLimitConfigException("clientId must be a non-empty string.");
        }
    }

    public static void assertTimestampMs(long timestampMs) {
        if (timestampMs < 0) {
            throw new RateLimitConfigException("timestampMs must be non-negative, received: " + timestampMs);
        }
    }

    public static void validateWindowConfig(int limit, long windowMs) {
        if (limit < 1) {
            throw new RateLimitConfigException("limit must be a positive integer (>= 1), received: " + limit);
        }
        if (windowMs < 1) {
            throw new RateLimitConfigException("windowMs must be a positive integer (>= 1), received: " + windowMs);
        }
        if (limit > (Long.MAX_VALUE / windowMs) - 1) {
            throw new RateLimitConfigException("limit and windowMs are too large for safe integer arithmetic.");
        }
    }

    public static void validateTokenBucketConfig(int capacity, double refillRatePerSecond) {
        if (capacity < 1) {
            throw new RateLimitConfigException("capacity must be a positive integer (>= 1), received: " + capacity);
        }
        if (!Double.isFinite(refillRatePerSecond) || refillRatePerSecond <= 0) {
            throw new RateLimitConfigException("refillRatePerSecond must be a positive finite number.");
        }
        long refillMilli = Math.round(refillRatePerSecond * MILLI_TOKEN_SCALE);
        if (refillMilli < 1) {
            throw new RateLimitConfigException("refillRatePerSecond must be at least 0.001 tokens/sec.");
        }
    }
}
