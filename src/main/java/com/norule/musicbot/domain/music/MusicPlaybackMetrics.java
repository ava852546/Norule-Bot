package com.norule.musicbot.domain.music;

import com.norule.musicbot.domain.monitoring.LatencyHistogram;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.BitSet;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.atomic.LongAdder;

/** Bounded, passive observations. Playback submits small events and the monitor owns aggregation. */
public final class MusicPlaybackMetrics {
    public enum Source { YOUTUBE, SPOTIFY, BILIBILI, DIRECT_HTTP, OTHER, SOUNDCLOUD, BANDCAMP, VIMEO, TWITCH, BEAM, NICO, LOCAL,
        GETYARN, YANDEX_MUSIC }

    public enum Backend { COMPANION, YOUTUBE_SOURCE, EJS_CIPHER, SPOTIFY_API, BILIBILI_API, BILIBILI_CDN, DIRECT_HTTP, OTHER,
        SOUNDCLOUD, BANDCAMP, VIMEO, TWITCH, BEAM, NICO, LOCAL, SPOTIFY_PREVIEW, GETYARN, YANDEX_MUSIC }

    public enum Stage { HTTP, AUTHENTICATION, METADATA, STREAM, CIPHER, CDN, PLAYBACK }
    public enum RequestOrigin { SLASH_COMMAND, MUSIC_PANEL, PREFIX_COMMAND, PLAYLIST_LOAD, AUTOPLAY, OTHER }

    public enum Counter {
        REQUESTED, METADATA_READY, METADATA_FAILED, STREAM_READY, STREAM_FAILED, FIRST_PLAYED, PLAYED, FAILED,
        INTERRUPTED, CANCELLED, SKIPPED, FALLBACK, FALLBACK_PLAYED, RETRY, RETRY_PLAYED, BACKEND_OK, BACKEND_FAILED,
        QUEUED, COMPLETED, ENTRY_REQUESTED, TERMINATED_FAILED
    }

    public enum Period {
        MINUTES_5, HOUR_1, HOURS_24, DAYS_7, DAYS_30, SINCE_START;

        public static Period parse(String value) {
            return switch (value) {
                case "5m" -> MINUTES_5;
                case "1h" -> HOUR_1;
                case "24h" -> HOURS_24;
                case "7d" -> DAYS_7;
                case "30d" -> DAYS_30;
                case "startup" -> SINCE_START;
                default -> throw new IllegalArgumentException("Unknown metrics period");
            };
        }
    }

    public enum State { HEALTHY, DEGRADED, UNAVAILABLE, UNKNOWN, DISABLED }

    private static final long HEALTH_FRESH_MILLIS = 30 * 60_000L;
    private static final long[] LATENCY_MS = {25, 50, 100, 250, 500, 1_000, 2_500, 5_000, 10_000, 30_000, 60_000, 120_000};
    private static final int MAX_ERROR_CATEGORIES = 96;
    private static final int GUILD_BITS = 256;
    private static final long ONE_HOUR_MILLIS = 3_600_000;
    private static final int RECENT_EVENT_LIMIT = 32_768;
    private final Clock clock;
    private final ArrayBlockingQueue<Event> pending;
    private final LongAdder dropped = new LongAdder();
    private final EnumMap<Source, Series> sources = new EnumMap<>(Source.class);
    private final EnumMap<Backend, Series> backends = new EnumMap<>(Backend.class);
    private final EnumMap<Backend, HealthHistory> health = new EnumMap<>(Backend.class);
    private final EnumMap<Backend, java.util.function.BooleanSupplier> configured = new EnumMap<>(Backend.class);
    private final ArrayDeque<Event> recent = new ArrayDeque<>();
    private long lastRecentEvictionAt = Long.MIN_VALUE;

    public MusicPlaybackMetrics() { this(Clock.systemUTC(), 16_384); }

    MusicPlaybackMetrics(Clock clock, int queueCapacity) {
        this.clock = clock;
        pending = new ArrayBlockingQueue<>(queueCapacity);
    }

