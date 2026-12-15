package com.norule.musicbot.gateway.youtube;

import com.norule.musicbot.domain.music.YouTubePlaybackException;
import com.norule.musicbot.domain.music.YoutubeFailureCategory;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.util.*;
import java.util.concurrent.*;

/** One shared player API budget for metadata and playback. No signed URL cache. */
final class CompanionRequestScheduler implements AutoCloseable {
    static final int CAPACITY = 256;
    static final int GUILD_CAPACITY = 32;
    static final long INTERVAL_MS = 750;
    static final long WAIT_MS = 30_000;
    static final long COOLDOWN_MS = 60_000;
    private final Clock clock;
    private final ScheduledThreadPoolExecutor timer;
    private final ExecutorService worker;
    private final List<Job<?>> waiting = new ArrayList<>();
    private final Map<Long, Breaker> breakers = new HashMap<>();
    private final Map<Long, Long> failedGuilds = new HashMap<>();
    private final Breaker global = new Breaker();
    private Job<?> active;
    private long nextStart;
    private long lastGuild = Long.MIN_VALUE;
    private boolean closed;

    CompanionRequestScheduler() { this(Clock.systemUTC(), true); }

    CompanionRequestScheduler(Clock clock, boolean automatic) {
        this.clock = clock;
        timer = new ScheduledThreadPoolExecutor(1, r -> daemon(r, "companion-admission"));
        timer.setRemoveOnCancelPolicy(true);
        worker = Executors.newSingleThreadExecutor(r -> daemon(r, "companion-player-request"));
        if (automatic) timer.scheduleWithFixedDelay(this::tick, 0, 50, TimeUnit.MILLISECONDS);
    }

    private static Thread daemon(Runnable r, String name) {
        Thread thread = new Thread(r, name);
        thread.setDaemon(true);
        return thread;
    }

    @FunctionalInterface interface Request<T> { T run() throws YouTubePlaybackException; }

    /** Lazy third-party track delegates cannot await quota on an audio thread. Fail fast instead. */
    synchronized <T> CompletableFuture<T> submitImmediate(String video, Request<T> request) {
        long guild = CompanionRequestTrace.current(0).guildId();
        if (coolingDown(guild)) return submit(guild, video, true, request);
        if (blocked(guild) || active != null || !waiting.isEmpty() || clock.millis() < nextStart)
            return reject(CompanionRequestTrace.current(0), video, true, "PLAYBACK_ADMISSION_BUSY");
        var result = submit(0L, video, true, request);
        tick();
        return result;
    }

    synchronized <T> CompletableFuture<T> submit(long guild, String video, boolean playback, Request<T> request) {
        CompanionRequestTrace trace = CompanionRequestTrace.current(guild);
        guild = trace.guildId();
        final long targetGuild = guild;
        long now = clock.millis();
        if (coolingDown(guild)) {
            log(trace, video, playback, 0, "SOURCE_COOLDOWN");
            return CompletableFuture.failedFuture(YouTubePlaybackException.cooldown(transportOnly(guild)));
        }
        // Merge only simultaneous metadata in the same guild. Never share stream URLs.
        if (!playback) {
            List<Job<?>> jobs = new ArrayList<>(waiting);
            if (active != null) jobs.add(active);
            for (Job<?> job : jobs) {
                if (!job.playback && job.guild == guild && job.video.equals(video) && !job.result.isDone()) {
                    @SuppressWarnings("unchecked") Job<T> shared = (Job<T>) job;
                    log(trace, video, false, 0, "METADATA_MERGED");
                    return observe(shared);
                }
            }
        }
        if (waiting.size() >= CAPACITY || waiting.stream().filter(j -> j.guild == targetGuild).count() >= GUILD_CAPACITY)
            return reject(trace, video, playback, "REQUEST_QUEUE_FULL");
        Job<T> job = new Job<>(guild, video, playback, request, now, trace);
        waiting.add(job);
        job.result.whenComplete((value, failure) -> {
            if (job.result.isCancelled()) synchronized (CompanionRequestScheduler.this) { waiting.remove(job); }
        });
        return playback ? job.result : observe(job);
    }

    private <T> CompletableFuture<T> observe(Job<T> job) {
        job.observers++;
        var observer = new CompletableFuture<T>();
        job.result.whenComplete((value, failure) -> {
            if (job.result.isCancelled()) observer.cancel(false);
            else if (failure == null) observer.complete(value);
            else observer.completeExceptionally(failure);
        });
        observer.whenComplete((value, failure) -> {
            if (!observer.isCancelled()) return;
            boolean last;
            synchronized (this) { last = --job.observers == 0; }
            if (last) job.result.cancel(false);
        });
        return observer;
    }

