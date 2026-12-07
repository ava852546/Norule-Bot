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
        if (total == 0) return new Sample(0, null, null);
        long rank = total - total / 20;
        for (int i = 0; i < BOUNDS.length; i++) {
            rank -= buckets[i];
            if (rank <= 0) return new Sample(total, millis.sum() / total, BOUNDS[i]);
        }
        return new Sample(total, millis.sum() / total, Long.MAX_VALUE);
    }

    public record Sample(long count, Long averageMs, Long p95Ms) { }
}
