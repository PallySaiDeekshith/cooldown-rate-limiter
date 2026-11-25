package dev.cooldown.web;

import dev.cooldown.engine.*;
import dev.cooldown.model.ApiModels.*;
import dev.cooldown.service.BenchmarkService;
import dev.cooldown.service.PolicyService;
import dev.cooldown.service.TelemetryService;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.*;

@RestController
@RequestMapping("/api")
public class CooldownController {

    private final PolicyService policyService;
    private final TelemetryService telemetryService;
    private final BenchmarkService benchmarkService;
    private final long startedAtMs = System.currentTimeMillis();

    public CooldownController(
            PolicyService policyService,
            TelemetryService telemetryService,
            BenchmarkService benchmarkService
    ) {
        this.policyService = policyService;
        this.telemetryService = telemetryService;
        this.benchmarkService = benchmarkService;
    }

    // --- Health ---
    @GetMapping("/health")
    public HealthResponse health() {
        long now = System.currentTimeMillis();
        String javaVersion = "Java " + System.getProperty("java.version");
        return new HealthResponse(
                "ok",
                "cooldown-rate-limiter",
                Math.round(((now - startedAtMs) / 1000.0) * 10.0) / 10.0,
                now,
                "in-memory (single-process, thread-safe)",
                javaVersion,
                PolicyService.PRESETS.size()
        );
    }

    // --- Gaming APIs & Policies ---
    @GetMapping("/game/apis")
    public Map<String, Object> listApis() {
        return Map.of("apis", telemetryService.buildOverview(policyService).apis());
    }

    @RequestMapping(value = "/game/apis/{apiId}", method = {RequestMethod.PATCH, RequestMethod.PUT})
    public Map<String, Object> updatePolicy(
            @PathVariable String apiId,
            @RequestBody PolicyUpdateRequest request
    ) {
        PolicyService.ActiveApiPolicy updated =
                policyService.updatePolicy(apiId, request.algorithm(), request.config());
        int tracked = policyService.getLimiter(apiId).getMemoryStats().clientsTracked();
        ApiStatsSummary summary = telemetryService.getApiSummary(apiId, tracked);
        String status = summary.total() == 0
                ? "healthy"
                : summary.blockRate() >= 40.0
                        ? "heavy-blocking"
                        : summary.blockRate() >= 15.0 ? "throttling" : "healthy";
        GamingApiStatus dto = new GamingApiStatus(updated.preset(), updated.algorithm(), updated.config(), summary, status);
        return Map.of(
                "api", dto,
                "message", updated.preset().name() + " updated and state reset."
        );
    }

    // --- Rate-limited gaming endpoints ---
    @PostMapping("/game/matchmaking")
    public ResponseEntity<Map<String, Object>> matchmaking(
            @RequestHeader(value = "x-player-id", required = false) String headerPlayer,
            @RequestHeader(value = "x-cooldown-simulated", required = false) String simHeader,
            @RequestBody(required = false) Map<String, Object> body
    ) {
        return handleGameRequest("matchmaking", headerPlayer, extractBodyPlayer(body), null, simHeader);
    }

    @GetMapping("/game/leaderboard")
    public ResponseEntity<Map<String, Object>> leaderboard(
            @RequestHeader(value = "x-player-id", required = false) String headerPlayer,
            @RequestHeader(value = "x-cooldown-simulated", required = false) String simHeader,
            @RequestParam(value = "playerId", required = false) String queryPlayer
    ) {
        return handleGameRequest("leaderboard", headerPlayer, null, queryPlayer, simHeader);
    }

    @PostMapping("/game/rewards/claim")
    public ResponseEntity<Map<String, Object>> rewards(
            @RequestHeader(value = "x-player-id", required = false) String headerPlayer,
            @RequestHeader(value = "x-cooldown-simulated", required = false) String simHeader,
            @RequestBody(required = false) Map<String, Object> body
    ) {
        return handleGameRequest("rewards", headerPlayer, extractBodyPlayer(body), null, simHeader);
    }

