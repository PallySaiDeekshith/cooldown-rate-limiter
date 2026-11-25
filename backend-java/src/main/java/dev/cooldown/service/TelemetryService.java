package dev.cooldown.service;

import dev.cooldown.engine.RateLimitCheckResult;
import dev.cooldown.model.ApiModels.*;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

@Service
public class TelemetryService {
    private static final int MAX_FEED_ENTRIES = 500;
    private static final long BUCKET_SIZE_MS = 5000L;
    private static final int MAX_BUCKETS = 24;
    private static final DateTimeFormatter CLOCK_FMT = DateTimeFormatter.ofPattern("HH:mm:ss");

    private static final class MutableCounters {
        long total;
        long allowed;
        long blocked;
        double totalProcessingMs;
        long realTotal;
        long simulatedTotal;
    }

    private final Map<String, MutableCounters> counters = new ConcurrentHashMap<>();
    private final Deque<RecordedRequestEntry> feed = new ArrayDeque<>();
    private final AtomicLong sequence = new AtomicLong(0);

    public TelemetryService() {
        resetAll();
    }

    public static DecisionJson toDecisionJson(RateLimitCheckResult res) {
        return new DecisionJson(
                res.decision().allowed(),
                res.algorithm(),
                res.clientId(),
                res.timestampMs(),
                res.decision().limit(),
                res.decision().remaining(),
                res.decision().retryAfterMs(),
                res.resetAtMs(),
                res.estimatedCount(),
                res.windowStartMs(),
                res.tokensRemaining()
        );
    }

    public synchronized RecordedRequestEntry record(
            String apiId,
            String endpoint,
            String method,
            String playerId,
            String algorithm,
            RateLimitCheckResult result,
            int statusCode,
            double processingMs,
            boolean simulated,
            long recordedAtMs
    ) {
        String id = "req-" + sequence.incrementAndGet();
        RecordedRequestEntry entry = new RecordedRequestEntry(
                id,
                apiId,
                endpoint,
                method,
                playerId,
                algorithm,
                toDecisionJson(result),
                statusCode,
                round4(processingMs),
                simulated,
                recordedAtMs
        );

        MutableCounters c = counters.computeIfAbsent(apiId, k -> new MutableCounters());
        c.total++;
        if (result.decision().allowed()) c.allowed++;
        else c.blocked++;
        c.totalProcessingMs += processingMs;
        if (simulated) c.simulatedTotal++;
        else c.realTotal++;

        feed.addFirst(entry);
        if (feed.size() > MAX_FEED_ENTRIES) {
            feed.removeLast();
        }
        return entry;
    }

    public synchronized ApiStatsSummary getApiSummary(String apiId, int clientsTracked) {
        MutableCounters c = counters.getOrDefault(apiId, new MutableCounters());
        return new ApiStatsSummary(
                c.total,
                c.allowed,
                c.blocked,
                c.total == 0 ? 0.0 : round1((c.blocked * 100.0) / c.total),
                c.total == 0 ? 0.0 : round4(c.totalProcessingMs / c.total),
                c.realTotal,
                c.simulatedTotal,
                clientsTracked
        );
    }

    public synchronized OverviewStatsResponse buildOverview(PolicyService policyService) {
        long total = 0, allowed = 0, blocked = 0, real = 0, simulated = 0;
        double totalProc = 0;

        for (MutableCounters c : counters.values()) {
            total += c.total;
            allowed += c.allowed;
            blocked += c.blocked;
            totalProc += c.totalProcessingMs;
            real += c.realTotal;
            simulated += c.simulatedTotal;
        }

        List<GamingApiStatus> apis = new ArrayList<>();
        for (PolicyService.ActiveApiPolicy active : policyService.getAllPolicies()) {
            int tracked = policyService.getLimiter(active.preset().id()).getMemoryStats().clientsTracked();
            ApiStatsSummary summary = getApiSummary(active.preset().id(), tracked);
            String status = summary.total() == 0
                    ? "healthy"
                    : summary.blockRate() >= 40.0
                            ? "heavy-blocking"
                            : summary.blockRate() >= 15.0 ? "throttling" : "healthy";
            apis.add(new GamingApiStatus(active.preset(), active.algorithm(), active.config(), summary, status));
        }

        return new OverviewStatsResponse(
                total,
                allowed,
                blocked,
                total == 0 ? 0.0 : round1((blocked * 100.0) / total),
                total == 0 ? 0.0 : round4(totalProc / total),
                real,
                simulated,
                policyService.getTotalActiveClients(),
                getTrafficSeries(),
                apis
        );
    }

