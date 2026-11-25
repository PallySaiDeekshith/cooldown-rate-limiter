package dev.cooldown.service;

import dev.cooldown.engine.*;
import dev.cooldown.model.ApiModels.*;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.DoubleSupplier;

@Service
public class BenchmarkService {

    public static final List<Long> BOUNDARY_BURST_TIMESTAMPS = List.of(
            8000L, 8100L, 8200L, 8300L, 8400L, 10000L, 10100L, 10200L, 10300L, 10400L
    );
    public static final int BOUNDARY_LIMIT = 5;
    public static final long BOUNDARY_WINDOW_MS = 10_000L;
    public static final int BOUNDARY_TB_CAPACITY = 5;
    public static final double BOUNDARY_TB_REFILL = 0.5;

    private static final int MAX_HISTORY = 25;
    private static final String TIMING_METHOD =
            "System.nanoTime() monotonic timer around algorithm allow() loop only (1 warm-up + median of 5 runs; excludes generation, network, and UI).";

    private record AlgoMeta(String id, String name, String shortName, boolean isApprox, boolean isBaseline) {
    }

    private static final Map<String, AlgoMeta> ALGO_META = Map.of(
            FixedWindowLimiter.ALGORITHM_ID,
            new AlgoMeta("fixed-window", "Fixed Window Counter", "Fixed Window", false, false),
            SlidingWindowLimiter.ALGORITHM_ID,
            new AlgoMeta("sliding-window-counter", "Sliding Window Counter", "Sliding Window", true, false),
            TokenBucketLimiter.ALGORITHM_ID,
            new AlgoMeta("token-bucket", "Token Bucket", "Token Bucket", false, false),
            NaiveLogLimiter.ALGORITHM_ID,
            new AlgoMeta("naive-sliding-window-log", "Naive Sliding Window Log", "Naive Log", false, true)
    );

    private record TrafficEvent(long timestampMs, String clientId) {
    }

    private final Deque<BenchmarkRunResponse> history = new ArrayDeque<>();
    private final AtomicLong runSeq = new AtomicLong(0);
    private volatile SavedBenchmarkSuite cachedBaselineSuite;

    /**
     * Mulberry32 deterministic PRNG so same pattern + seed always generates identical timestamps.
     */
    private static DoubleSupplier createSeededRng(long seed) {
        final int[] state = {(int) seed};
        return () -> {
            state[0] = state[0] + 0x6d2b79f5;
            int t = state[0];
            t = (t ^ (t >>> 15)) * (1 | t);
            t = (t + ((t ^ (t >>> 7)) * (61 | t))) ^ t;
            return Integer.toUnsignedLong(t ^ (t >>> 14)) / 4294967296.0;
        };
    }

