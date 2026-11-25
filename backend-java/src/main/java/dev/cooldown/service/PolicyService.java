package dev.cooldown.service;

import dev.cooldown.engine.*;
import dev.cooldown.model.ApiModels.GamingApiPreset;
import dev.cooldown.model.ApiModels.RateLimitPolicyConfig;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Service
public class PolicyService {

    public static final List<String> SELECTABLE_ALGORITHMS = List.of(
            FixedWindowLimiter.ALGORITHM_ID,
            SlidingWindowLimiter.ALGORITHM_ID,
            TokenBucketLimiter.ALGORITHM_ID
    );

    public static final List<GamingApiPreset> PRESETS = List.of(
            new GamingApiPreset(
                    "matchmaking",
                    "Matchmaking API",
                    "Matchmaking",
                    "POST",
                    "/api/game/matchmaking",
                    "Players request opponents and queue for matches.",
                    "sliding-window-counter",
                    "Smooths out queue spam without a sharp reset point.",
                    "sliding-window-counter",
                    new RateLimitPolicyConfig(5, 10_000L, 5, 0.5)
            ),
            new GamingApiPreset(
                    "leaderboard",
                    "Leaderboard API",
                    "Leaderboard",
                    "GET",
                    "/api/game/leaderboard",
                    "Players fetch current rankings and seasonal standings.",
                    "fixed-window",
                    "Cheap read endpoint where simplicity matters more than strictness.",
                    "fixed-window",
                    new RateLimitPolicyConfig(10, 10_000L, 10, 1.0)
            ),
            new GamingApiPreset(
                    "rewards",
                    "Reward Claim API",
                    "Reward Claim",
                    "POST",
                    "/api/game/rewards/claim",
                    "Players claim achievements, loot drops, and daily rewards.",
                    "sliding-window-counter",
                    "Abuse-sensitive, so avoid a boundary burst.",
                    "sliding-window-counter",
                    new RateLimitPolicyConfig(3, 10_000L, 3, 0.3)
            ),
            new GamingApiPreset(
                    "login",
                    "Login API",
                    "Login",
                    "POST",
                    "/api/game/login",
                    "Players authenticate against the game backend.",
                    "sliding-window-counter",
                    "Brute-force protection needs strict, smooth limits.",
                    "sliding-window-counter",
                    new RateLimitPolicyConfig(3, 10_000L, 3, 0.3)
            ),
            new GamingApiPreset(
                    "chat",
                    "Chat API",
                    "Chat",
                    "POST",
                    "/api/game/chat",
                    "Players send in-game lobby and team messages.",
                    "token-bucket",
                    "Players chat in bursts, and a bucket allows short bursts while capping the average rate.",
                    "token-bucket",
                    new RateLimitPolicyConfig(8, 10_000L, 8, 0.8)
            )
    );

    public record ActiveApiPolicy(GamingApiPreset preset, String algorithm, RateLimitPolicyConfig config) {
    }

    private final Map<String, ActiveApiPolicy> policies = new ConcurrentHashMap<>();
    private final Map<String, RateLimiter> limiters = new ConcurrentHashMap<>();

    public PolicyService() {
        resetDefaults();
    }

    public final synchronized void resetDefaults() {
        policies.clear();
        limiters.clear();
        for (GamingApiPreset preset : PRESETS) {
            policies.put(preset.id(), new ActiveApiPolicy(preset, preset.defaultAlgorithm(), preset.defaultConfig()));
            limiters.put(preset.id(), buildLimiter(preset.defaultAlgorithm(), preset.defaultConfig()));
        }
    }

    public ActiveApiPolicy getPolicy(String apiId) {
        return policies.get(apiId);
    }

    public List<ActiveApiPolicy> getAllPolicies() {
        return PRESETS.stream().map(p -> policies.get(p.id())).toList();
    }

    public RateLimiter getLimiter(String apiId) {
        return limiters.get(apiId);
    }

