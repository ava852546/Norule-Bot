package com.norule.musicbot.service.music;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;

/** Retains bounded fingerprints and counts. The throwable lives only in the emitted log event. */
public final class MusicFailureLog {
    private static final Logger LOG = LoggerFactory.getLogger(MusicFailureLog.class);
    private static final int MAX_GUILDS = 128;
    private final LinkedHashMap<Key, Window> windows = new LinkedHashMap<>();
    private final Clock clock;
    private final int capacity;
    private final long windowMillis;

    public MusicFailureLog() {
        this(Clock.systemUTC(), 256, Duration.ofMinutes(5));
    }

    MusicFailureLog(Clock clock, int capacity, Duration window) {
        this.clock = clock;
        this.capacity = capacity;
        this.windowMillis = window.toMillis();
    }

    public record Failure(String source, String configuredBackend, String actualBackend, String stage,
                          String category, Integer httpStatus, boolean retryable) { }

    public record Context(String requestId, String correlationId, long guildId, String videoId,
                          int retryCount, boolean fallbackAttempted, long durationMs) { }

    private record Key(String source, String backend, String stage, String category, Integer status, String rootType,
                       StackTraceElement origin, java.util.UUID messageFingerprint) { }

    private static final class Window {
        private final long startsAt;
        private final Set<Long> guilds = new HashSet<>();
        private long occurrences;
        private long suppressed;
        private boolean guildCountCapped;

        Window(long startsAt) { this.startsAt = startsAt; }
    }

    private record Summary(Key key, Window window) { }

    public void report(Failure failure, Context context, Throwable error) {
        Throwable root = error;
        for (int depth = 0; root != null && root.getCause() != null && depth < 32; depth++) root = root.getCause();
        String rootType = root == null ? "-" : root.getClass().getName();
        boolean fullTrace = error != null;
        boolean duplicate = false;
        Summary finished = null;
        Summary evicted = null;
        if (error != null && !failure.category().equals("UNKNOWN")) {
            StackTraceElement[] stack = root.getStackTrace();
            String normalizedMessage = java.util.Objects.toString(root.getMessage(), "")
                    .replaceAll("(?i)https?://\\S+", "<url>");
            Key key = new Key(failure.source(), failure.actualBackend(), failure.stage(), failure.category(), failure.httpStatus(),
                    rootType, stack.length == 0 ? null : stack[0], java.util.UUID.nameUUIDFromBytes(
                            normalizedMessage.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            boolean debug = LOG.isDebugEnabled();
            long now = clock.millis();
            synchronized (windows) {
                Window window = windows.get(key);
                if (window != null && now - window.startsAt >= windowMillis) {
                    finished = new Summary(key, windows.remove(key));
                    window = null;
                }
                if (window == null) {
                    if (windows.size() == capacity) {
                        var eldest = windows.pollFirstEntry();
                        evicted = new Summary(eldest.getKey(), eldest.getValue());
                    }
                    window = new Window(now);
                    windows.put(key, window);
                }
                duplicate = window.occurrences > 0;
                fullTrace = debug || !duplicate;
                window.occurrences++;
                if (!fullTrace) window.suppressed++;
                if (context.guildId() != 0 && !window.guilds.contains(context.guildId())) {
                    if (window.guilds.size() < MAX_GUILDS) window.guilds.add(context.guildId());
                    else window.guildCountCapped = true;
                }
            }
        }
        if (finished != null) logSummary(finished);
        if (evicted != null) logSummary(evicted);
        var event = duplicate ? LOG.atDebug() : LOG.atWarn();
        if (fullTrace) event.setCause(error);
        event.log("timestamp={} event=MUSIC_PLAYBACK_ERROR requestId={} correlationId={} guildId={} source={} videoId={} "
                        + "configuredBackend={} actualBackend={} stage={} failureCategory={} httpStatus={} rootCause={} "
                        + "retryable={} retryCount={} fallbackAttempted={} durationMs={}",
                clock.instant(), context.requestId(), context.correlationId(), context.guildId(), failure.source(),
                context.videoId(), failure.configuredBackend(), failure.actualBackend(), failure.stage(), failure.category(),
                failure.httpStatus(), rootType, failure.retryable(), context.retryCount(), context.fallbackAttempted(), context.durationMs());
    }

    public void flush(boolean closing) {
        long now = clock.millis();
        List<Summary> expired = new ArrayList<>();
        synchronized (windows) {
            windows.entrySet().removeIf(entry -> {
                if (!closing && now - entry.getValue().startsAt < windowMillis) return false;
                expired.add(new Summary(entry.getKey(), entry.getValue()));
                return true;
            });
        }
        expired.forEach(this::logSummary);
    }

    private void logSummary(Summary summary) {
        Key key = summary.key();
        Window window = summary.window();
        if (window.occurrences == 1) return;
        LOG.warn("event=MUSIC_ERROR_SUMMARY source={} actualBackend={} stage={} failureCategory={} httpStatus={} rootCause={} "
                        + "occurrences={} suppressedStackTraces={} affectedGuilds={} guildCountCapped={} windowSeconds={}",
                key.source(), key.backend(), key.stage(), key.category(), key.status(), key.rootType(), window.occurrences,
                window.suppressed, window.guilds.size(), window.guildCountCapped, windowMillis / 1000);
    }
}