    private static List<TrafficEvent> generateTraffic(
            int requestCount,
            long windowMs,
            String pattern,
            long seed,
            int clientCount
    ) {
        int clients = Math.max(1, clientCount);
        DoubleSupplier rng = createSeededRng(seed);
        long[] timestamps = new long[requestCount];

        switch (pattern) {
            case "uniform" -> {
                long span = windowMs * 6L;
                double step = ((double) span) / requestCount;
                for (int i = 0; i < requestCount; i++) {
                    timestamps[i] = (long) Math.floor(i * step);
                }
            }
            case "random" -> {
                long span = windowMs * 6L;
                for (int i = 0; i < requestCount; i++) {
                    timestamps[i] = (long) Math.floor(rng.getAsDouble() * span);
                }
                Arrays.sort(timestamps);
            }
            case "spike" -> {
                int warmup = (int) Math.floor(requestCount * 0.2);
                int spike = (int) Math.floor(requestCount * 0.6);
                int cooldown = requestCount - warmup - spike;
                int idx = 0;
                long warmupSpan = windowMs * 2L;
                for (int i = 0; i < warmup; i++) {
                    timestamps[idx++] = (long) Math.floor(((double) i / Math.max(1, warmup)) * warmupSpan);
                }
                long spikeStart = (long) Math.floor(windowMs * 2.5);
                long spikeSpan = Math.max(100L, (long) Math.floor(windowMs * 0.15));
                for (int i = 0; i < spike; i++) {
                    timestamps[idx++] = spikeStart + (long) Math.floor(rng.getAsDouble() * spikeSpan);
                }
                long cooldownStart = windowMs * 3L;
                long cooldownSpan = windowMs * 2L;
                for (int i = 0; i < cooldown; i++) {
                    timestamps[idx++] = cooldownStart + (long) Math.floor(((double) i / Math.max(1, cooldown)) * cooldownSpan);
                }
                Arrays.sort(timestamps);
            }
            case "boundary-clustered" -> {
                int numBoundaries = 4;
                long edgeWidth = Math.max(100L, (long) Math.floor(windowMs * 0.15));
                for (int i = 0; i < requestCount; i++) {
                    int boundaryIndex = (i % numBoundaries) + 1;
                    long boundaryMs = boundaryIndex * windowMs;
                    boolean before = ((i / numBoundaries) & 1) == 0;
                    long offset = (long) Math.floor(rng.getAsDouble() * edgeWidth);
                    timestamps[i] = before ? boundaryMs - edgeWidth + offset : boundaryMs + offset;
                }
                Arrays.sort(timestamps);
            }
            case "high-frequency" -> {
                long span = Math.max(requestCount, (long) Math.floor(windowMs * 1.5));
                double step = ((double) span) / requestCount;
                for (int i = 0; i < requestCount; i++) {
                    timestamps[i] = (long) Math.floor(i * step);
                }
            }
            default -> throw new RateLimitConfigException("Unknown traffic pattern: " + pattern);
        }

        List<TrafficEvent> events = new ArrayList<>(requestCount);
        for (int i = 0; i < requestCount; i++) {
            String clientId = clients == 1
                    ? "bench-player-0"
                    : "bench-player-" + (int) Math.floor(rng.getAsDouble() * clients);
            events.add(new TrafficEvent(timestamps[i], clientId));
        }
        return events;
    }

    public BoundaryBurstResponse runBoundaryBurst() {
        List<BoundaryBurstAlgorithmResult> results = new ArrayList<>();

        for (String algoId : PolicyService.SELECTABLE_ALGORITHMS) {
            RateLimiter limiter = RateLimiterFactory.create(
                    algoId, BOUNDARY_LIMIT, BOUNDARY_WINDOW_MS, BOUNDARY_TB_CAPACITY, BOUNDARY_TB_REFILL
            );
            limiter.resetAll();

            List<DecisionJson> decisions = new ArrayList<>();
            List<Long> admitted = new ArrayList<>();
            for (long ts : BOUNDARY_BURST_TIMESTAMPS) {
                RateLimitCheckResult res = limiter.check("boundary-player", ts);
                decisions.add(TelemetryService.toDecisionJson(res));
                if (res.decision().allowed()) {
                    admitted.add(ts);
                }
            }

            RollingWindowAnalyzer.RollingWindowResult rw =
                    RollingWindowAnalyzer.compute(admitted, BOUNDARY_WINDOW_MS, BOUNDARY_LIMIT);
            AlgoMeta meta = ALGO_META.get(algoId);
            int total = decisions.size();
            int allowed = admitted.size();
            int blocked = total - allowed;
            boolean isTb = TokenBucketLimiter.ALGORITHM_ID.equals(algoId);

            results.add(new BoundaryBurstAlgorithmResult(
                    algoId,
                    meta.name(),
                    meta.shortName(),
                    meta.isApprox(),
                    isTb ? BOUNDARY_TB_CAPACITY : BOUNDARY_LIMIT,
                    BOUNDARY_WINDOW_MS,
                    isTb ? BOUNDARY_TB_CAPACITY : null,
                    isTb ? BOUNDARY_TB_REFILL : null,
                    total,
                    allowed,
                    blocked,
                    total == 0 ? 0.0 : round1((blocked * 100.0) / total),
                    new RollingWindowJson(rw.maxInWindow(), rw.windowStartMs(), rw.windowEndMs(), rw.limit(), rw.excess()),
                    decisions
            ));
        }

        return new BoundaryBurstResponse(
                "boundary-burst",
                new BoundaryBurstScenario(
                        BOUNDARY_LIMIT,
                        BOUNDARY_WINDOW_MS,
                        BOUNDARY_TB_CAPACITY,
                        BOUNDARY_TB_REFILL,
                        BOUNDARY_BURST_TIMESTAMPS
                ),
                results,
                System.currentTimeMillis()
        );
    }