    private record Event(long at, Source source, Backend backend, Counter counter, Stage stage, String category,
                         long guild, long latency, Outcome outcome, int itemFingerprint) {
        private Event(long at, Source source, Backend backend, Counter counter, Stage stage, String category, long guild, long latency) {
            this(at, source, backend, counter, stage, category, guild, latency, null, 0);
        }
    }

    public record Outcome(Instant at, String requestId, long guildId, Source source, Backend backend,
                          Counter result, int retries, int fallbacks, long durationMs, RequestOrigin requestOrigin,
                          Source resolvedSource, String batchId, String trackId, String correlationId, String failureCategory) { }

    public record Counts(Map<Counter, Long> counters, Map<String, Long> errors, Long averageStartupMs,
                         Long p95StartupMs, int affectedGuildsLowerBound, long startupSamples, Long p50StartupMs,
                         Long p99StartupMs, boolean smallSample, String percentileMethod) {
        public long count(Counter counter) { return counters.getOrDefault(counter, 0L); }
        public Double rate(Counter numerator, Counter denominator) {
            long total = count(denominator);
            return total == 0 ? null : (double) count(numerator) / total;
        }
        public Double finalRate() {
            long decided = count(Counter.PLAYED) + count(Counter.FAILED);
            return decided == 0 ? null : (double) count(Counter.PLAYED) / decided;
        }
    }

    public record Snapshot(Map<Source, Counts> sources, Map<Backend, Counts> backends, long droppedEvents,
                           boolean recentWindowTruncated) { }

    public record StageHealth(long successes, long failures, Instant lastSuccess, Instant lastFailure, String lastCategory) { }

    public record Health(State state, String reason, Instant changedAt, Map<Stage, StageHealth> stages) { }

    public record Hour(String dimension, long tick, long[] counters, long[] histogram, Map<String, Long> errors,
                       long[] guildSketch, long latencyMillis, long latencySamples) {
        public Hour {
            counters = counters.clone();
            histogram = histogram.clone();
            errors = Map.copyOf(errors);
            guildSketch = guildSketch.clone();
        }
    }

    /** Copies recent hourly aggregates for the monitoring runtime to persist off the playback threads. */
    public synchronized java.util.List<Hour> exportHours() {
        var rows = new java.util.ArrayList<Hour>();
        long tick = Math.floorDiv(clock.millis(), 3_600_000);
        sources.forEach((source, series) -> series.exportHours("S:" + source, tick, rows));
        backends.forEach((backend, series) -> series.exportHours("B:" + backend, tick, rows));
        return rows;
    }

    public synchronized void restoreHours(java.util.List<Hour> rows) {
        long now = Math.floorDiv(clock.millis(), 3_600_000);
        for (Hour row : rows) {
            if (row.tick > now || row.tick <= now - 720 || row.counters.length < Counter.QUEUED.ordinal()
                    || row.counters.length > Counter.values().length
                    || row.histogram.length != LATENCY_MS.length + 1 || row.guildSketch.length > GUILD_BITS / Long.SIZE
                    || row.errors.size() > MAX_ERROR_CATEGORIES + 1) continue;
            String key = row.dimension;
            Series series;
            try {
                if (key.startsWith("S:")) series = sources.computeIfAbsent(Source.valueOf(key.substring(2)), ignored -> new Series());
                else if (key.startsWith("B:")) series = backends.computeIfAbsent(Backend.valueOf(key.substring(2)), ignored -> new Series());
                else continue;
            } catch (IllegalArgumentException unknownDimension) {
                continue;
            }
            int slot = Math.floorMod(row.tick, series.hours.length);
            if (series.hours[slot] == null) series.hours[slot] = new Bucket(row.tick, new Aggregate(row));
        }
    }

    public Request begin(Source source, long guild, String requestId) {
        return begin(source, guild, requestId, RequestOrigin.OTHER, null, null);
    }

    public Request begin(Source source, long guild, String requestId, RequestOrigin origin, String batchId, String correlationId) {
        String id = requestId == null ? UUID.randomUUID().toString() : requestId;
        return new Request(source, guild, id, origin, batchId, correlationId == null ? id : correlationId,
                origin == RequestOrigin.PLAYLIST_LOAD ? Counter.ENTRY_REQUESTED : Counter.REQUESTED);
    }

