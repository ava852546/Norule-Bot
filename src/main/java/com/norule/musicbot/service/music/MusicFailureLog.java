package com.norule.musicbot.service.music;

import com.norule.musicbot.service.monitoring.RepeatedLogEvents;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.util.UUID;

/** Retains bounded fingerprints and counts. The throwable lives only in the emitted log event. */
public final class MusicFailureLog {
    private static final Logger LOG = LoggerFactory.getLogger(MusicFailureLog.class);
    private final RepeatedLogEvents<Key> events;
    private final Clock clock;

    public MusicFailureLog() {
        this(Clock.systemUTC(), RepeatedLogEvents.MUSIC_CAPACITY, RepeatedLogEvents.WINDOW);
    }

    MusicFailureLog(Clock clock, int capacity, Duration window) {
        this.clock = clock;
        events = new RepeatedLogEvents<>(clock, capacity, window, MusicFailureLog::logSummary);
    }

    public record Failure(String source, String configuredBackend, String actualBackend, String stage,
                          String category, Integer httpStatus, boolean retryable) { }

    public record Context(String requestId, String correlationId, long guildId, String videoId,
                          int retryCount, boolean fallbackAttempted, long durationMs) { }

    private record Key(Failure failure, String rootType, String reason, UUID fingerprint) { }

    public void report(Failure failure, Context context, Throwable error) {
        Throwable root = error;
        for (int depth = 0; root != null && root.getCause() != null && depth < 32; depth++) root = root.getCause();
        String rootType = root == null ? "-" : root.getClass().getName();
        String reason = root == null ? "-" : switch (String.valueOf(root.getMessage())) {
            case "SOURCE_COOLDOWN", "REQUEST_QUEUE_FULL", "REQUEST_WAIT_TIMEOUT", "PLAYBACK_ADMISSION_BUSY" -> root.getMessage();
            default -> "-";
        };
        var key = new Key(failure, rootType, reason, RepeatedLogEvents.exceptionFingerprint(error));
        if (events.duplicate(key, context.guildId(), context.correlationId())) return;
        var event = LOG.atWarn();
        if (error != null) event.setCause(error);
        event.log("timestamp={} event=MUSIC_PLAYBACK_ERROR requestId={} correlationId={} guildId={} source={} videoId={} "
                        + "configuredBackend={} actualBackend={} stage={} failureCategory={} httpStatus={} rootCause={} "
                        + "retryable={} retryCount={} fallbackAttempted={} durationMs={} reason={}",
                clock.instant(), context.requestId(), context.correlationId(), context.guildId(), failure.source(),
                context.videoId(), failure.configuredBackend(), failure.actualBackend(), failure.stage(), failure.category(),
                failure.httpStatus(), rootType, failure.retryable(), context.retryCount(), context.fallbackAttempted(), context.durationMs(), reason);
    }

    public void flush(boolean closing) {
        events.flush(closing);
    }

    private static void logSummary(RepeatedLogEvents.Summary<Key> summary) {
        var key = summary.key();
        var failure = key.failure();
        LOG.warn("event=MUSIC_ERROR_SUMMARY source={} actualBackend={} stage={} failureCategory={} httpStatus={} rootCause={} "
                        + "occurrences={} suppressedStackTraces={} affectedGuilds={} guildCountCapped={} windowSeconds={} "
                        + "correlationId={} reason={}",
                failure.source(), failure.actualBackend(), failure.stage(), failure.category(), failure.httpStatus(),
                key.rootType(), summary.count(), key.fingerprint() == null ? 0 : summary.count() - 1, summary.affectedGuilds(),
                summary.guildCountCapped(), summary.windowSeconds(), summary.correlationId(), key.reason());
    }
}
