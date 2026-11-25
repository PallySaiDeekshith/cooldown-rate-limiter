package dev.cooldown.engine;

/**
 * Full decision metadata wrapper used by the HTTP API and simulator while
 * keeping the core {@link Decision} record clean and minimal.
 */
public record RateLimitCheckResult(
        Decision decision,
        String algorithm,
        String clientId,
        long timestampMs,
        long resetAtMs,
        Double estimatedCount,
        Long windowStartMs,
        Double tokensRemaining
) {
}