    public final class Request {
        private final Source source;
        private final long guild;
        private final String requestId;
        private final RequestOrigin origin;
        private final String batchId;
        private final String correlationId;
        private final String trackId = UUID.randomUUID().toString();
        private final long requestedAt = clock.millis();
        private boolean attached;
        private boolean metadataResolved;
        private boolean streamResolved;
        private boolean played;
        private boolean queued;
        private Counter terminal;
        private boolean interrupted;
        private int retries;
        private int metadataRetries;
        private int playbackRetries;
        private int fallbacks;
        private long startupAt = -1;
        private Backend backend;
        private Source resolvedSource;
        private Backend frameBackend;
        private String lastError;
        private String lastErrorCategory;

        private Request(Source source, long guild, String requestId, RequestOrigin origin, String batchId,
                        String correlationId, Counter initialCounter) {
            this.source = source;
            this.guild = guild;
            this.requestId = requestId;
            this.origin = origin;
            this.batchId = batchId;
            this.correlationId = correlationId;
            if (initialCounter != null) count(initialCounter);
        }

        public String id() { return requestId; }
        public String correlationId() { return correlationId; }
        public String trackId() { return trackId; }
        public Source source() { return source; }
        public long durationMillis() { return Math.max(0, clock.millis() - requestedAt); }
        public synchronized Backend backend() { return backend; }
        public synchronized int retries() { return retries; }
        public synchronized boolean hadFallback() { return fallbacks > 0; }
        public synchronized boolean fallbackPending() { return terminal == null && fallbacks > fallbackFrame; }

        public synchronized boolean attach() {
            if (attached || done()) return false;
            attached = true;
            return true;
        }

        /** Extra tracks and repeats retain their origin without incrementing the user's request. */
        public Request nextTrack() {
            return new Request(source, guild, requestId, origin, batchId, correlationId, null);
        }

        public synchronized void queued() {
            if (!queued && terminal == null) {
                queued = true;
                count(Counter.QUEUED);
            }
        }

        public synchronized void metadata(Backend service, boolean success) {
            if (metadataResolved || terminal != null) return;
            metadataResolved = true;
            count(success ? Counter.METADATA_READY : Counter.METADATA_FAILED);
            if (success) observe(service, Stage.METADATA, null, guild);
        }

        public synchronized void attempt(Backend actualBackend) {
            if (terminal != null) return;
            if (startupAt < 0) startupAt = clock.millis();
            backend = actualBackend;
        }

        public synchronized void streamReady(Backend actualBackend) {
            attempt(actualBackend);
            if (done() || streamResolved) return;
            streamResolved = true;
            count(Counter.STREAM_READY);
        }

        public synchronized void stagePassed(Backend service, Stage stage) {
            if (terminal == null) observe(service, stage, null, guild);
        }

        public synchronized void audioFrame(Backend actualBackend) {
            if (terminal != null || (played && frameBackend == actualBackend
                    && retryFrame == retries && fallbackFrame == fallbacks)) return;
            frameBackend = actualBackend;
            resolvedSource = switch (actualBackend) {
                case COMPANION, YOUTUBE_SOURCE -> Source.YOUTUBE;
                case BILIBILI_CDN -> Source.BILIBILI;
                case SPOTIFY_PREVIEW -> Source.SPOTIFY;
                case DIRECT_HTTP -> Source.DIRECT_HTTP;
                case null, default -> source;
            };
            attempt(actualBackend);
            observe(actualBackend, Stage.PLAYBACK, null, guild);
            if (actualBackend == Backend.YOUTUBE_SOURCE) observe(actualBackend, Stage.STREAM, null, guild);
            if (played) {
                if (retries > 0 && retryFrame < retries) finishRetry();
                if (fallbacks > 0 && fallbackFrame < fallbacks) finishFallback();
                return;
            }
            streamReady(actualBackend);
            played = true;
            if (fallbacks > 0) finishFallback();
            if (retries > 0) finishRetry();
            if (retries == 0 && fallbacks == 0) count(Counter.FIRST_PLAYED);
            long now = clock.millis();
            long latency = Math.max(0, now - startupAt);
            enqueue(new Event(now, source, null, Counter.PLAYED, null, null, 0, latency,
                    outcome(Counter.PLAYED, now), 0));
            enqueue(new Event(now, null, actualBackend, Counter.PLAYED, null, null, 0, latency));
        }