    public synchronized List<TrafficTimeBucket> getTrafficSeries() {
        if (feed.isEmpty()) return List.of();
        Map<Long, long[]> buckets = new TreeMap<>();
        for (RecordedRequestEntry entry : feed) {
            long start = Math.floorDiv(entry.recordedAtMs(), BUCKET_SIZE_MS) * BUCKET_SIZE_MS;
            long[] arr = buckets.computeIfAbsent(start, k -> new long[5]);
            arr[0]++; // incoming
            if (entry.decision().allowed()) arr[1]++;
            else arr[2]++;
            if (entry.simulated()) arr[4]++;
            else arr[3]++;
        }

        List<TrafficTimeBucket> list = new ArrayList<>();
        for (Map.Entry<Long, long[]> e : buckets.entrySet()) {
            String label = Instant.ofEpochMilli(e.getKey()).atZone(ZoneId.systemDefault()).format(CLOCK_FMT);
            long[] a = e.getValue();
            list.add(new TrafficTimeBucket(label, e.getKey(), a[0], a[1], a[2], a[3], a[4]));
        }
        if (list.size() > MAX_BUCKETS) {
            return list.subList(list.size() - MAX_BUCKETS, list.size());
        }
        return list;
    }

    public synchronized List<RecordedRequestEntry> getRecentRequests(String apiId, String playerId, int limit) {
        int cap = Math.min(Math.max(limit, 1), MAX_FEED_ENTRIES);
        List<RecordedRequestEntry> out = new ArrayList<>();
        for (RecordedRequestEntry entry : feed) {
            if (apiId != null && !apiId.isBlank() && !apiId.equals(entry.apiId())) continue;
            if (playerId != null && !playerId.isBlank() && !playerId.equals(entry.playerId())) continue;
            out.add(entry);
            if (out.size() >= cap) break;
        }
        return out;
    }

    public synchronized void resetPlayer(String apiId, String playerId) {
        feed.removeIf(e -> apiId.equals(e.apiId()) && playerId.equals(e.playerId()));
    }

    public synchronized void clearSimulated() {
        feed.removeIf(RecordedRequestEntry::simulated);
        // Recompute counters strictly from remaining real entries so repeated demo traffic never piles up.
        counters.clear();
        for (GamingApiPreset preset : PolicyService.PRESETS) {
            counters.put(preset.id(), new MutableCounters());
        }
        for (RecordedRequestEntry entry : feed) {
            MutableCounters c = counters.computeIfAbsent(entry.apiId(), k -> new MutableCounters());
            c.total++;
            if (entry.decision().allowed()) c.allowed++;
            else c.blocked++;
            c.totalProcessingMs += entry.processingMs();
            c.realTotal++;
        }
    }

    public synchronized void resetApi(String apiId) {
        counters.put(apiId, new MutableCounters());
        feed.removeIf(e -> apiId.equals(e.apiId()));
    }

    public synchronized void resetAll() {
        counters.clear();
        for (GamingApiPreset preset : PolicyService.PRESETS) {
            counters.put(preset.id(), new MutableCounters());
        }
        feed.clear();
    }

    private static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }

    private static double round4(double v) {
        return Math.round(v * 10_000.0) / 10_000.0;
    }
}