    @PostMapping("/game/login")
    public ResponseEntity<Map<String, Object>> login(
            @RequestHeader(value = "x-player-id", required = false) String headerPlayer,
            @RequestHeader(value = "x-cooldown-simulated", required = false) String simHeader,
            @RequestBody(required = false) Map<String, Object> body
    ) {
        return handleGameRequest("login", headerPlayer, extractBodyPlayer(body), null, simHeader);
    }

    @PostMapping("/game/chat")
    public ResponseEntity<Map<String, Object>> chat(
            @RequestHeader(value = "x-player-id", required = false) String headerPlayer,
            @RequestHeader(value = "x-cooldown-simulated", required = false) String simHeader,
            @RequestBody(required = false) Map<String, Object> body
    ) {
        return handleGameRequest("chat", headerPlayer, extractBodyPlayer(body), null, simHeader);
    }

    private ResponseEntity<Map<String, Object>> handleGameRequest(
            String apiId,
            String headerPlayer,
            String bodyPlayer,
            String queryPlayer,
            String simHeader
    ) {
        long startNs = System.nanoTime();
        PolicyService.ActiveApiPolicy policy = policyService.getPolicy(apiId);
        RateLimiter limiter = policyService.getLimiter(apiId);
        String playerId = sanitizePlayerId(headerPlayer != null ? headerPlayer : (bodyPlayer != null ? bodyPlayer : queryPlayer));
        boolean simulated = "true".equalsIgnoreCase(simHeader);

        // Only the HTTP layer reads the system clock.
        long nowMs = System.currentTimeMillis();
        RateLimitCheckResult check = limiter.check(playerId, nowMs);
        double processingMs = (System.nanoTime() - startNs) / 1_000_000.0;

        HttpHeaders headers = new HttpHeaders();
        headers.set("RateLimit-Limit", String.valueOf(check.decision().limit()));
        headers.set("RateLimit-Remaining", String.valueOf(check.decision().remaining()));
        headers.set("RateLimit-Reset", String.valueOf((long) Math.ceil(check.resetAtMs() / 1000.0)));
        headers.set("X-Cooldown-Algorithm", check.algorithm());
        headers.set("X-Cooldown-Player-Id", playerId);

        if (!check.decision().allowed()) {
            long retryAfterSec = Math.max(1L, (long) Math.ceil(check.decision().retryAfterMs() / 1000.0));
            headers.set("Retry-After", String.valueOf(retryAfterSec));

            telemetryService.record(
                    apiId, policy.preset().endpoint(), policy.preset().method(),
                    playerId, policy.algorithm(), check, 429, processingMs, simulated, nowMs
            );

            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("ok", false);
            payload.put("error", Map.of(
                    "code", "RATE_LIMITED",
                    "message", "Rate limit exceeded for " + policy.preset().name() + ". Retry after " + retryAfterSec + "s."
            ));
            payload.put("apiId", apiId);
            payload.put("playerId", playerId);
            payload.put("simulated", simulated);
            payload.put("processingMs", Math.round(processingMs * 10_000.0) / 10_000.0);
            payload.put("decision", TelemetryService.toDecisionJson(check));
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).headers(headers).body(payload);
        }

