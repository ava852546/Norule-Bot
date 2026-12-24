package com.norule.musicbot.service.music;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.IntPredicate;
import java.util.function.Consumer;
import java.util.function.BooleanSupplier;
import java.time.Clock;

/** One outstanding entry per batch; bounds include entries not yet submitted to LavaPlayer. */
public final class PlaylistLoadCoordinator implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(PlaylistLoadCoordinator.class);
    private static final int GLOBAL_LIMIT = 1000;
    private static final int GUILD_LIMIT = 100;
    private static final int GUILD_BATCH_LIMIT = 4;
    private final Map<Key, Job> jobs = new java.util.concurrent.ConcurrentHashMap<>();
    private final Clock clock;
    private final ScheduledThreadPoolExecutor executor;
    private static ScheduledThreadPoolExecutor newExecutor() { return new ScheduledThreadPoolExecutor(1, runnable -> {
        Thread thread = new Thread(runnable, "playlist-load-coordinator");
        thread.setDaemon(true);
        return thread;
    }); }
    private int pending;
    private boolean closed;

    public enum Status { ACCEPTED, DUPLICATE, FULL, EMPTY }
    public enum State { PENDING, RUNNING, COMPLETED, PARTIAL_SUCCESS, FAILED, CANCELLED, SOURCE_UNAVAILABLE }
    public record TrackResult(int loaded, int queued, boolean failed, boolean skipped, String errorKey) {
        public TrackResult(int loaded, int queued, boolean failed, boolean skipped) {
            this(loaded, queued, failed, skipped, null);
        }
    }
    public record Snapshot(String batchId, String requestId, long guildId, Long userId, String source,
                           String playlistId, int totalTracks, int submitted, int loaded, int queued,
                           int failed, int skipped, int cancelled, int pending, long durationMs, String errorKey) {
        public State state() {
            if (pending > 0) return submitted == 0 ? State.PENDING : State.RUNNING;
            if (cancelled > 0) return State.CANCELLED;
            if (queued == totalTracks) return State.COMPLETED;
            if (queued > 0) return State.PARTIAL_SUCCESS;
            return skipped > 0 ? State.SOURCE_UNAVAILABLE : State.FAILED;
        }
    }
    public record Submission(Status status, Snapshot initial, CompletionStage<Snapshot> completion) { }
    public record EntryContext(String batchId, String requestId, int index, Consumer<Runnable> commit, BooleanSupplier isCurrent,
                               java.util.function.BiConsumer<Integer, Integer> progress) { }
    private record Key(long guildId, String playlist, String operation) { }

    public PlaylistLoadCoordinator() { this(Clock.systemUTC(), newExecutor()); }
    PlaylistLoadCoordinator(Clock clock, ScheduledThreadPoolExecutor executor) {
        this.clock = clock;
        this.executor = executor;
        executor.setRemoveOnCancelPolicy(true);
    }

    public Submission submit(long guildId, Long userId, String playlist,
                             List<Function<EntryContext, CompletionStage<TrackResult>>> tracks) {
        return submit(guildId, userId, playlist, tracks, "", index -> true);
    }
    public Submission submit(long guildId, Long userId, String playlist, List<Function<EntryContext, CompletionStage<TrackResult>>> tracks, String operation, IntPredicate available) { return submit(guildId, userId, playlist, tracks, operation, available, index -> false); }

    public Submission submit(long guildId, Long userId, String playlist,
                             List<Function<EntryContext, CompletionStage<TrackResult>>> tracks,
                             String operation, IntPredicate available, IntPredicate retryable) {
        Key key = new Key(guildId, playlist == null ? "" : playlist.trim().toLowerCase(Locale.ROOT), operation);
        Job job;
        synchronized (this) {
            Job existing = jobs.get(key);
            if (existing != null) {
                LOG.debug("[PlaylistBatch] event=DUPLICATE_SUPPRESSED guildId={} batchId={} source=PLAYLIST_LOAD playlistId={}",
                        guildId, existing.id, existing.playlistId);
                return new Submission(Status.DUPLICATE, snapshot(existing), existing.completion);
            }
            if (tracks.isEmpty()) return new Submission(Status.EMPTY, null, CompletableFuture.completedFuture(null));
            int guildPending = jobs.values().stream().filter(j -> j.key.guildId == guildId)
                    .mapToInt(j -> j.tracks.size() - j.finished).sum();
            if (jobs.keySet().stream().filter(k -> k.guildId == guildId).count() >= GUILD_BATCH_LIMIT
                    || closed || pending + tracks.size() > GLOBAL_LIMIT || guildPending + tracks.size() > GUILD_LIMIT)
                return new Submission(Status.FULL, null, CompletableFuture.completedFuture(null));
            job = new Job(key, userId, tracks, clock.millis(), available, retryable);
            jobs.put(key, job);
            pending += tracks.size();
            job.timeout = executor.schedule(() -> {
                LOG.warn("[PlaylistBatch] event=WAIT_TIMEOUT batchId={} guildId={} source=PLAYLIST_LOAD", job.id, guildId);
                cancel(job);
            }, 10, TimeUnit.MINUTES);
            log("START", job);
            Snapshot initial = snapshot(job);
            executor.execute(() -> next(job));
            return new Submission(Status.ACCEPTED, initial, job.completion);
        }
    }

    private void next(Job job) {
        Function<EntryContext, CompletionStage<TrackResult>> track;
        int index;
        synchronized (this) {
            if (jobs.get(job.key) != job) return;
            // One scan, no per-entry executor work for a protected source.
            while (job.finished < job.tracks.size()) {
                try {
                    if (job.available.test(job.finished)) break;
                    if (job.retryable.test(job.finished) && job.recoveryAttempts++ < 3) { executor.schedule(() -> next(job), 60, TimeUnit.SECONDS); return; }
                    job.skipped++;
                    if (job.errorKey == null) job.errorKey = "YOUTUBE_SOURCE_COOLDOWN";
                } catch (RuntimeException failure) {
                    LOG.warn("[PlaylistBatch] preflight failed batchId={} type={}", job.id, failure.getClass().getSimpleName());
                    job.failed++;
                }
                job.finished++;
                pending--;
            }
            if (job.finished == job.tracks.size()) { finish(job); return; }
            job.submitted++;
            index = job.finished;
            track = job.tracks.get(index);
            LOG.debug("[PlaylistBatch] event=ENTRY_SUBMITTED batchId={} requestId={} guildId={} userId={} source=PLAYLIST_LOAD playlistId={} index={}",
                    job.id, job.requestId, job.key.guildId, job.userId, job.playlistId, job.finished);
        }
        try {
            BooleanSupplier current = () -> jobs.get(job.key) == job && job.finished == index;
            track.apply(new EntryContext(job.id, job.requestId, index, action -> {
                synchronized (this) { if (current.getAsBoolean()) action.run(); }
            }, current, (loaded, queued) -> {
                synchronized (this) {
                    if (current.getAsBoolean()) progress(job, loaded, queued);
                }
            })).whenComplete((result, error) -> entryCompleted(job, index, result, error));
        } catch (RuntimeException failure) { entryCompleted(job, index, null, failure); }
    }

    // Count input entries, even if a saved link expands into multiple tracks.
    private void progress(Job job, int loaded, int queued) {
        if ((loaded > 0 || queued > 0) && job.entryLoaded == 0) {
            job.loaded++;
            job.entryLoaded = 1;
        }
        if (queued > 0 && job.entryQueued == 0) {
            job.queued++;
            job.entryQueued = 1;
        }
    }

    private void entryCompleted(Job job, int index, TrackResult result, Throwable error) {
        synchronized (this) {
            if (jobs.get(job.key) != job || job.finished != index) return;
            job.finished++;
            pending--;
            if (result != null) progress(job, result.loaded, result.queued);
            if (job.entryQueued == 0) {
                if (result != null && result.skipped) job.skipped++;
                else job.failed++;
                if (result != null && result.errorKey != null) job.errorKey = result.errorKey;
            }
            job.entryLoaded = 0;
            job.entryQueued = 0;
            if (job.finished == job.tracks.size()) finish(job);
            else executor.execute(() -> next(job));
        }
    }

    private void cancel(Job job) {
        synchronized (this) {
            if (jobs.get(job.key) != job) return;
            int unfinished = job.tracks.size() - job.finished;
            // A queue commit can precede its completion-stage callback. Retain
            // that success rather than also labelling the same entry cancelled.
            job.cancelled = Math.max(0, unfinished - (job.entryQueued > 0 ? 1 : 0));
            pending -= unfinished;
            job.finished = job.tracks.size();
            finish(job);
        }
    }

    public void cancelGuild(long guildId) {
        List<Job> removed;
        synchronized (this) { removed = jobs.values().stream().filter(j -> j.key.guildId == guildId).toList(); }
        removed.forEach(this::cancel);
    }

    /** Nonblocking observation, including gaps between consecutive entries. */
    public boolean hasPending(long guildId) {
        return jobs.keySet().stream().anyMatch(key -> key.guildId == guildId);
    }

    private void finish(Job job) {
        jobs.remove(job.key, job);
        job.timeout.cancel(false);
        log("COMPLETE", job);
        // User callbacks run off the coordinator lock and cannot prevent cleanup.
        Snapshot result = snapshot(job);
        executor.execute(() -> job.completion.complete(result));
    }

    private synchronized Snapshot snapshot(Job job) {
        return new Snapshot(job.id, job.requestId, job.key.guildId, job.userId, "PLAYLIST_LOAD", job.playlistId,
                job.tracks.size(), job.submitted, job.loaded, job.queued, job.failed, job.skipped,
                job.cancelled, job.tracks.size() - job.finished, Math.max(0L, clock.millis() - job.started), job.errorKey);
    }

    private void log(String event, Job job) {
        LOG.info("[PlaylistBatch] event={} state={}", event, snapshot(job));
    }

    @Override public void close() {
        List<Job> removed;
        synchronized (this) { closed = true; removed = new ArrayList<>(jobs.values()); }
        removed.forEach(this::cancel);
        executor.shutdown();
    }

    private static final class Job {
        final Key key;
        final String id = UUID.randomUUID().toString();
        final String requestId = UUID.randomUUID().toString();
        // Do not log user-controlled playlist names/URLs; a stable digest identifies duplicates.
        final String playlistId;
        final Long userId;
        final long started;
        final List<Function<EntryContext, CompletionStage<TrackResult>>> tracks;
        final CompletableFuture<Snapshot> completion = new CompletableFuture<>();
        java.util.concurrent.ScheduledFuture<?> timeout;
        int submitted;
        volatile int finished;
        String errorKey;
        final IntPredicate available;
        final IntPredicate retryable;
        int recoveryAttempts;
        int loaded;
        int queued;
        int entryLoaded;
        int entryQueued;
        int failed;
        int skipped;
        int cancelled;
        Job(Key key, Long userId, List<Function<EntryContext, CompletionStage<TrackResult>>> tracks, long started, IntPredicate available, IntPredicate retryable) {
            this.key = key; this.userId = userId; this.tracks = List.copyOf(tracks);
            this.started = started;
            this.available = available;
            this.retryable = retryable;
            this.playlistId = UUID.nameUUIDFromBytes(key.playlist.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
        }
    }
}