    void tick() {
        List<Job<?>> expired = new ArrayList<>();
        List<Job<?>> rejected = new ArrayList<>();
        synchronized (this) {
            if (closed) return;
            long now = clock.millis();
            var iterator = waiting.iterator();
            while (iterator.hasNext()) {
                Job<?> job = iterator.next();
                if (coolingDown(job.guild)) {
                    iterator.remove();
                    job.transportOnly = transportOnly(job.guild);
                    rejected.add(job);
                } else if (job.result.isDone() || now - job.enqueued >= WAIT_MS) {
                    iterator.remove();
                    expired.add(job);
                }
            }
            if (active == null && now >= nextStart && !waiting.isEmpty()) {
                Job<?> selected = waiting.stream().filter(j -> ready(j, now))
                        .min(Comparator.<Job<?>, Boolean>comparing(j -> !j.playback)
                                .thenComparing(j -> j.guild == lastGuild)).orElse(null);
                if (selected != null) start(selected, now);
            }
        }
        // Completion callbacks may acquire a guild scheduler lock. Never run them under this lock.
        expired.forEach(job -> rejectJob(job, "REQUEST_WAIT_TIMEOUT"));
        rejected.forEach(job -> rejectJob(job, "SOURCE_COOLDOWN"));
    }

    private boolean ready(Job<?> job, long now) {
        Breaker local = breakers.get(job.guild);
        return global.ready(job, now) && (local == null || local.ready(job, now));
    }

    private void start(Job<?> selected, long now) {
        waiting.remove(selected);
        var sameGuild = waiting.stream().filter(job -> job.guild == selected.guild).toList();
        waiting.removeAll(sameGuild);
        waiting.addAll(sameGuild);
        active = selected;
        lastGuild = selected.guild;
        nextStart = now + INTERVAL_MS;
        worker.execute(() -> execute(selected));
    }

    private <T> void execute(Job<T> job) {
        T value = null;
        Throwable failure = null;
        try { value = job.request.run(); }
        catch (YouTubePlaybackException | RuntimeException e) { failure = e; }
        synchronized (this) {
            if (!closed && failure instanceof YouTubePlaybackException e) {
                recordFailure(job.guild, e);
            } else if (!closed && failure == null && !job.result.isCancelled()) {
                // A successful player response is not proof that the CDN can deliver audio.
                Breaker local = breakers.get(job.guild);
                long now = clock.millis();
                if (local != null) local.probe(job, now);
                global.probe(job, now);
            }
            active = null;
        }
        log(job.trace, job.video, job.playback, 1,
                failure instanceof YouTubePlaybackException e ? e.category() : failure == null ? "OK" : "FAILED");
        if (failure == null) job.result.complete(value);
        else job.result.completeExceptionally(failure);
    }

    // A probe awaiting its first frame delays queued jobs without failing their batches.
    synchronized boolean coolingDown(long guild) {
        long now = clock.millis();
        Breaker local = breakers.get(guild);
        return closed || global.coolingDown(now) || (local != null && local.coolingDown(now));
    }

    synchronized boolean blocked(long guild) {
        long now = clock.millis();
        Breaker local = breakers.get(guild);
        return closed || global.until > now || (local != null && local.until > now);
    }

    synchronized boolean transportOnly(long guild) {
        if (closed) return false;
        long now = clock.millis();
        Breaker local = breakers.get(guild);
        return (global.until <= now || global.transportOnly)
                && (local == null || local.until <= now || local.transportOnly);
    }

    synchronized void audioFrame(long guild, String video) {
        Breaker local = breakers.get(guild);
        if (local != null && local.confirmed(guild, video)) {
            breakers.remove(guild);
            failedGuilds.remove(guild);
        }
        if (global.until != 0 && global.confirmed(guild, video)) {
            global.until = 0;
            global.probeVideo = null;
            failedGuilds.clear();
        }
    }

    synchronized void recordFailure(long guild, YouTubePlaybackException failure) {
        var category = failure.category();
        if (closed || !sourceFailure(category) || category == YoutubeFailureCategory.SOURCE_COOLDOWN
                || category == YoutubeFailureCategory.ADMISSION_BUSY) return;
        long now = clock.millis();
        breakers.entrySet().removeIf(e -> now - e.getValue().until > COOLDOWN_MS && now - e.getValue().last > COOLDOWN_MS);
        boolean restricted = category == YoutubeFailureCategory.BOT_DETECTED
                || category == YoutubeFailureCategory.HTTP_RATE_LIMITED;
        long delay = Math.max(COOLDOWN_MS, failure.retryAfterMillis());
        long deadline = now + Math.min(delay, Long.MAX_VALUE - now);
        if (breakers.size() < 4096 || breakers.containsKey(guild)) {
            Breaker local = breakers.computeIfAbsent(guild, ignored -> new Breaker());
            local.failures = now - local.last <= 30_000 ? local.failures + 1 : 1;
            local.last = now;
            if (restricted || local.failures >= 3 || local.until != 0 || failure.retryAfterMillis() > 0)
                local.open(deadline, !restricted);
            else {
                long backoff = INTERVAL_MS << (local.failures - 1);
                nextStart = Math.max(nextStart, now + backoff + ThreadLocalRandom.current().nextLong(250));
            }
        }
        failedGuilds.entrySet().removeIf(entry -> now - entry.getValue() > 30_000);
        if (failedGuilds.size() < 4096) failedGuilds.put(guild, now);
        // A Retry-After from the shared endpoint applies to the whole Companion client.
        if (failedGuilds.size() >= 3 || global.until != 0 || failure.retryAfterMillis() > 0
                || category == YoutubeFailureCategory.HTTP_RATE_LIMITED) {
            global.open(deadline, !restricted && breakers.values().stream()
                    .noneMatch(b -> b.until > now && !b.transportOnly));
        }
    }