        private int retryFrame;
        private int fallbackFrame;

        private void finishRetry() { retryFrame = retries; count(Counter.RETRY_PLAYED); }
        private void finishFallback() { fallbackFrame = fallbacks; count(Counter.FALLBACK_PLAYED); }

        public synchronized void retry(int attempt) {
            if (terminal != null || attempt <= metadataRetries) return;
            metadataRetries = attempt;
            retries++;
            count(Counter.RETRY);
        }

        public synchronized void playbackRetry(int attempt) {
            if (terminal != null || attempt <= playbackRetries) return;
            playbackRetries = attempt;
            retries++;
            count(Counter.RETRY);
        }

        public synchronized void fallback() {
            if (terminal != null) return;
            fallbacks++;
            count(Counter.FALLBACK);
        }

        public synchronized void error(Backend service, Stage stage, String category, boolean affectsHealth) {
            error(service, stage, category, affectsHealth, null);
        }

        public synchronized void error(Backend service, Stage stage, String category, boolean affectsHealth, String itemId) {
            if (terminal == Counter.CANCELLED || terminal == Counter.SKIPPED || terminal == Counter.COMPLETED
                    || service == null) return;
            String identity = service + ":" + stage + ":" + category + ":" + fingerprint(itemId) + ":" + retries + ":" + fallbacks;
            if (identity.equals(lastError)) return;
            lastError = identity;
            lastErrorCategory = category;
            enqueue(new Event(clock.millis(), source, null, null, null, category, guild, -1));
            enqueue(new Event(clock.millis(), null, service, Counter.BACKEND_FAILED, affectsHealth ? stage : null,
                    category, guild, -1, null, fingerprint(itemId)));
            if (played && !interrupted && stage != Stage.METADATA) {
                interrupted = true;
                count(Counter.INTERRUPTED);
            }
        }

        public synchronized void failure() {
            if (terminal != null) return;
            if (played) {
                terminate(Counter.TERMINATED_FAILED);
                return;
            }
            if (attached && !streamResolved) count(Counter.STREAM_FAILED);
            terminate(Counter.FAILED);
        }

        public synchronized void cancel(boolean skip) {
            terminate(skip ? Counter.SKIPPED : Counter.CANCELLED);
        }

        public synchronized void completed() {
            if (played) terminate(Counter.COMPLETED);
            else failure();
        }

        private boolean done() { return played || terminal != null; }

        private void count(Counter counter) {
            enqueue(new Event(clock.millis(), source, null, counter, null, null, 0, -1));
        }

        private void terminate(Counter counter) {
            if (terminal != null) return;
            terminal = counter;
            long now = clock.millis();
            enqueue(new Event(now, source, null, counter, null, null, 0, -1, outcome(counter, now), 0));
        }

        private Outcome outcome(Counter result, long now) {
            return new Outcome(Instant.ofEpochMilli(now), requestId, guild, source, backend, result, retries,
                    fallbacks, Math.max(0, now - requestedAt), origin, resolvedSource, batchId, trackId, correlationId,
                    result == Counter.FAILED || result == Counter.TERMINATED_FAILED ? lastErrorCategory : null);
        }
    }

    public void observe(Backend backend, Stage stage, String category, long guild) {
        observe(backend, stage, category, guild, null);
    }

    public void observe(Backend backend, Stage stage, String category, long guild, String itemId) {
        if (backend == null) return;
        enqueue(new Event(clock.millis(), null, backend, category == null ? Counter.BACKEND_OK : Counter.BACKEND_FAILED,
                stage, category, guild, -1, null, fingerprint(itemId)));
    }

    private static int fingerprint(String item) { return item == null || item.isBlank() || "-".equals(item) ? 0 : item.hashCode(); }

    private void enqueue(Event event) {
        if (!pending.offer(event)) dropped.increment();
    }

