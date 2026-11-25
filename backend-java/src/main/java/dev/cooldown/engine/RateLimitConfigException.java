package dev.cooldown.engine;

public class RateLimitConfigException extends RuntimeException {
    public RateLimitConfigException(String message) {
        super(message);
    }
}
