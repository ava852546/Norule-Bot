package com.norule.musicbot.domain.monitoring;

import java.time.Instant;
import java.util.Map;

public record JvmResourceSample(Instant timestamp, Double processCpu, Double systemCpu,
        long heapUsed, long heapCommitted, Long heapMax, long nonHeapUsed,
        Long gcCollections, Long gcCollectionMillis, boolean pauseAvailable,
        long pauseCount, double pauseTotalMillis, double pauseMaxMillis,
        int liveThreads, int daemonThreads, int peakThreads, Map<Thread.State, Integer> threadStates,
        Long directBufferBytes, Long processRssBytes, Long containerMemoryUsageBytes, Long containerMemoryLimitBytes,
        Double containerCpuCores, Long gcCollectionsTotal, Long gcCollectionMillisTotal) {
    public JvmResourceSample {
        threadStates = Map.copyOf(threadStates);
    }

    public JvmResourceSample(Instant timestamp, double processCpu, double systemCpu,
            long heapUsed, long heapCommitted, long heapMax, long nonHeapUsed,
            long gcCollections, long gcCollectionMillis, boolean pauseAvailable,
            long pauseCount, double pauseTotalMillis, double pauseMaxMillis,
            int liveThreads, int daemonThreads, int peakThreads, Map<Thread.State, Integer> threadStates) {
        this(timestamp, processCpu < 0 ? null : processCpu, systemCpu < 0 ? null : systemCpu, heapUsed, heapCommitted,
                heapMax < 0 ? null : heapMax, nonHeapUsed, gcCollections, gcCollectionMillis, pauseAvailable,
                pauseCount, pauseTotalMillis, pauseMaxMillis, liveThreads, daemonThreads, peakThreads, threadStates,
                null, null, null, null, null, null, null);
    }
}