    public synchronized java.util.List<Outcome> collect() {
        long now = clock.millis();
        while (!recent.isEmpty() && recent.getFirst().at < now - ONE_HOUR_MILLIS) recent.removeFirst();
        int batchSize = pending.size();
        var outcomes = new java.util.ArrayList<Outcome>();
        for (int i = 0; i < batchSize; i++) {
            Event event = pending.poll();
            if (event == null) break;
            if (event.source != null) sources.computeIfAbsent(event.source, ignored -> new Series()).add(event, now);
            if (event.backend != null) backends.computeIfAbsent(event.backend, ignored -> new Series()).add(event, now);
            if (event.stage != null) health.computeIfAbsent(event.backend, ignored -> new HealthHistory()).add(event);
            if (event.outcome != null) outcomes.add(event.outcome);
            if (event.at >= now - ONE_HOUR_MILLIS) {
                if (recent.size() == RECENT_EVENT_LIMIT) {
                    lastRecentEvictionAt = Math.max(lastRecentEvictionAt, recent.removeFirst().at);
                }
                recent.addLast(new Event(event.at, event.source, event.backend, event.counter, null, event.category,
                        event.guild, event.latency));
            }
        }
        return outcomes;
    }

    public synchronized Snapshot snapshot(Period period) {
        long now = clock.millis();
        var sourceCounts = new EnumMap<Source, Counts>(Source.class);
        var backendCounts = new EnumMap<Backend, Counts>(Backend.class);
        if (period == Period.MINUTES_5 || period == Period.HOUR_1) {
            long cutoff = now - (period == Period.MINUTES_5 ? 300_000 : ONE_HOUR_MILLIS);
            var sourceWindow = new EnumMap<Source, Aggregate>(Source.class);
            var backendWindow = new EnumMap<Backend, Aggregate>(Backend.class);
            for (Event event : recent) {
                if (event.at < cutoff || event.at > now) continue;
                if (event.source != null) sourceWindow.computeIfAbsent(event.source, ignored -> new Aggregate()).add(event);
                if (event.backend != null) backendWindow.computeIfAbsent(event.backend, ignored -> new Aggregate()).add(event);
            }
            sourceWindow.forEach((source, aggregate) -> sourceCounts.put(source, aggregate.freeze()));
            backendWindow.forEach((backend, aggregate) -> backendCounts.put(backend, aggregate.freeze()));
            return new Snapshot(Map.copyOf(sourceCounts), Map.copyOf(backendCounts), dropped.sum(), lastRecentEvictionAt >= cutoff);
        }
        sources.forEach((source, series) -> sourceCounts.put(source, series.read(period, now)));
        backends.forEach((backend, series) -> backendCounts.put(backend, series.read(period, now)));
        return new Snapshot(Map.copyOf(sourceCounts), Map.copyOf(backendCounts), dropped.sum(), false);
    }

    public synchronized Map<Backend, Health> evaluateHealth(Map<Backend, Boolean> enabled) {
        long now = clock.millis();
        var result = new EnumMap<Backend, Health>(Backend.class);
        configured.forEach((backend, active) -> result.put(backend,
                health.computeIfAbsent(backend, ignored -> new HealthHistory()).evaluate(backend, active.getAsBoolean(), now)));
        enabled.forEach((backend, active) -> result.put(backend,
                health.computeIfAbsent(backend, ignored -> new HealthHistory()).evaluate(backend, active, now)));
        return Map.copyOf(result);
    }

    public void setEnabled(Backend backend, boolean enabled) { setEnabled(backend, () -> enabled); }

    public synchronized void setEnabled(Backend backend, java.util.function.BooleanSupplier enabled) {
        configured.put(backend, enabled);
    }

    private static final class Series {
        private final Aggregate lifetime = new Aggregate();
        private final Bucket[] hours = new Bucket[30 * 24];

        private void add(Event event, long now) {
            lifetime.add(event);
            add(hours, event, now, 3_600_000);
        }

