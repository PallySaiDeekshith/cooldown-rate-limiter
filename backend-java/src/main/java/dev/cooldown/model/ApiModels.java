package dev.cooldown.model;

import java.util.List;
import java.util.Map;

public final class ApiModels {
    private ApiModels() {
    }

    public record RateLimitPolicyConfig(
            int limit,
            long windowMs,
            int capacity,
            double refillRatePerSecond
    ) {
    }

    public record GamingApiPreset(
            String id,
            String name,
            String shortName,
            String method,
            String endpoint,
            String description,
            String recommendedAlgorithm,
            String recommendationReason,
            String defaultAlgorithm,
            RateLimitPolicyConfig defaultConfig
    ) {
    }

    public record ApiStatsSummary(
            long total,
            long allowed,
            long blocked,
            double blockRate,
            double avgProcessingMs,
            long realTotal,
            long simulatedTotal,
            int clientsTracked
    ) {
    }

    public record GamingApiStatus(
            GamingApiPreset preset,
            String algorithm,
            RateLimitPolicyConfig config,
            ApiStatsSummary stats,
            String status
    ) {
    }

    public record TrafficTimeBucket(
            String bucketLabel,
            long bucketStartMs,
            long incoming,
            long allowed,
            long blocked,
            long realIncoming,
            long simulatedIncoming
    ) {
    }

    public record DecisionJson(
            boolean allowed,
            String algorithm,
            String clientId,
            long timestampMs,
            int limit,
            int remaining,
            long retryAfterMs,
            long resetAtMs,
            Double estimatedCount,
            Long windowStartMs,
            Double tokensRemaining
    ) {
    }

    public record RecordedRequestEntry(
            String id,
            String apiId,
            String endpoint,
            String method,
            String playerId,
            String algorithm,
            DecisionJson decision,
            int statusCode,
            double processingMs,
            boolean simulated,
            long recordedAtMs
    ) {
    }

    public record OverviewStatsResponse(
            long totalRequests,
            long allowed,
            long blocked,
            double blockRate,
            double avgProcessingMs,
            long realRequests,
            long simulatedRequests,
            int activeClients,
            List<TrafficTimeBucket> trafficSeries,
            List<GamingApiStatus> apis
    ) {
    }

    public record HealthResponse(
            String status,
            String service,
            double uptimeSeconds,
            long timestampMs,
            String storageAdapter,
            String runtimeVersion,
            int apiCount
    ) {
    }

    public record RollingWindowJson(
            int maxInWindow,
            Long windowStartMs,
            Long windowEndMs,
            Integer limit,
            int excess
    ) {
    }

    public record BoundaryBurstAlgorithmResult(
            String algorithm,
            String name,
            String shortName,
            boolean isApproximation,
            int configuredLimit,
            long windowMs,
            Integer capacity,
            Double refillRatePerSecond,
            int total,
            int allowed,
            int blocked,
            double blockRate,
            RollingWindowJson rollingWindow,
            List<DecisionJson> decisions
    ) {
    }

    public record BoundaryBurstScenario(
            int limit,
            long windowMs,
            int tokenBucketCapacity,
            double tokenBucketRefillRatePerSecond,
            List<Long> timestampsMs
    ) {
    }

    public record BoundaryBurstResponse(
            String mode,
            BoundaryBurstScenario scenario,
            List<BoundaryBurstAlgorithmResult> results,
            long executedAtMs
    ) {
    }

    public record BotAttackPlayerResult(
            String playerId,
            String role,
            int sent,
            int allowed,
            int blocked,
            double blockRate,
            List<DecisionJson> decisions
    ) {
    }

    public record BotAttackTotals(int sent, int allowed, int blocked, double blockRate) {
    }

    public record BotAttackResponse(
            String mode,
            String apiId,
            String algorithm,
            RateLimitPolicyConfig config,
            boolean simulated,
            List<BotAttackPlayerResult> players,
            BotAttackTotals totals,
            long executedAtMs
    ) {
    }

    public record MemoryStatsJson(
            int clientsTracked,
            long totalEntriesStored,
            double avgEntriesPerClient
    ) {
    }

    public record BenchmarkAlgorithmResult(
            String algorithm,
            String name,
            String shortName,
            boolean isApproximation,
            boolean isBaseline,
            int total,
            int allowed,
            int blocked,
            double blockRate,
            RollingWindowJson rollingWindow,
            double execTimeTotalMs,
            double execTimeMedianMs,
            double execTimeMinMs,
            double execTimeMaxMs,
            double avgExecUsPerRequest,
            int repetitions,
            int warmupRuns,
            MemoryStatsJson memory,
            long heapDeltaBytes,
            Double accuracyVsNaive,
            Integer decisionMismatchesVsNaive,
            Double speedupVsNaive
    ) {
    }

    public record BenchmarkConfigJson(
            int requestCount,
            int limit,
            long windowMs,
            String pattern,
            long seed,
            int tokenBucketCapacity,
            double tokenBucketRefillRatePerSecond,
            int clientCount,
            boolean includeNaiveBaseline
    ) {
    }

    public record BenchmarkRunResponse(
            String runId,
            long executedAtMs,
            long simulatedSpanMs,
            BenchmarkConfigJson config,
            String timingMethod,
            List<BenchmarkAlgorithmResult> results
    ) {
    }

    public record SavedBenchmarkDataset(
            String id,
            String label,
            String description,
            BenchmarkRunResponse run
    ) {
    }

    public record SavedBenchmarkSuite(
            String generatedAt,
            String runtimeVersion,
            String platform,
            String timingMethod,
            List<SavedBenchmarkDataset> datasets
    ) {
    }

    public record ApiErrorDetail(String code, String message, Object details) {
    }

    public record ApiErrorResponse(ApiErrorDetail error) {
    }

    public record PolicyUpdateRequest(String algorithm, Map<String, Object> config) {
    }

    public record ResetRequest(String scope, String apiId, String playerId, Boolean clearTelemetry) {
    }

    public record ResetResponse(
            boolean ok,
            String scope,
            String apiId,
            String playerId,
            boolean cleared,
            boolean telemetryCleared,
            String message
    ) {
    }
}
