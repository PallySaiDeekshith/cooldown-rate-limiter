package dev.cooldown.engine;

import java.util.Arrays;
import java.util.List;

/**
 * Computes the maximum number of admitted requests occurring in any half-open
 * rolling interval [t, t + windowMs) using an O(n) two-pointer sliding pass.
 */
public final class RollingWindowAnalyzer {

    public record RollingWindowResult(
            int maxInWindow,
            Long windowStartMs,
            Long windowEndMs,
            Integer limit,
            int excess
    ) {
    }

    private RollingWindowAnalyzer() {
    }

    public static RollingWindowResult compute(List<Long> admittedTimestamps, long windowMs, Integer limit) {
        if (windowMs < 1) {
            throw new IllegalArgumentException("windowMs must be >= 1, received: " + windowMs);
        }
        int n = admittedTimestamps.size();
        if (n == 0) {
            return new RollingWindowResult(0, null, null, limit, 0);
        }

        long[] ts = new long[n];
        boolean sorted = true;
        for (int i = 0; i < n; i++) {
            long val = admittedTimestamps.get(i);
            ts[i] = val;
            if (i > 0 && val < ts[i - 1]) {
                sorted = false;
            }
        }
        if (!sorted) {
            Arrays.sort(ts);
        }

        int right = 0;
        int maxInWindow = 0;
        Long bestStart = null;

        for (int left = 0; left < n; left++) {
            long start = ts[left];
            long endExclusive = start + windowMs;
            while (right < n && ts[right] < endExclusive) {
                right++;
            }
            int count = right - left;
            if (count > maxInWindow) {
                maxInWindow = count;
                bestStart = start;
            }
        }

        int excess = limit != null ? Math.max(0, maxInWindow - limit) : 0;
        return new RollingWindowResult(
                maxInWindow,
                bestStart,
                bestStart != null ? bestStart + windowMs : null,
                limit,
                excess
        );
    }
}