    public BenchmarkRunResponse runBenchmark(
            int requestCount,
            int limit,
            long windowMs,
            String pattern,
            long seed,
            int tokenBucketCapacity,
            double tokenBucketRefillRatePerSecond,
            boolean includeNaiveBaseline,
            int clientCount,
            Integer requestedReps,
            boolean recordHistory
    ) {
        Validation.validateWindowConfig(limit, windowMs);
        Validation.validateTokenBucketConfig(tokenBucketCapacity, tokenBucketRefillRatePerSecond);
        if (requestCount < 10 || requestCount > 100_000) {
            throw new RateLimitConfigException("requestCount must be between 10 and 100000.");
        }
        int clients = Math.max(1, clientCount);
        List<TrafficEvent> events = generateTraffic(requestCount, windowMs, pattern, seed, clients);

        int defaultReps = requestCount >= 50_000 ? 3 : 5;
        int repetitions = requestedReps != null ? Math.max(1, Math.min(requestedReps, 15)) : defaultReps;
        int warmupRuns = 1;

        List<String> algos = new ArrayList<>(PolicyService.SELECTABLE_ALGORITHMS);
        if (includeNaiveBaseline) {
            algos.add(NaiveLogLimiter.ALGORITHM_ID);
        }

        long spanMs = events.size() > 1
                ? events.get(events.size() - 1).timestampMs() - events.get(0).timestampMs()
                : 0L;

        Map<String, boolean[]> decisionMap = new HashMap<>();
        List<BenchmarkAlgorithmResult> results = new ArrayList<>();

        for (String algoId : algos) {
            int algoReps = NaiveLogLimiter.ALGORITHM_ID.equals(algoId) && requestCount >= 20_000 ? 1 : repetitions;

            // Warm-up run (excluded from measured timings)
            for (int w = 0; w < warmupRuns; w++) {
                RateLimiter warm = RateLimiterFactory.create(
                        algoId, limit, windowMs, tokenBucketCapacity, tokenBucketRefillRatePerSecond
                );
                for (TrafficEvent ev : events) {
                    warm.allow(ev.clientId(), ev.timestampMs());
                }
            }

            List<Double> timingsMs = new ArrayList<>(algoReps);
            int finalAllowed = 0;
            MemoryStats finalMem = new MemoryStats(0, 0, 0);
            int maxInWindowWorst = 0;
            Long bestStart = null;
            Long bestEnd = null;
            long heapDelta = 0L;
            boolean[] flags = new boolean[events.size()];

            Runtime runtime = Runtime.getRuntime();
            for (int r = 0; r < algoReps; r++) {
                boolean isLast = (r == algoReps - 1);
                RateLimiter limiter = RateLimiterFactory.create(
                        algoId, limit, windowMs, tokenBucketCapacity, tokenBucketRefillRatePerSecond
                );
                long heapBefore = isLast ? (runtime.totalMemory() - runtime.freeMemory()) : 0L;

                long startNs = System.nanoTime();
                int allowedCount = 0;
                for (int i = 0; i < events.size(); i++) {
                    TrafficEvent ev = events.get(i);
                    Decision d = limiter.allow(ev.clientId(), ev.timestampMs());
                    if (d.allowed()) {
                        allowedCount++;
                        if (isLast) flags[i] = true;
                    }
                }
                long endNs = System.nanoTime();
                timingsMs.add((endNs - startNs) / 1_000_000.0);

                if (isLast) {
                    long heapAfter = runtime.totalMemory() - runtime.freeMemory();
                    heapDelta = Math.max(0L, heapAfter - heapBefore);
                    finalAllowed = allowedCount;
                    finalMem = limiter.getMemoryStats();

                    Map<String, List<Long>> perClient = new HashMap<>();
                    for (int i = 0; i < events.size(); i++) {
                        if (flags[i]) {
                            perClient.computeIfAbsent(events.get(i).clientId(), k -> new ArrayList<>())
                                    .add(events.get(i).timestampMs());
                        }
                    }
                    for (List<Long> admittedList : perClient.values()) {
                        RollingWindowAnalyzer.RollingWindowResult rw =
                                RollingWindowAnalyzer.compute(admittedList, windowMs, limit);
                        if (rw.maxInWindow() > maxInWindowWorst) {
                            maxInWindowWorst = rw.maxInWindow();
                            bestStart = rw.windowStartMs();
                            bestEnd = rw.windowEndMs();
                        }
                    }
                }
            }

            decisionMap.put(algoId, flags);
            double totalMs = timingsMs.stream().mapToDouble(Double::doubleValue).sum();
            double medianMs = computeMedian(timingsMs);
            double minMs = timingsMs.stream().mapToDouble(Double::doubleValue).min().orElse(0.0);
            double maxMs = timingsMs.stream().mapToDouble(Double::doubleValue).max().orElse(0.0);
            int total = events.size();
            int blocked = total - finalAllowed;
            AlgoMeta meta = ALGO_META.get(algoId);

            results.add(new BenchmarkAlgorithmResult(
                    algoId,
                    meta.name(),
                    meta.shortName(),
                    meta.isApprox(),
                    meta.isBaseline(),
                    total,
                    finalAllowed,
                    blocked,
                    total == 0 ? 0.0 : round1((blocked * 100.0) / total),
                    new RollingWindowJson(maxInWindowWorst, bestStart, bestEnd, limit, Math.max(0, maxInWindowWorst - limit)),
                    round3(totalMs),
                    round3(medianMs),
                    round3(minMs),
                    round3(maxMs),
                    total == 0 ? 0.0 : round3((medianMs * 1000.0) / total),
                    algoReps,
                    warmupRuns,
                    new MemoryStatsJson(finalMem.clientsTracked(), finalMem.totalEntriesStored(), round2(finalMem.avgEntriesPerClient())),
                    heapDelta,
                    null,
                    null,
                    null
            ));
        }

        BenchmarkAlgorithmResult naiveRes = results.stream()
                .filter(r -> NaiveLogLimiter.ALGORITHM_ID.equals(r.algorithm()))
                .findFirst()
                .orElse(null);
        boolean[] naiveFlags = decisionMap.get(NaiveLogLimiter.ALGORITHM_ID);

        if (naiveRes != null && naiveFlags != null) {
            List<BenchmarkAlgorithmResult> enriched = new ArrayList<>(results.size());
            for (BenchmarkAlgorithmResult r : results) {
                boolean[] flags = decisionMap.get(r.algorithm());
                int mismatches = 0;
                for (int i = 0; i < flags.length; i++) {
                    if (flags[i] != naiveFlags[i]) mismatches++;
                }
                double accuracy = r.total() == 0 ? 100.0 : round2(((r.total() - mismatches) * 100.0) / r.total());
                Double speedup = r.execTimeMedianMs() > 0
                        ? round2(naiveRes.execTimeMedianMs() / r.execTimeMedianMs())
                        : null;
                enriched.add(new BenchmarkAlgorithmResult(
                        r.algorithm(), r.name(), r.shortName(), r.isApproximation(), r.isBaseline(),
                        r.total(), r.allowed(), r.blocked(), r.blockRate(), r.rollingWindow(),
                        r.execTimeTotalMs(), r.execTimeMedianMs(), r.execTimeMinMs(), r.execTimeMaxMs(),
                        r.avgExecUsPerRequest(), r.repetitions(), r.warmupRuns(), r.memory(), r.heapDeltaBytes(),
                        accuracy, mismatches, speedup
                ));
            }
            results = enriched;
        }

        BenchmarkRunResponse response = new BenchmarkRunResponse(
                "bench-" + System.currentTimeMillis() + "-" + runSeq.incrementAndGet(),
                System.currentTimeMillis(),
                spanMs,
                new BenchmarkConfigJson(
                        requestCount, limit, windowMs, pattern, seed,
                        tokenBucketCapacity, tokenBucketRefillRatePerSecond, clients, includeNaiveBaseline
                ),
                TIMING_METHOD,
                results
        );

        if (recordHistory) {
            synchronized (history) {
                history.addFirst(response);
                if (history.size() > MAX_HISTORY) {
                    history.removeLast();
                }
            }
        }
        return response;
    }

