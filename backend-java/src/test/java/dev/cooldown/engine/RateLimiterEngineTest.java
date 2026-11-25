package dev.cooldown.engine;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class RateLimiterEngineTest {

    private static final long[] BOUNDARY_TIMESTAMPS = {
            8000, 8100, 8200, 8300, 8400, 10000, 10100, 10200, 10300, 10400
    };

    @Test
    void boundaryBurstMatchesExpectedCountsAcrossAllAlgorithms() {
        FixedWindowLimiter fw = new FixedWindowLimiter(5, 10_000L);
        SlidingWindowLimiter swc = new SlidingWindowLimiter(5, 10_000L);
        TokenBucketLimiter tb = new TokenBucketLimiter(5, 0.5);
        NaiveLogLimiter naive = new NaiveLogLimiter(5, 10_000L);

        List<Long> fwAdmitted = new ArrayList<>();
        List<Long> swcAdmitted = new ArrayList<>();
        List<Long> tbAdmitted = new ArrayList<>();
        List<Long> naiveAdmitted = new ArrayList<>();

        for (long ts : BOUNDARY_TIMESTAMPS) {
            if (fw.allow("p1", ts).allowed()) fwAdmitted.add(ts);
            if (swc.allow("p1", ts).allowed()) swcAdmitted.add(ts);
            if (tb.allow("p1", ts).allowed()) tbAdmitted.add(ts);
            if (naive.allow("p1", ts).allowed()) naiveAdmitted.add(ts);
        }

        assertEquals(10, fwAdmitted.size());
        assertEquals(5, swcAdmitted.size());
        assertEquals(6, tbAdmitted.size());
        assertEquals(5, naiveAdmitted.size());

        assertEquals(10, RollingWindowAnalyzer.compute(fwAdmitted, 10_000L, 5).maxInWindow());
        assertEquals(5, RollingWindowAnalyzer.compute(fwAdmitted, 10_000L, 5).excess());
        assertEquals(5, RollingWindowAnalyzer.compute(swcAdmitted, 10_000L, 5).maxInWindow());
        assertEquals(0, RollingWindowAnalyzer.compute(swcAdmitted, 10_000L, 5).excess());
        assertEquals(6, RollingWindowAnalyzer.compute(tbAdmitted, 10_000L, 5).maxInWindow());
        assertEquals(1, RollingWindowAnalyzer.compute(tbAdmitted, 10_000L, 5).excess());
        assertEquals(5, RollingWindowAnalyzer.compute(naiveAdmitted, 10_000L, 5).maxInWindow());
    }

    @Test
    void rapidEightRequestBurstAllowsFiveThenBlocksThree() {
        List<RateLimiter> limiters = List.of(
                new FixedWindowLimiter(5, 10_000L),
                new SlidingWindowLimiter(5, 10_000L),
                new TokenBucketLimiter(5, 0.5)
        );
        for (RateLimiter limiter : limiters) {
            for (int i = 0; i < 8; i++) {
                Decision d = limiter.allow("player-1", 1000L + i * 50L);
                assertEquals(i < 5, d.allowed(), limiter.algorithmId() + " failed at req " + (i + 1));
                assertEquals(i < 5 ? 4 - i : 0, d.remaining());
            }
        }
    }

    @Test
    void tokenBucketRefillsAccuratelyWithoutMilliTokenDriftAndCapsAtCapacity() {
        TokenBucketLimiter bucket = new TokenBucketLimiter(1, 0.5);
        assertTrue(bucket.allow("p1", 0L).allowed());
        for (long t = 1L; t < 2000L; t++) {
            assertFalse(bucket.allow("p1", t).allowed(), "Should be blocked at " + t + "ms");
        }
        assertTrue(bucket.allow("p1", 2000L).allowed());

        // Idle cap check
        TokenBucketLimiter capped = new TokenBucketLimiter(3, 1.0);
        assertTrue(capped.allow("p2", 0L).allowed());
        assertTrue(capped.allow("p2", 0L).allowed());
        Decision afterIdle = capped.allow("p2", 60_000L);
        assertTrue(afterIdle.allowed());
        assertEquals(2, afterIdle.remaining());
    }

    @Test
    void fixedWindowResetsAtBoundaryAndIgnoresBackwardsSkew() {
        FixedWindowLimiter fw = new FixedWindowLimiter(2, 10_000L);
        assertTrue(fw.allow("p1", 9999L).allowed());
        assertTrue(fw.allow("p1", 9999L).allowed());
        assertFalse(fw.allow("p1", 9999L).allowed());

        Decision next = fw.allow("p1", 10_000L);
        assertTrue(next.allowed());
        assertEquals(1, next.remaining());

        // Backwards clock skew must not reset active window.
        assertTrue(fw.allow("p1", 15_000L).allowed());
        assertFalse(fw.allow("p1", 5_000L).allowed());
    }

    @Test
    void slidingWindowClearsPreviousCountAfterFullIdleWindowAndDecaysExactly() {
        SlidingWindowLimiter swc = new SlidingWindowLimiter(5, 10_000L);
        for (int i = 0; i < 5; i++) {
            assertTrue(swc.allow("p1", 8000L + i * 100L).allowed());
        }
        assertFalse(swc.allow("p1", 11_999L).allowed());
        assertTrue(swc.allow("p1", 12_000L).allowed());

        // Skip more than one full window: previousCount must clear to 0.
        Decision afterGap = swc.allow("p1", 30_000L);
        assertTrue(afterGap.allowed());
        assertEquals(4, afterGap.remaining());
    }

    @Test
    void keepsStateIndependentPerPlayer() {
        FixedWindowLimiter fw = new FixedWindowLimiter(1, 10_000L);
        assertTrue(fw.allow("alice", 0L).allowed());
        assertFalse(fw.allow("alice", 100L).allowed());
        assertTrue(fw.allow("bob", 100L).allowed());

        assertTrue(fw.resetClient("alice"));
        assertTrue(fw.allow("alice", 200L).allowed());
        assertFalse(fw.allow("bob", 200L).allowed());
    }

    @Test
    void concurrentRequestsForSamePlayerNeverBypassLimit() throws InterruptedException {
        int threads = 20;
        List<RateLimiter> limiters = List.of(
                new FixedWindowLimiter(5, 10_000L),
                new SlidingWindowLimiter(5, 10_000L),
                new TokenBucketLimiter(5, 0.5)
        );

        for (RateLimiter limiter : limiters) {
            ExecutorService pool = Executors.newFixedThreadPool(threads);
            CountDownLatch start = new CountDownLatch(1);
            CountDownLatch done = new CountDownLatch(threads);
            AtomicInteger allowed = new AtomicInteger();

            for (int i = 0; i < threads; i++) {
                pool.submit(() -> {
                    try {
                        start.await();
                        if (limiter.allow("hot-player", 1000L).allowed()) {
                            allowed.incrementAndGet();
                        }
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    } finally {
                        done.countDown();
                    }
                });
            }

            start.countDown();
            assertTrue(done.await(5, TimeUnit.SECONDS));
            pool.shutdownNow();
            assertEquals(5, allowed.get(), limiter.algorithmId() + " suffered a concurrency race!");
        }
    }
}