        private static void add(Bucket[] ring, Event event, long now, int unit) {
            long tick = Math.floorDiv(event.at, unit);
            if (tick <= Math.floorDiv(now, unit) - ring.length) return;
            int slot = Math.floorMod(tick, ring.length);
            Bucket bucket = ring[slot];
            if (bucket == null || tick > bucket.tick) ring[slot] = bucket = new Bucket(tick, new Aggregate());
            if (bucket.tick == tick) bucket.data.add(event);
        }

        private Counts read(Period period, long now) {
            if (period == Period.SINCE_START) return lifetime.freeze();
            return switch (period) {
                case HOURS_24 -> merge(hours, now, 3_600_000, 24);
                case DAYS_7 -> merge(hours, now, 3_600_000, 7 * 24);
                case DAYS_30 -> merge(hours, now, 3_600_000, 30 * 24);
                case MINUTES_5, HOUR_1, SINCE_START -> throw new IllegalStateException();
            };
        }

        private static Counts merge(Bucket[] ring, long now, int unit, int count) {
            long current = Math.floorDiv(now, unit);
            Aggregate sum = new Aggregate();
            for (Bucket bucket : ring) {
                if (bucket != null && bucket.tick <= current && bucket.tick > current - count) sum.merge(bucket.data);
            }
            return sum.freeze();
        }

        private void exportHours(String dimension, long now, java.util.List<Hour> rows) {
            for (Bucket bucket : hours) {
                if (bucket == null || bucket.tick > now || bucket.tick <= now - hours.length) continue;
                Aggregate a = bucket.data;
                rows.add(new Hour(dimension, bucket.tick, a.counts, a.latencyHistogram, a.errors,
                        a.guilds.toLongArray(), a.latencyTotal, a.latencySamples));
            }
        }
    }

    private record Bucket(long tick, Aggregate data) { }

    private static final class Aggregate {
        private final long[] counts = new long[Counter.values().length];
        private final long[] latencyHistogram = new long[LATENCY_MS.length + 1];
        private final Map<String, Long> errors = new HashMap<>();
        private final BitSet guilds = new BitSet(GUILD_BITS);
        private long latencyTotal;
        private long latencySamples;

        private Aggregate() { }

        private Aggregate(Hour row) {
            System.arraycopy(row.counters, 0, counts, 0, row.counters.length);
            System.arraycopy(row.histogram, 0, latencyHistogram, 0, latencyHistogram.length);
            errors.putAll(row.errors);
            guilds.or(BitSet.valueOf(row.guildSketch));
            latencyTotal = row.latencyMillis;
            latencySamples = row.latencySamples;
        }

        private void add(Event event) {
            if (event.counter != null) counts[event.counter.ordinal()]++;
            if (event.category != null) {
                addError(event.category, 1L);
                if (event.guild != 0) guilds.set(Math.floorMod(Long.hashCode(event.guild), GUILD_BITS));
            }
            if (event.latency >= 0) {
                int bin = Arrays.binarySearch(LATENCY_MS, event.latency);
                latencyHistogram[bin < 0 ? -bin - 1 : bin]++;
                latencyTotal += event.latency;
                latencySamples++;
            }
        }

        private void addError(String category, long occurrences) {
            if (errors.size() >= MAX_ERROR_CATEGORIES && !errors.containsKey(category)) category = "OTHER";
            errors.merge(category, occurrences, Long::sum);
        }

        private void merge(Aggregate value) {
            for (int i = 0; i < counts.length; i++) counts[i] += value.counts[i];
            for (int i = 0; i < latencyHistogram.length; i++) latencyHistogram[i] += value.latencyHistogram[i];
            value.errors.forEach(this::addError);
            guilds.or(value.guilds);
            latencyTotal += value.latencyTotal;
            latencySamples += value.latencySamples;
        }

        private Counts freeze() {
            var counters = new EnumMap<Counter, Long>(Counter.class);
            for (Counter counter : Counter.values()) {
                long value = counts[counter.ordinal()];
                if (value > 0) counters.put(counter, value);
            }
            return new Counts(Map.copyOf(counters), Map.copyOf(errors),
                    latencySamples == 0 ? null : latencyTotal / latencySamples, percentile(95), guilds.cardinality(),
                    latencySamples, percentile(50), percentile(99), latencySamples > 0 && latencySamples < 20, "BUCKET_UPPER_BOUND");
        }

