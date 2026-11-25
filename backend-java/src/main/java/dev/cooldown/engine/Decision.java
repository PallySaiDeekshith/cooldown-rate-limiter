package dev.cooldown.engine;

/**
 * Core rate-limit decision returned by every RateLimiter implementation.
 */
public record Decision(boolean allowed, int remaining, int limit, long retryAfterMs) {
}
