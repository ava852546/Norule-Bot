package com.norule.musicbot.bootstrap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** A single-writer collector with a bounded diagnostic and a last-good value for readers. */
final class MonitoringCollector<T> {
    private static final Logger LOGGER = LoggerFactory.getLogger(MonitoringCollector.class);
    private static final long LOG_INTERVAL = TimeUnit.MINUTES.toNanos(5);
    private final String name;
    private final long staleAfterNanos;
    private volatile Result<T> result = new Result<>(null, null, 0, Status.INITIALIZING, 0, null);
    private long lastLoggedAt;
    private String failureSignature;

    MonitoringCollector(String name, long staleAfterSeconds) {
        this.name = name;
        staleAfterNanos = Duration.ofSeconds(staleAfterSeconds).toNanos();
    }

    void collect(Supplier<T> action, Predicate<T> empty) {
        collect(action, empty, ignored -> null);
    }

    void collect(Supplier<T> action, Predicate<T> empty, java.util.function.Function<T, PartialFailure> partialFailure) {
        Result<T> previous = result;
        try {
            T value = action.get();
            PartialFailure partial = partialFailure.apply(value);
            if (partial != null) {
                recordFailure(value, Status.PARTIAL, partial, previous);
            } else {
                result = new Result<>(value, Instant.now(), System.nanoTime(), empty.test(value) ? Status.NO_DATA : Status.OK,
                        previous.failures(), previous.lastFailureAt());
                if (failureSignature != null) {
                    LOGGER.info("event=MONITORING_COLLECTOR_RECOVERED collector={} failures={}", name, previous.failures());
                    failureSignature = null;
                }
            }
        } catch (RuntimeException failure) {
            recordFailure(previous.value(), Status.FAILED, new PartialFailure(1, "-", failure), previous);
        }
    }

    private void recordFailure(T value, Status status, PartialFailure partial, Result<T> previous) {
        long now = System.nanoTime();
        Instant wallTime = Instant.now();
        boolean hasSample = status == Status.PARTIAL;
        long failures = previous.failures() + partial.count();
        result = new Result<>(value, hasSample ? wallTime : previous.sampledAt(),
                hasSample ? now : previous.sampledNanos(), status, failures, wallTime);
        RuntimeException failure = partial.cause();
        var stack = failure.getStackTrace();
        String signature = failure.getClass().getName() + (stack.length == 0 ? "" : stack[0].toString());
        if (!signature.equals(failureSignature)) {
            LOGGER.warn("event=MONITORING_COLLECTOR_FAILED collector={} subject={} failures={} lastFailureAt={}",
                    name, partial.subject(), failures, wallTime, failure);
            failureSignature = signature;
            lastLoggedAt = now;
        } else if (now - lastLoggedAt >= LOG_INTERVAL) {
            LOGGER.warn("event=MONITORING_COLLECTOR_STILL_FAILING collector={} failures={} lastFailureAt={}",
                    name, failures, wallTime);
            lastLoggedAt = now;
        }
    }

    T value() {
        return result.value();
    }

    T currentValue() {
        var snapshot = result;
        return snapshot.status() == Status.OK ? snapshot.value() : null;
    }

    String describe() {
        var snapshot = result;
        boolean stale = snapshot.sampledAt() != null && System.nanoTime() - snapshot.sampledNanos() > staleAfterNanos;
        return "collector=" + name + " status=" + snapshot.status() + " stale=" + stale
                + " sampledAt=" + snapshot.sampledAt() + " failures=" + snapshot.failures()
                + " lastFailureAt=" + snapshot.lastFailureAt() + " value=" + snapshot.value();
    }

    enum Status { INITIALIZING, NO_DATA, OK, PARTIAL, FAILED }

    record PartialFailure(int count, String subject, RuntimeException cause) { }

    private record Result<T>(T value, Instant sampledAt, long sampledNanos, Status status, long failures,
                             Instant lastFailureAt) { }
}