        private Long percentile(int percent) {
            return LatencyHistogram.bucketUpperBound(LATENCY_MS, latencyHistogram, latencySamples, percent);
        }
    }

    private static final class HealthHistory {
        private final EnumMap<Stage, Evidence> evidence = new EnumMap<>(Stage.class);
        private State state;
        private Instant changedAt;

        private void add(Event event) {
            evidence.computeIfAbsent(event.stage, ignored -> new Evidence()).add(event);
        }

        private Health evaluate(Backend backend, boolean enabled, long now) {
            var stages = new EnumMap<Stage, StageHealth>(Stage.class);
            evidence.forEach((stage, sample) -> stages.put(stage, sample.snapshot()));
            State next = enabled ? State.UNKNOWN : State.DISABLED;
            String reason = enabled ? "INSUFFICIENT_RECENT_EVIDENCE" : "NOT_CONFIGURED";
            if (enabled) {
                Stage required = switch (backend) {
                    case COMPANION, YOUTUBE_SOURCE, DIRECT_HTTP, OTHER, SOUNDCLOUD, BANDCAMP, VIMEO, TWITCH, BEAM, NICO,
                            LOCAL, SPOTIFY_PREVIEW, GETYARN, YANDEX_MUSIC -> Stage.PLAYBACK;
                    case BILIBILI_CDN -> Stage.CDN;
                    case EJS_CIPHER -> Stage.CIPHER;
                    case SPOTIFY_API, BILIBILI_API -> Stage.METADATA;
                };
                Evidence capability = evidence.get(required);
                if (capability != null && capability.recentSuccess(now)) {
                    next = State.HEALTHY;
                    reason = "RECENT_" + required;
                }
                for (var entry : evidence.entrySet()) {
                    Evidence sample = entry.getValue();
                    if (!sample.recentFailure(now) || sample.distinctFailures() < 2) continue;
                    State impaired = sample.distinctFailures() >= 5 && !sample.recentSuccess(now)
                            ? State.UNAVAILABLE : State.DEGRADED;
                    if (next == State.UNAVAILABLE) continue;
                    next = impaired;
                    reason = entry.getKey() + "_" + sample.category;
                }
            }
            if (state != next) {
                state = next;
                changedAt = Instant.ofEpochMilli(now);
            }
            return new Health(state, reason, changedAt, Map.copyOf(stages));
        }
    }

    private static final class Evidence {
        private long successes;
        private long failures;
        private long lastGood = Long.MIN_VALUE;
        private long lastBad = Long.MIN_VALUE;
        private int unscopedFailures;
        private final java.util.Set<Integer> distinctItems = new java.util.HashSet<>(5);
        private String category;

        void add(Event event) {
            if (event.category == null) {
                successes++;
                lastGood = Math.max(lastGood, event.at);
                if (lastGood >= lastBad) clearStreak();
            } else {
                failures++;
                if (event.at >= lastBad) {
                    if (!recentFailure(event.at)) clearStreak();
                    if (event.itemFingerprint == 0) unscopedFailures = Math.min(unscopedFailures + 1, 5);
                    else if (distinctItems.size() < 5) distinctItems.add(event.itemFingerprint);
                    lastBad = event.at;
                    category = event.category;
                }
            }
        }

        private void clearStreak() {
            unscopedFailures = 0;
            distinctItems.clear();
        }

        private int distinctFailures() { return unscopedFailures + distinctItems.size(); }

        boolean recentSuccess(long now) { return lastGood != Long.MIN_VALUE && now - lastGood <= HEALTH_FRESH_MILLIS; }
        boolean recentFailure(long now) { return lastBad != Long.MIN_VALUE && now - lastBad <= HEALTH_FRESH_MILLIS; }
        StageHealth snapshot() {
            return new StageHealth(successes, failures, instant(lastGood), instant(lastBad), category);
        }

        private static Instant instant(long millis) { return millis == Long.MIN_VALUE ? null : Instant.ofEpochMilli(millis); }
    }
}