        telemetryService.record(
                apiId, policy.preset().endpoint(), policy.preset().method(),
                playerId, policy.algorithm(), check, 200, processingMs, simulated, nowMs
        );

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("ok", true);
        payload.put("apiId", apiId);
        payload.put("playerId", playerId);
        payload.put("simulated", simulated);
        payload.put("processingMs", Math.round(processingMs * 10_000.0) / 10_000.0);
        payload.put("decision", TelemetryService.toDecisionJson(check));
        payload.put("data", mockGamePayload(apiId, playerId));
        return ResponseEntity.ok().headers(headers).body(payload);
    }

    // --- Stats & Feed ---
    @GetMapping("/stats")
    public OverviewStatsResponse stats() {
        return telemetryService.buildOverview(policyService);
    }

    @GetMapping("/requests")
    public Map<String, Object> requests(
            @RequestParam(value = "apiId", required = false) String apiId,
            @RequestParam(value = "playerId", required = false) String playerId,
            @RequestParam(value = "limit", defaultValue = "100") int limit
    ) {
        return Map.of("requests", telemetryService.getRecentRequests(apiId, playerId, limit));
    }

    // --- Simulations ---
    @PostMapping("/simulate/bot-attack")
    public BotAttackResponse botAttack(@RequestBody Map<String, Object> body) {
        String apiId = asString(body.get("apiId"), "matchmaking");
        String algo = body.get("algorithm") instanceof String s ? s : null;
        int botRequests = asInt(body.get("botRequests"), 15);
        int normalPerPlayer = asInt(body.get("normalRequestsPerPlayer"), 2);
        return executeBotAttack(apiId, algo, botRequests, normalPerPlayer);
    }

    @PostMapping("/simulate")
    @SuppressWarnings("unchecked")
    public Object simulate(@RequestBody Map<String, Object> body) {
        String mode = asString(body.get("mode"), "");
        return switch (mode) {
            case "boundary-burst" -> benchmarkService.runBoundaryBurst();
            case "bot-attack" -> executeBotAttack(
                    asString(body.get("apiId"), "matchmaking"),
                    body.get("algorithm") instanceof String s ? s : null,
                    asInt(body.get("botRequests"), 15),
                    asInt(body.get("normalRequestsPerPlayer"), 2)
            );
            case "custom" -> {
                String algo = asString(body.get("algorithm"), "fixed-window");
                String clientId = sanitizePlayerId(asString(body.get("clientId"), "player-1"));
                int limit = asInt(body.get("limit"), 5);
                long windowMs = asLong(body.get("windowMs"), 10_000L);
                int capacity = asInt(body.get("capacity"), 5);
                double refill = asDouble(body.get("refillRatePerSecond"), 0.5);
                List<Number> rawTs = (List<Number>) body.getOrDefault("timestampsMs", List.of());
                List<Long> timestamps = rawTs.stream().map(Number::longValue).sorted().toList();

                RateLimiter limiter = RateLimiterFactory.create(algo, limit, windowMs, capacity, refill);
                List<DecisionJson> decisions = new ArrayList<>();
                int allowed = 0;
                for (long ts : timestamps) {
                    RateLimitCheckResult res = limiter.check(clientId, ts);
                    decisions.add(TelemetryService.toDecisionJson(res));
                    if (res.decision().allowed()) allowed++;
                }
                int total = decisions.size();
                int blocked = total - allowed;
                yield Map.of(
                        "mode", "custom",
                        "algorithm", algo,
                        "clientId", clientId,
                        "total", total,
                        "allowed", allowed,
                        "blocked", blocked,
                        "blockRate", total == 0 ? 0.0 : Math.round((blocked * 1000.0) / total) / 10.0,
                        "decisions", decisions
                );
            }
            default -> throw new RateLimitConfigException("Unsupported simulation mode: " + mode);
        };
    }

    private BotAttackResponse executeBotAttack(
            String apiId,
            String algoOverride,
            int botRequests,
            int normalRequestsPerPlayer
    ) {
        PolicyService.ActiveApiPolicy policy = policyService.getPolicy(apiId);
        if (policy == null) {
            throw new RateLimitConfigException("Unknown gaming API: " + apiId);
        }
        String algorithm = algoOverride != null ? algoOverride : policy.algorithm();
        RateLimitPolicyConfig cfg = policy.config();
        RateLimiter simLimiter = RateLimiterFactory.create(
                algorithm, cfg.limit(), cfg.windowMs(), cfg.capacity(), cfg.refillRatePerSecond()
        );

        record SimEvent(String playerId, String role, long ts) {
        }
        List<SimEvent> events = new ArrayList<>();
        for (int i = 0; i < botRequests; i++) {
            events.add(new SimEvent("bot-x99", "bot", i * 100L));
        }
        List<String> normals = List.of("nova", "kael", "mira");
        for (int pIdx = 0; pIdx < normals.size(); pIdx++) {
            for (int r = 0; r < normalRequestsPerPlayer; r++) {
                events.add(new SimEvent(normals.get(pIdx), "normal", 250L + pIdx * 350L + r * 2000L));
            }
        }
        events.sort(Comparator.comparingLong(SimEvent::ts));

        Map<String, List<DecisionJson>> playerDecisions = new LinkedHashMap<>();
        Map<String, String> playerRoles = new LinkedHashMap<>();
        int totalAllowed = 0;
        int totalBlocked = 0;
        long recordedNow = System.currentTimeMillis();

        for (SimEvent ev : events) {
            long startNs = System.nanoTime();
            RateLimitCheckResult check = simLimiter.check(ev.playerId(), ev.ts());
            double procMs = (System.nanoTime() - startNs) / 1_000_000.0;

            if (check.decision().allowed()) totalAllowed++;
            else totalBlocked++;

            playerRoles.put(ev.playerId(), ev.role());
            playerDecisions.computeIfAbsent(ev.playerId(), k -> new ArrayList<>())
                    .add(TelemetryService.toDecisionJson(check));

            telemetryService.record(
                    apiId, policy.preset().endpoint(), policy.preset().method(),
                    ev.playerId(), algorithm, check, check.decision().allowed() ? 200 : 429,
                    procMs, true, recordedNow
            );
        }

        List<BotAttackPlayerResult> players = new ArrayList<>();
        for (Map.Entry<String, List<DecisionJson>> e : playerDecisions.entrySet()) {
            String pid = e.getKey();
            List<DecisionJson> decs = e.getValue();
            int allowed = (int) decs.stream().filter(DecisionJson::allowed).count();
            int sent = decs.size();
            int blocked = sent - allowed;
            double rate = sent == 0 ? 0.0 : Math.round((blocked * 1000.0) / sent) / 10.0;
            players.add(new BotAttackPlayerResult(pid, playerRoles.get(pid), sent, allowed, blocked, rate, decs));
        }
        players.sort((a, b) -> a.role().equals(b.role())
                ? a.playerId().compareTo(b.playerId())
                : ("bot".equals(a.role()) ? -1 : 1));

        int totalSent = totalAllowed + totalBlocked;
        double totalRate = totalSent == 0 ? 0.0 : Math.round((totalBlocked * 1000.0) / totalSent) / 10.0;

        return new BotAttackResponse(
                "bot-attack", apiId, algorithm, cfg, true, players,
                new BotAttackTotals(totalSent, totalAllowed, totalBlocked, totalRate),
                recordedNow
        );
    }

    // --- Demo Traffic ---
    @PostMapping("/demo-traffic")
    public Map<String, Object> demoTraffic() {
        // Clear previous simulated traffic and demo bot/player keys first so totals never pile up.
        telemetryService.clearSimulated();
        long baseMs = System.currentTimeMillis();
        record Plan(String apiId, List<String> players, int bursts) {
        }
        List<Plan> plans = List.of(
                new Plan("matchmaking", List.of("nova", "kael", "mira", "bot-queue"), 7),
                new Plan("leaderboard", List.of("nova", "zephyr", "sora"), 12),
                new Plan("rewards", List.of("kael", "bot-claim"), 5),
                new Plan("login", List.of("mira", "brute-force-1"), 6),
                new Plan("chat", List.of("nova", "kael", "spam-bot"), 10)
        );
        for (Plan plan : plans) {
            for (String playerId : plan.players()) {
                policyService.resetClient(plan.apiId(), playerId);
            }
        }

        int totalSent = 0, totalAllowed = 0, totalBlocked = 0;
        Map<String, Object> perApi = new LinkedHashMap<>();

        for (Plan plan : plans) {
            PolicyService.ActiveApiPolicy policy = policyService.getPolicy(plan.apiId());
            RateLimiter limiter = policyService.getLimiter(plan.apiId());
            int apiSent = 0, apiAllowed = 0, apiBlocked = 0;

            for (String playerId : plan.players()) {
                boolean isBot = playerId.contains("bot") || playerId.contains("brute");
                int reqCount = isBot ? plan.bursts() : Math.max(2, plan.bursts() / 2);
                for (int i = 0; i < reqCount; i++) {
                    long offsetMs = isBot ? i * 50L : i * 250L;
                    long startNs = System.nanoTime();
                    RateLimitCheckResult check = limiter.check(playerId, baseMs + offsetMs);
                    double procMs = (System.nanoTime() - startNs) / 1_000_000.0;

                    totalSent++;
                    apiSent++;
                    if (check.decision().allowed()) {
                        totalAllowed++;
                        apiAllowed++;
                    } else {
                        totalBlocked++;
                        apiBlocked++;
                    }

                    telemetryService.record(
                            plan.apiId(), policy.preset().endpoint(), policy.preset().method(),
                            playerId, policy.algorithm(), check, check.decision().allowed() ? 200 : 429,
                            procMs, true, baseMs + offsetMs
                    );
                }
            }
            perApi.put(plan.apiId(), Map.of("sent", apiSent, "allowed", apiAllowed, "blocked", apiBlocked));
        }

        return Map.of(
                "ok", true,
                "simulated", true,
                "totals", Map.of("sent", totalSent, "allowed", totalAllowed, "blocked", totalBlocked),
                "perApi", perApi
        );
    }

    // --- Benchmarks ---
    @PostMapping("/benchmark/run")
    public BenchmarkRunResponse runBenchmark(@RequestBody Map<String, Object> body) {
        int requestCount = asInt(body.get("requestCount"), 1000);
        int limit = asInt(body.get("limit"), 5);
        long windowMs = asLong(body.get("windowMs"), 10_000L);
        String pattern = asString(body.get("pattern"), "boundary-clustered");
        long seed = asLong(body.get("seed"), 42L);
        int capacity = asInt(body.get("tokenBucketCapacity"), 5);
        double refill = asDouble(body.get("tokenBucketRefillRatePerSecond"), 0.5);
        boolean includeNaive = body.get("includeNaiveBaseline") == null || Boolean.TRUE.equals(body.get("includeNaiveBaseline"));
        int clientCount = asInt(body.get("clientCount"), 1);
        Integer reps = body.get("repetitions") instanceof Number n ? n.intValue() : null;

        boolean effectiveNaive = includeNaive && !(requestCount > 25_000 && clientCount == 1);
        return benchmarkService.runBenchmark(
                requestCount, limit, windowMs, pattern, seed, capacity, refill,
                effectiveNaive, clientCount, reps, true
        );
    }

    @GetMapping("/benchmark/history")
    public Map<String, Object> benchmarkHistory() {
        return Map.of("history", benchmarkService.getHistory());
    }

    @GetMapping("/benchmark/baseline")
    public SavedBenchmarkSuite benchmarkBaseline() {
        return benchmarkService.getBaselineSuite();
    }

    // --- Reset ---
    @PostMapping("/admin/reset")
    public Map<String, Object> adminReset() {
        policyService.resetAllLimiters();
        telemetryService.resetAll();
        benchmarkService.clearHistory();
        return Map.of(
                "ok", true,
                "message", "Cleared all limiter state, stats, time buckets, and benchmark history."
        );
    }

    @PostMapping("/reset")
    public ResponseEntity<?> reset(@RequestBody ResetRequest req) {
        String scope = req.scope() == null ? "all" : req.scope();
        boolean cleared = false;
        boolean telemetryCleared = false;
        String message;

        switch (scope) {
            case "player" -> {
                if (req.apiId() == null || req.playerId() == null || req.playerId().isBlank()) {
                    return ResponseEntity.badRequest().body(
                            new ApiErrorResponse(new ApiErrorDetail("VALIDATION_ERROR", "scope \"player\" requires both apiId and playerId.", null))
                    );
                }
                cleared = policyService.resetClient(req.apiId(), req.playerId());
                if (Boolean.TRUE.equals(req.clearTelemetry())) {
                    telemetryService.resetPlayer(req.apiId(), req.playerId());
                    telemetryCleared = true;
                }
                message = "Reset state for player \"" + req.playerId() + "\" on " + req.apiId() + ".";
            }
            case "api" -> {
                if (req.apiId() == null) {
                    return ResponseEntity.badRequest().body(
                            new ApiErrorResponse(new ApiErrorDetail("VALIDATION_ERROR", "scope \"api\" requires apiId.", null))
                    );
                }
                policyService.resetApi(req.apiId());
                cleared = true;
                if (Boolean.TRUE.equals(req.clearTelemetry())) {
                    telemetryService.resetApi(req.apiId());
                    telemetryCleared = true;
                }
                message = "Reset all client states for API \"" + req.apiId() + "\".";
            }
            case "all" -> {
                policyService.resetAllLimiters();
                cleared = true;
                if (!Boolean.FALSE.equals(req.clearTelemetry())) {
                    telemetryService.resetAll();
                    telemetryCleared = true;
                }
                message = "Reset entire in-memory session state.";
            }
            default -> throw new RateLimitConfigException("Invalid reset scope: " + scope);
        }

        return ResponseEntity.ok(new ResetResponse(true, scope, req.apiId(), req.playerId(), cleared, telemetryCleared, message));
    }

    // --- Helpers ---
    private static String extractBodyPlayer(Map<String, Object> body) {
        if (body == null) return null;
        Object val = body.get("playerId");
        return val instanceof String s ? s : null;
    }

    private static String sanitizePlayerId(String raw) {
        if (raw == null) return "player-1";
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) return "player-1";
        return trimmed.length() > 64 ? trimmed.substring(0, 64) : trimmed;
    }

    private static Map<String, Object> mockGamePayload(String apiId, String playerId) {
        return switch (apiId) {
            case "matchmaking" -> Map.of(
                    "queueTicket", "mm-" + UUID.randomUUID().toString().substring(0, 6).toUpperCase(),
                    "region", "ap-south-1",
                    "estimatedWaitSec", 12,
                    "playerId", playerId
            );
            case "leaderboard" -> Map.of(
                    "season", "S14",
                    "topPlayers", List.of(
                            Map.of("rank", 1, "playerId", "nova_prime", "rating", 2840),
                            Map.of("rank", 2, "playerId", "kael_v", "rating", 2795),
                            Map.of("rank", 3, "playerId", "mira_gg", "rating", 2752)
                    )
            );
            case "rewards" -> Map.of(
                    "claimed", true,
                    "rewardId", "daily-supply-drop",
                    "creditsAwarded", 250,
                    "playerId", playerId
            );
            case "login" -> Map.of(
                    "authenticated", true,
                    "sessionMode", "demo-mock",
                    "playerId", playerId
            );
            case "chat" -> Map.of(
                    "delivered", true,
                    "channel", "squad-alpha",
                    "playerId", playerId
            );
            default -> Map.of("playerId", playerId);
        };
    }

    private static String asString(Object val, String fallback) {
        return val instanceof String s && !s.isBlank() ? s : fallback;
    }

    private static int asInt(Object val, int fallback) {
        return val instanceof Number n ? n.intValue() : fallback;
    }

    private static long asLong(Object val, long fallback) {
        return val instanceof Number n ? n.longValue() : fallback;
    }

    private static double asDouble(Object val, double fallback) {
        return val instanceof Number n ? n.doubleValue() : fallback;
    }
}