    public synchronized ActiveApiPolicy updatePolicy(
            String apiId,
            String requestedAlgorithm,
            Map<String, Object> configUpdates
    ) {
        ActiveApiPolicy existing = policies.get(apiId);
        if (existing == null) {
            throw new RateLimitConfigException("Unknown gaming API: " + apiId);
        }

        String nextAlgo = requestedAlgorithm != null ? requestedAlgorithm : existing.algorithm();
        if (!SELECTABLE_ALGORITHMS.contains(nextAlgo)) {
            throw new RateLimitConfigException("Algorithm must be one of: " + SELECTABLE_ALGORITHMS);
        }

        RateLimitPolicyConfig cur = existing.config();
        int limit = cur.limit();
        long windowMs = cur.windowMs();
        int capacity = cur.capacity();
        double refill = cur.refillRatePerSecond();

        if (configUpdates != null) {
            if (configUpdates.containsKey("limit") && configUpdates.get("limit") != null) {
                limit = toInt(configUpdates.get("limit"), "limit");
            }
            if (configUpdates.containsKey("windowMs") && configUpdates.get("windowMs") != null) {
                windowMs = toLong(configUpdates.get("windowMs"), "windowMs");
            }
            if (configUpdates.containsKey("capacity") && configUpdates.get("capacity") != null) {
                capacity = toInt(configUpdates.get("capacity"), "capacity");
            }
            if (configUpdates.containsKey("refillRatePerSecond") && configUpdates.get("refillRatePerSecond") != null) {
                refill = toDouble(configUpdates.get("refillRatePerSecond"), "refillRatePerSecond");
            }
        }

        Validation.validateWindowConfig(limit, windowMs);
        Validation.validateTokenBucketConfig(capacity, refill);

        RateLimitPolicyConfig nextConfig = new RateLimitPolicyConfig(limit, windowMs, capacity, refill);
        ActiveApiPolicy nextPolicy = new ActiveApiPolicy(existing.preset(), nextAlgo, nextConfig);

        // Always create a brand-new limiter instance so incompatible state is never reused.
        policies.put(apiId, nextPolicy);
        limiters.put(apiId, buildLimiter(nextAlgo, nextConfig));
        return nextPolicy;
    }

    public boolean resetClient(String apiId, String clientId) {
        RateLimiter limiter = limiters.get(apiId);
        return limiter != null && limiter.resetClient(clientId);
    }

    public void resetApi(String apiId) {
        RateLimiter limiter = limiters.get(apiId);
        if (limiter != null) {
            limiter.resetAll();
        }
    }

    public void resetAllLimiters() {
        for (RateLimiter limiter : limiters.values()) {
            limiter.resetAll();
        }
    }

    public int getTotalActiveClients() {
        int total = 0;
        for (RateLimiter limiter : limiters.values()) {
            total += limiter.getMemoryStats().clientsTracked();
        }
        return total;
    }

    private RateLimiter buildLimiter(String algo, RateLimitPolicyConfig cfg) {
        return RateLimiterFactory.create(algo, cfg.limit(), cfg.windowMs(), cfg.capacity(), cfg.refillRatePerSecond());
    }

    private static int toInt(Object val, String name) {
        if (val instanceof Number n) {
            double d = n.doubleValue();
            if (!Double.isFinite(d) || d != Math.rint(d)) {
                throw new RateLimitConfigException(name + " must be an integer.");
            }
            return (int) d;
        }
        throw new RateLimitConfigException(name + " must be a number.");
    }

    private static long toLong(Object val, String name) {
        if (val instanceof Number n) {
            double d = n.doubleValue();
            if (!Double.isFinite(d) || d != Math.rint(d)) {
                throw new RateLimitConfigException(name + " must be an integer.");
            }
            return (long) d;
        }
        throw new RateLimitConfigException(name + " must be a number.");
    }

    private static double toDouble(Object val, String name) {
        if (val instanceof Number n) {
            double d = n.doubleValue();
            if (!Double.isFinite(d)) {
                throw new RateLimitConfigException(name + " must be finite.");
            }
            return d;
        }
        throw new RateLimitConfigException(name + " must be a number.");
    }
}