    public List<BenchmarkRunResponse> getHistory() {
        synchronized (history) {
            return new ArrayList<>(history);
        }
    }

    public void clearHistory() {
        synchronized (history) {
            history.clear();
        }
    }

    public SavedBenchmarkSuite getBaselineSuite() {
        SavedBenchmarkSuite current = cachedBaselineSuite;
        if (current != null) return current;
        synchronized (this) {
            if (cachedBaselineSuite != null) return cachedBaselineSuite;
            List<SavedBenchmarkDataset> datasets = List.of(
                    new SavedBenchmarkDataset(
                            "boundary-clustered-1k",
                            "Boundary-Clustered (1,000 req, 1 player)",
                            "Clusters arrivals tightly around epoch-aligned 10s resets.",
                            runBenchmark(1_000, 5, 10_000L, "boundary-clustered", 42L, 5, 0.5, true, 1, 5, false)
                    ),
                    new SavedBenchmarkDataset(
                            "spike-10k-100p",
                            "Sudden Spike (10,000 req, 100 players)",
                            "20% warm-up, 60% spike burst, 20% cool-down across 100 players.",
                            runBenchmark(10_000, 10, 10_000L, "spike", 42L, 10, 1.0, true, 100, 3, false)
                    ),
                    new SavedBenchmarkDataset(
                            "many-clients-100k",
                            "Many-Clients Scale (100,000 req, 1,000 players)",
                            "1,000 independent players with random seeded arrivals measuring O(1) vs O(n) memory.",
                            runBenchmark(100_000, 10, 10_000L, "random", 42L, 10, 1.0, true, 1_000, 1, false)
                    ),
                    new SavedBenchmarkDataset(
                            "log-scaling-10k-high-limit",
                            "Unpruned Log Growth (10,000 req, 1 player, limit 2,000/10s)",
                            "High limit so the naive log keeps 10,000 timestamps, exposing O(n) scan cost.",
                            runBenchmark(10_000, 2_000, 10_000L, "uniform", 42L, 2_000, 200.0, true, 1, 3, false)
                    )
            );
            String javaVer = "Java " + System.getProperty("java.version");
            String platform = System.getProperty("os.name") + " (" + System.getProperty("os.arch") + ")";
            cachedBaselineSuite = new SavedBenchmarkSuite(
                    Instant.now().toString(),
                    javaVer,
                    platform,
                    TIMING_METHOD,
                    datasets
            );
            return cachedBaselineSuite;
        }
    }

    private static double computeMedian(List<Double> values) {
        List<Double> sorted = new ArrayList<>(values);
        Collections.sort(sorted);
        int mid = sorted.size() / 2;
        if (sorted.size() % 2 == 1) return sorted.get(mid);
        return (sorted.get(mid - 1) + sorted.get(mid)) / 2.0;
    }

    private static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private static double round3(double v) {
        return Math.round(v * 1000.0) / 1000.0;
    }
}
