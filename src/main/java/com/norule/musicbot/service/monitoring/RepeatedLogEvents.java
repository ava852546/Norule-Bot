package com.norule.musicbot.service.monitoring;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

/** Bounded first-event-wins windows. Never retain throwables or invoke a logger under the map lock. */
public final class RepeatedLogEvents<K> {
    public static final Duration WINDOW = Duration.ofSeconds(60);
    public static final int MUSIC_CAPACITY = 256;
    public static final int GENERAL_CAPACITY = 4096 - MUSIC_CAPACITY;
    private static final int MAX_GUILDS = 128;
    private final LinkedHashMap<K, Window<K>> windows = new LinkedHashMap<>();
    private final Clock clock;
    private final int capacity;
    private final long windowMillis;
    private final Consumer<Summary<K>> output;

    public record Summary<K>(K key, long count, int affectedGuilds, boolean guildCountCapped,
                             String correlationId, long windowSeconds) { }

    private static final class Window<K> {
        final K key;
        final long startsAt;
        final Set<Long> guilds = new HashSet<>();
        String correlationId;
        long occurrences;
        boolean capped;

        Window(K key, long startsAt) {
            this.key = key;
            this.startsAt = startsAt;
        }
    }

    public RepeatedLogEvents(Clock clock, int capacity, Duration window, Consumer<Summary<K>> output) {
        this.clock = clock;
        this.capacity = capacity;
        this.windowMillis = window.toMillis();
        this.output = output;
    }

    public boolean duplicate(K key, long guild, String correlationId) {
        Window<K> finished = null;
        boolean duplicate;
        synchronized (windows) {
            long now = clock.millis();
            var current = windows.get(key);
            if (current != null && now - current.startsAt >= windowMillis) {
                finished = windows.remove(key);
                current = null;
            }
            duplicate = current != null;
            if (!duplicate) {
                if (windows.size() == capacity) finished = windows.pollFirstEntry().getValue();
                current = new Window<>(key, now);
                windows.put(key, current);
            }
            current.occurrences++;
            if (current.correlationId == null && correlationId != null && !"-".equals(correlationId)) {
                current.correlationId = correlationId;
            }
            if (guild != 0 && !current.guilds.contains(guild)) {
                if (current.guilds.size() < MAX_GUILDS) current.guilds.add(guild);
                else current.capped = true;
            }
        }
        summarize(finished);
        return duplicate;
    }

    public void flush(boolean closing) {
        var expired = new ArrayList<Window<K>>();
        synchronized (windows) {
            long now = clock.millis();
            while (!windows.isEmpty()) {
                if (!closing && now - windows.firstEntry().getValue().startsAt < windowMillis) break;
                expired.add(windows.pollFirstEntry().getValue());
            }
        }
        expired.forEach(this::summarize);
    }

    private void summarize(Window<K> window) {
        if (window == null || window.occurrences < 2) return;
        output.accept(new Summary<>(window.key, window.occurrences, window.guilds.size(), window.capped,
                window.correlationId == null ? "-" : window.correlationId, windowMillis / 1000));
    }

    public static UUID fingerprint(String text) {
        return UUID.nameUUIDFromBytes(text.getBytes(StandardCharsets.UTF_8));
    }

    public static UUID exceptionFingerprint(Throwable error) {
        if (error == null) return null;
        // Include nested and suppressed types without formatting a full stack trace for each repeat.
        var trace = new StringBuilder();
        var causes = new ArrayDeque<Throwable>();
        causes.add(error);
        for (int i = 0; i < 64 && !causes.isEmpty(); i++) {
            var cause = causes.removeFirst();
            trace.append(cause.getClass().getName()).append(':').append(Arrays.hashCode(cause.getStackTrace()))
                    .append(':').append(String.valueOf(cause.getMessage()).replaceAll("(?i)https?://\\S+", "<url>"))
                    .append('\n');
            if (cause.getCause() != null) causes.add(cause.getCause());
            for (var suppressed : cause.getSuppressed()) {
                if (causes.size() >= 64) break;
                causes.add(suppressed);
            }
        }
        return fingerprint(trace.toString());
    }
}
