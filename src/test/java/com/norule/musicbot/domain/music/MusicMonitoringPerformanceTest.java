package com.norule.musicbot.domain.music;

import org.junit.jupiter.api.Test;

import java.lang.management.ManagementFactory;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;

class MusicMonitoringPerformanceTest {
    private static final int REQUESTS = 100_000;
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-07T00:00:00Z"), ZoneOffset.UTC);

    @Test
    void measuresSyntheticPlaybackWithAndWithoutMetrics() {
        var threads = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        for (int i = 0; i < 4; i++) {
            measure(threads, false);
            measure(threads, true);
        }
        var baseline = new Measurement[5];
        var observed = new Measurement[5];
        for (int i = 0; i < baseline.length; i++) {
            baseline[i] = measure(threads, false);
            observed[i] = measure(threads, true);
        }
        System.out.printf("MUSIC_MONITORING_BENCH requestsPerRun=%d runs=%d disabledCpuNsPerRequest=%d "
                        + "enabledCpuNsPerRequest=%d disabledAllocatedBytesPerRequest=%d enabledAllocatedBytesPerRequest=%d%n",
                REQUESTS, baseline.length, medianCpu(baseline), medianCpu(observed), medianBytes(baseline), medianBytes(observed));
    }

    private static Measurement measure(com.sun.management.ThreadMXBean threads, boolean enabled) {
        var metrics = enabled ? new MusicPlaybackMetrics(CLOCK, 4_096) : null;
        long id = Thread.currentThread().threadId();
        long startBytes = threads.getThreadAllocatedBytes(id);
        long startCpu = threads.getCurrentThreadCpuTime();
        int played = 0;
        for (int i = 0; i < REQUESTS; i++) {
            boolean success = i % 20 != 0;
            if (success) played++;
            if (metrics == null) continue;
            var request = metrics.begin(MusicPlaybackMetrics.Source.YOUTUBE, i % 521 + 1, "benchmark");
            request.metadata(MusicPlaybackMetrics.Backend.YOUTUBE_SOURCE, true);
            request.attach();
            request.attempt(MusicPlaybackMetrics.Backend.YOUTUBE_SOURCE);
            if (success) request.audioFrame(MusicPlaybackMetrics.Backend.YOUTUBE_SOURCE);
            else request.failure();
            if ((i & 255) == 255) metrics.collect();
        }
        if (metrics != null) metrics.collect();
        long cpu = threads.getCurrentThreadCpuTime() - startCpu;
        long bytes = threads.getThreadAllocatedBytes(id) - startBytes;
        assertEquals(95_000, played);
        if (metrics != null) {
            var result = metrics.snapshot(MusicPlaybackMetrics.Period.SINCE_START);
            assertEquals(0L, result.droppedEvents());
            assertEquals(played, result.sources().get(MusicPlaybackMetrics.Source.YOUTUBE).count(MusicPlaybackMetrics.Counter.PLAYED));
        }
        return new Measurement(cpu / REQUESTS, bytes / REQUESTS);
    }

    private static long medianCpu(Measurement[] values) {
        return Arrays.stream(values).mapToLong(Measurement::cpu).sorted().toArray()[values.length / 2];
    }

    private static long medianBytes(Measurement[] values) {
        return Arrays.stream(values).mapToLong(Measurement::bytes).sorted().toArray()[values.length / 2];
    }

    private record Measurement(long cpu, long bytes) { }
}