    static boolean sourceFailure(YoutubeFailureCategory category) {
        return category == YoutubeFailureCategory.SOURCE_COOLDOWN || category == YoutubeFailureCategory.ADMISSION_BUSY
                || category == YoutubeFailureCategory.BOT_DETECTED || category == YoutubeFailureCategory.HTTP_RATE_LIMITED
                || category == YoutubeFailureCategory.COMPANION_TIMEOUT || category == YoutubeFailureCategory.COMPANION_UNAVAILABLE;
    }

    private static YouTubePlaybackException rejected(String reason) {
        return new YouTubePlaybackException(YoutubeFailureCategory.ADMISSION_BUSY, reason);
    }

    private static <T> CompletableFuture<T> reject(CompanionRequestTrace trace, String video, boolean playback, String reason) {
        log(trace, video, playback, 0, reason);
        return CompletableFuture.failedFuture(rejected(reason));
    }

    private static void rejectJob(Job<?> job, String reason) {
        if (job.result.isDone()) return;
        log(job.trace, job.video, job.playback, 0, reason);
        job.result.completeExceptionally("SOURCE_COOLDOWN".equals(reason)
                ? YouTubePlaybackException.cooldown(job.transportOnly) : rejected(reason));
    }

    private static void log(CompanionRequestTrace trace, String video, boolean playback, int requests, Object result) {
        LoggerFactory.getLogger(CompanionRequestScheduler.class).debug(
                "event=COMPANION_PLAYER guildId={} requestId={} batchId={} videoId={} source={} stage={} backend=COMPANION requestCount={} result={}",
                trace.guildId(), trace.requestId(), trace.batchId(), video, trace.source(),
                playback ? "STREAM_RESOLVE" : "METADATA_LOAD", requests, result);
    }

    synchronized int pending() { return waiting.size(); }

    void cancelGuild(long guild) {
        List<Job<?>> cancelled;
        synchronized (this) {
            cancelled = new ArrayList<>(waiting.stream().filter(job -> job.guild == guild).toList());
            waiting.removeAll(cancelled);
            if (active != null && active.guild == guild) cancelled.add(active);
        }
        cancelled.forEach(job -> job.result.cancel(false));
    }

    @Override public void close() {
        List<Job<?>> cancelled;
        synchronized (this) {
            closed = true;
            cancelled = new ArrayList<>(waiting);
            waiting.clear();
            if (active != null) cancelled.add(active);
            breakers.clear();
            failedGuilds.clear();
        }
        cancelled.forEach(job -> job.result.cancel(false));
        timer.shutdownNow();
        worker.shutdownNow();
    }

    private static final class Breaker {
        long until;
        long last;
        int failures;
        boolean transportOnly;
        String probeVideo;
        long probeGuild;
        long nextMetadata;

        boolean coolingDown(long now) {
            return until > now && probeVideo == null;
        }

        boolean ready(Job<?> job, long now) {
            return until <= now && (until == 0 || job.playback || nextMetadata <= now);
        }

        void open(long deadline, boolean transport) {
            transportOnly = transport && (until == 0 || transportOnly);
            until = Math.max(until, deadline);
            probeVideo = null;
        }

        void probe(Job<?> job, long now) {
            if (until == 0 || until > now) return;
            // Keep recovery traffic paced until a matching frame arrives. A cancelled
            // probe expires without a timer or an automatic replay.
            if (job.playback) {
                probeGuild = job.guild;
                probeVideo = job.video;
                until = now + 5_000;
            } else {
                nextMetadata = now + 3_000;
            }
        }

        boolean confirmed(long guild, String video) {
            return until == 0 || (probeGuild == guild && probeVideo != null && probeVideo.equals(video));
        }
    }
    private static final class Job<T> {
        final long guild;
        final String video;
        final boolean playback;
        final Request<T> request;
        final long enqueued;
        final CompanionRequestTrace trace;
        final CompletableFuture<T> result = new CompletableFuture<>();
        int observers;
        boolean transportOnly;
        Job(long guild, String video, boolean playback, Request<T> request, long enqueued, CompanionRequestTrace trace) {
            this.guild = guild; this.video = video; this.playback = playback; this.request = request; this.enqueued = enqueued;
            this.trace = trace;
        }
    }
}
