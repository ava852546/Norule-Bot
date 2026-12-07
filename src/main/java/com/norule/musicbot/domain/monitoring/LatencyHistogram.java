package com.norule.musicbot.domain.monitoring;

import java.util.Arrays;
import java.util.concurrent.atomic.LongAdder;
import java.util.stream.IntStream;

/** Fixed-size cumulative latency histogram. Percentiles are bucket upper bounds. */
public final class LatencyHistogram {
    private static final long[] BOUNDS = {1, 5, 10, 25, 50, 100, 250, 500, 1_000, 2_500, 5_000, 15_000, 60_000};
    private final LongAdder[] counts = IntStream.rangeClosed(0, BOUNDS.length).mapToObj(i -> new LongAdder()).toArray(LongAdder[]::new);
    private final LongAdder millis = new LongAdder();

    public void record(long durationMs) {
        long duration = Math.max(0, durationMs);
        int bucket = Arrays.binarySearch(BOUNDS, duration);
        millis.add(duration);
        counts[bucket < 0 ? -bucket - 1 : bucket].increment();
    }

    public Sample sample() {
        long[] buckets = Arrays.stream(counts).mapToLong(LongAdder::sum).toArray();
        long total = Arrays.stream(buckets).sum();
        return new Sample(total, total == 0 ? null : millis.sum() / total,
                bucketUpperBound(BOUNDS, buckets, total, 95), bucketUpperBound(BOUNDS, buckets, total, 50),
                bucketUpperBound(BOUNDS, buckets, total, 99), total > 0 && total < 20, "BUCKET_UPPER_BOUND");
    }

    public static Long bucketUpperBound(long[] bounds, long[] buckets, long total, int percentile) {
        if (total == 0) return null;
        int complement = 100 - percentile;
        long rank = total - ((total / 100) * complement + (total % 100) * complement / 100);
        for (int i = 0; i < bounds.length; i++) {
            rank -= buckets[i];
            if (rank <= 0) return bounds[i];
        }
        return null; // Open-ended last bucket.
    }

    public record Sample(long count, Long averageMs, Long p95Ms, Long p50Ms, Long p99Ms,
                         boolean smallSample, String percentileMethod) { }
}
