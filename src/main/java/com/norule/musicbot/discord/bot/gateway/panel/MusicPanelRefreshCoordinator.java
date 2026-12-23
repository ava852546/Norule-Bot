package com.norule.musicbot.discord.bot.gateway.panel;

import com.norule.musicbot.discord.bot.gateway.DiscordRateLimitInterceptor.RateLimit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.EnumSet;
import java.util.ArrayDeque;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import java.util.function.LongSupplier;

/** Per-guild bounded pending work. JDA owns rate limiting for the single submitted edit. */
public final class MusicPanelRefreshCoordinator implements AutoCloseable {
    private final com.norule.musicbot.domain.monitoring.LatencyHistogram refreshLatency = new com.norule.musicbot.domain.monitoring.LatencyHistogram();
    public static final long DEBOUNCE_MILLIS = 750L;
    public static final long MIN_UPDATE_INTERVAL_MILLIS = 1_000L;
    private static final Logger LOGGER = LoggerFactory.getLogger(MusicPanelRefreshCoordinator.class);
    private static final long IDLE_RESET = TimeUnit.MINUTES.toNanos(5);
    private static final int MAX_PROGRESS_LEVEL = 4;
    private static final String MESSAGE_EDIT_ROUTE = "/channels/{id}/messages/{id}";
    private final Map<Long, RefreshState> states = new ConcurrentHashMap<>();
    private final Map<String, Patch> activePatches = new ConcurrentHashMap<>();
    private final ScheduledExecutorService scheduler;
    private final LongSupplier nanoTime;
    private final BiFunction<Long, Set<RefreshReason>, CompletableFuture<Update>> prepare;
    private volatile boolean closed;

    public MusicPanelRefreshCoordinator(ScheduledExecutorService scheduler,
            BiFunction<Long, Set<RefreshReason>, CompletableFuture<Update>> prepare) {
        this(scheduler, prepare, System::nanoTime);
    }

    MusicPanelRefreshCoordinator(ScheduledExecutorService scheduler,
            BiFunction<Long, Set<RefreshReason>, CompletableFuture<Update>> prepare, LongSupplier nanoTime) {
        this.scheduler = scheduler;
        this.prepare = prepare;
        this.nanoTime = nanoTime;
    }

    public void requestRefresh(long guildId, RefreshReason reason) {
        requestRefresh(guildId, reason, false);
    }

    /** Batch-derived changes remain dirty without a timer until completion or a real operation. */
    public void requestRefresh(long guildId, RefreshReason reason, boolean batchQueueChange) {
        while (!closed) {
            RefreshState state = states.computeIfAbsent(guildId, ignored -> new RefreshState());
            synchronized (state) {
                if (states.get(guildId) != state) {
                    continue;
                }
                if (closed) {
                    states.remove(guildId, state);
                    return;
                }
                LOGGER.debug("[NoRule] panel.refresh.requested guildId={} reason={}", guildId, reason);
                boolean coalesced = state.inFlight || !state.pending.isEmpty();
                if (coalesced) state.coalescedCount++;
                if (reason.highPriority()) {
                    state.pending.removeIf(pending -> !pending.highPriority());
                    cancelProgressTask(state);
                } else if (state.pending.stream().anyMatch(RefreshReason::highPriority)) {
                    return;
                }
                if (state.pending.isEmpty()) {
                    state.requestedAt = nanoTime.getAsLong();
                    state.batchOnly = batchQueueChange;
                } else {
                    state.batchOnly &= batchQueueChange;
                }
                state.pending.add(reason);
                if (coalesced) {
                    LOGGER.debug("[NoRule] Music panel refresh coalesced: guildId={} reason={} pendingReasons={}",
                            guildId, reason, state.pending);
                }
                schedule(guildId, state);
                return;
            }
        }
    }

    /** Manual operations share the same flight barrier as automatic refreshes. */
    public CompletableFuture<Void> submit(long guildId, Supplier<CompletableFuture<Update>> prepareManual) {
        while (!closed) {
            RefreshState state = states.computeIfAbsent(guildId, ignored -> new RefreshState());
            synchronized (state) {
                if (states.get(guildId) != state) {
                    continue;
                }
                if (closed) {
                    break;
                }
                if (state.manual.size() >= 20) {
                    return CompletableFuture.failedFuture(new IllegalStateException("Music panel command queue is full; try again later."));
                }
                ManualWork work = new ManualWork(prepareManual, new CompletableFuture<>(), nanoTime.getAsLong());
                state.manual.add(work);
                cancelProgressTask(state);
                schedule(guildId, state);
                return work.result();
            }
        }
        return CompletableFuture.failedFuture(new IllegalStateException("Music panel scheduler is closed."));
    }

    private static void cancelProgressTask(RefreshState state) {
        if (state.backgroundTask && state.task != null) {
            state.task.cancel(false);
            state.task = null;
            state.taskVersion++;
        }
    }

    private void schedule(long guildId, RefreshState state) {
        if (!closed && !state.inFlight && state.task == null
                && ((!state.pending.isEmpty() && !state.batchOnly) || !state.manual.isEmpty())) {
            try {
                long now = nanoTime.getAsLong();
                long remaining = state.submitted ? Math.max(0, state.nextSubmission - now) : 0;
                // Stable per-guild staggering; foreground events retain the short debounce.
                state.backgroundTask = state.manual.isEmpty()
                        && state.pending.stream().noneMatch(RefreshReason::highPriority);
                long cooldown = cooldownRemaining(state, now, state.backgroundTask);
                long debounce = DEBOUNCE_MILLIS + (state.backgroundTask
                        ? Math.floorMod(Long.hashCode(guildId), 251) : 0);
                long ordinaryDelay = Math.max(TimeUnit.MILLISECONDS.toNanos(debounce), remaining);
                if (cooldown > ordinaryDelay) state.cooldownDeferredCount++;
                long taskVersion = ++state.taskVersion;
                state.task = scheduler.schedule(() -> drain(guildId, state, taskVersion),
                        Math.max(ordinaryDelay, cooldown), TimeUnit.NANOSECONDS);
                state.scheduledCount++;
            } catch (RejectedExecutionException failure) {
                state.manual.forEach(work -> work.result().completeExceptionally(failure));
                state.manual.clear();
                state.pending.clear();
                states.remove(guildId, state);
                LOGGER.debug("[NoRule] Music panel refresh scheduler unavailable: guildId={}", guildId, failure);
            }
        }
    }

    private void drain(long guildId, RefreshState state, long taskVersion) {
        Set<RefreshReason> reasons;
        long generation;
        synchronized (state) {
            if (closed || states.get(guildId) != state || state.taskVersion != taskVersion) {
                return;
            }
            state.task = null;
            if (cooldownRemaining(state, nanoTime.getAsLong(), state.backgroundTask) > 0) {
                schedule(guildId, state);
                return;
            }
            state.inFlight = true;
            state.flightFinished = new CompletableFuture<>();
            state.activeManual = state.manual.poll();
            reasons = state.activeManual == null ? Set.copyOf(state.pending) : Set.of(RefreshReason.MANUAL);
            state.activeReasons = reasons;
            state.startedAt = nanoTime.getAsLong();
            state.activeRequestedAt = state.activeManual == null ? state.requestedAt : state.activeManual.requestedAt();
            state.lastScheduleWaitMs = TimeUnit.NANOSECONDS.toMillis(state.startedAt - state.activeRequestedAt);
            state.admitted = false;
            state.lastAdmissionWaitMs = 0;
            if (state.activeManual == null) {
                state.pending.clear();
            }
            generation = state.generation;
        }
        // Rendering may read player locks: never hold the refresh lock while rendering.
        try {
            (state.activeManual == null ? prepare.apply(guildId, reasons) : state.activeManual.prepare().get())
                    .whenComplete((update, failure) -> {
                if (failure != null) {
                    finish(guildId, state, generation, null, failure);
                } else {
                    deliver(guildId, state, generation, reasons, update);
                }
            });
        } catch (RuntimeException failure) {
            finish(guildId, state, generation, null, failure);
        }
    }

    private void deliver(long guildId, RefreshState state, long generation, Set<RefreshReason> reasons, Update update) {
        CompletableFuture<Void> delivery;
        synchronized (state) {
            if (closed || generation != state.generation || update == null) {
                finish(guildId, state, generation, null, null);
                return;
            }
            try {
                if (update.sameContent(state.lastSent)) {
                    state.unchangedCount++;
                    LOGGER.debug("[NoRule] Music panel refresh skipped: guildId={} reason=UNCHANGED", guildId);
                    finish(guildId, state, generation, null, null);
                    return;
                }
                LOGGER.debug("[NoRule] panel.refresh.prepared guildId={} channelId={} messageId={} reason={}",
                        guildId, update.channelId(), update.messageId(), reasons);
                state.submitted = true;
                state.preparedCount++;
                state.nextSubmission = nanoTime.getAsLong() + TimeUnit.MILLISECONDS.toNanos(MIN_UPDATE_INTERVAL_MILLIS);
                state.deliveryVersion = state.contentVersion;
                delivery = update.send().get();
            } catch (RuntimeException failure) {
                finish(guildId, state, generation, null, failure);
                return;
            }
        }
        delivery.whenComplete((ignored, failure) -> finish(guildId, state, generation, update, failure));
    }

    private void finish(long guildId, RefreshState state, long generation, Update update, Throwable failure) {
        synchronized (state) {
            long now = nanoTime.getAsLong();
            state.lastTotalMs = TimeUnit.NANOSECONDS.toMillis(now - state.activeRequestedAt);
            state.lastRestMs = state.admitted ? TimeUnit.NANOSECONDS.toMillis(now - state.admittedAt) : 0;
            Throwable cause = failure;
            while (cause instanceof java.util.concurrent.CompletionException && cause.getCause() != null) {
                cause = cause.getCause();
            }
            Patch patch = detachPatch(state);
            if (patch != null && generation == state.generation && !closed) {
                Feedback feedback = patch.feedback.get();
                state.rateLimitedCount += feedback.count();
                state.cooldown = patch.completedCooldown(feedback, now, cause);
            }
            String result;
            if (closed || generation != state.generation || cause instanceof java.util.concurrent.CancellationException) {
                state.cancelledCount++;
                result = "CANCELLED";
            } else if (failure != null) {
                state.failedCount++;
                result = "FAILED";
            } else if (state.admitted) {
                state.successCount++;
                refreshLatency.record(state.lastTotalMs);
                result = "SUCCESS";
            } else {
                state.skippedCount++;
                result = "SKIPPED";
            }
            state.totalDurations[state.durationCursor++ % state.totalDurations.length] = state.lastTotalMs;
            state.durationCursor %= state.totalDurations.length;
            state.durationSamples = Math.min(state.totalDurations.length, state.durationSamples + 1);
            LOGGER.debug("event=MUSIC_PANEL_REFRESH_METRIC guildId={} reasons={} result={} queueDepth={} "
                            + "scheduleWaitMs={} admissionWaitMs={} restMs={} totalMs={}",
                    guildId, state.activeReasons, result, state.manual.size() + (state.pending.isEmpty() ? 0 : 1),
                    state.lastScheduleWaitMs, state.lastAdmissionWaitMs, state.lastRestMs, state.lastTotalMs);
            // Dirty batches can deliberately wait minutes; admission and debounce are
            // separate from the JDA queue/REST completion measured after submission.
            if (state.admitted && state.lastRestMs > 5_000 && (!state.slowLogged
                    || now - state.lastSlowLogAt >= TimeUnit.MINUTES.toNanos(1))) {
                LOGGER.warn("[NoRule] panel.refresh.slow phase=REST guildId={} reasons={} scheduleWaitMs={} admissionWaitMs={} restMs={} totalMs={}",
                        guildId, state.activeReasons, state.lastScheduleWaitMs, state.lastAdmissionWaitMs,
                        state.lastRestMs, state.lastTotalMs);
                state.slowLogged = true;
                state.lastSlowLogAt = now;
            }
            if (failure != null) {
                LOGGER.debug("[NoRule] panel.refresh.failed guildId={}", guildId, failure);
            } else if (update != null && generation == state.generation && !closed
                    && state.deliveryVersion == state.contentVersion) {
                state.lastSent = update;
                LOGGER.debug("[NoRule] panel.refresh.sent guildId={}", guildId);
            }
            state.inFlight = false;
            CompletableFuture<Void> flightFinished = state.flightFinished;
            state.flightFinished = null;
            ManualWork completed = state.activeManual;
            state.activeManual = null;
            // A failure alone never queues a retry. Only requests arriving during the flight remain.
            if (closed || (!state.submitted && state.lastSent == null && state.pending.isEmpty() && state.manual.isEmpty())) {
                states.remove(guildId, state);
            } else {
                schedule(guildId, state);
            }
            if (completed != null) {
                if (failure != null) {
                    completed.result().completeExceptionally(failure);
                } else if (closed || generation != state.generation) {
                    completed.result().completeExceptionally(new IllegalStateException("Music panel operation was cancelled."));
                } else {
                    completed.result().complete(null);
                }
            }
            flightFinished.complete(null);
        }
    }

    CompletableFuture<Void> flightFinished(long guildId) {
        RefreshState state = states.get(guildId);
        if (state == null) return null;
        synchronized (state) { return state.flightFinished; }
    }

    public void recordCreated(long guildId, Update update) {
        while (!closed) {
            RefreshState state = states.computeIfAbsent(guildId, ignored -> new RefreshState());
            synchronized (state) {
                if (states.get(guildId) != state) {
                    continue;
                }
                if (closed) {
                    states.remove(guildId, state);
                    return;
                }
                if (update != null && (state.lastSent == null
                        || state.lastSent.channelId() != update.channelId()
                        || state.lastSent.messageId() != update.messageId())) {
                    state.submitted = true;
                    state.nextSubmission = nanoTime.getAsLong()
                            + TimeUnit.MILLISECONDS.toNanos(MIN_UPDATE_INTERVAL_MILLIS);
                }
                if (update == null || (state.cooldown != null
                        && !state.cooldown.matches(update.channelId(), update.messageId()))) state.cooldown = null;
                if (state.patch != null && (update == null
                        || !state.patch.matches(update.channelId(), update.messageId()))) detachPatch(state);
                state.lastSent = update;
                state.contentVersion++;
                return;
            }
        }
    }

    public void clear(long guildId) {
        RefreshState state = states.get(guildId);
        if (state == null) {
            return;
        }
        synchronized (state) {
            state.generation++;
            state.pending.clear();
            state.lastSent = null;
            state.cooldown = null;
            detachPatch(state);
            state.manual.forEach(work -> work.result().cancel(false));
            state.manual.clear();
            if (state.activeManual != null) {
                state.activeManual.result().cancel(false);
            }
            if (state.task != null) {
                state.task.cancel(false);
                state.task = null;
                state.taskVersion++;
            }
            // Retain the flight barrier until JDA completes, even across panel replacement.
            if (!state.inFlight) {
                states.remove(guildId, state);
            }
        }
    }

    void recordRemoved(long guildId, long channelId, long messageId) {
        RefreshState state = states.get(guildId);
        if (state == null) return;
        synchronized (state) {
            Update last = state.lastSent;
            if (state.cooldown != null && state.cooldown.matches(channelId, messageId)) state.cooldown = null;
            if (state.patch != null && state.patch.matches(channelId, messageId)) {
                detachPatch(state);
                state.contentVersion++;
            }
            if (last != null && last.channelId() == channelId && last.messageId() == messageId) {
                state.lastSent = null;
                state.contentVersion++;
            }
        }
    }

    public boolean hasPending(long guildId) {
        RefreshState state = states.get(guildId);
        if (state == null) return false;
        synchronized (state) {
            return state.inFlight || !state.pending.isEmpty() || !state.manual.isEmpty();
        }
    }

    public RuntimeMetrics runtimeMetrics() {
        int waiting = 0;
        int active = 0;
        for (RefreshState state : states.values()) {
            synchronized (state) {
                waiting += state.manual.size() + (state.pending.isEmpty() ? 0 : 1);
                if (state.inFlight) active++;
            }
        }
        return new RuntimeMetrics(waiting, active, refreshLatency.sample());
    }

    public record RuntimeMetrics(int waiting, int inFlight,
                                 com.norule.musicbot.domain.monitoring.LatencyHistogram.Sample completion) { }

    /** Dirty batch data alone must not suppress the ordinary progress cadence. */
    public boolean hasScheduledWork(long guildId) {
        RefreshState state = states.get(guildId);
        if (state == null) return false;
        synchronized (state) {
            return state.inFlight || state.task != null || !state.manual.isEmpty();
        }
    }

    public String diagnostics(long guildId) {
        RefreshState state = states.get(guildId);
        if (state == null) return "pendingRefresh=false inFlight=false scheduledCount=0 coalescedCount=0";
        synchronized (state) {
            var completion = metrics(guildId);
            Feedback feedback = state.patch == null ? null : state.patch.feedback.get();
            Cooldown cooldown = feedback != null && feedback.observed() != null ? feedback.observed() : state.cooldown;
            long now = nanoTime.getAsLong();
            return "pendingRefresh=" + (!state.pending.isEmpty() || !state.manual.isEmpty())
                    + " inFlight=" + state.inFlight + " coalescedCount=" + state.coalescedCount
                    + " scheduledCount=" + state.scheduledCount
                    + " completedCount=" + (completion.succeeded() + completion.failed()
                            + completion.cancelled() + completion.skipped())
                    + " sentCount=" + state.sentCount + " unchangedCount=" + state.unchangedCount
                    + " preparedCount=" + state.preparedCount
                    + " route429Count=" + (state.rateLimitedCount + (feedback == null ? 0 : feedback.count()))
                    + " reasons=" + state.activeReasons
                    + " cooldownDeferredCount=" + state.cooldownDeferredCount
                    + " cooldownMs=" + (cooldown == null ? 0 : TimeUnit.NANOSECONDS.toMillis(cooldown.remaining(now, false)))
                    + " progressCooldownMs=" + (cooldown == null ? 0 : TimeUnit.NANOSECONDS.toMillis(cooldown.remaining(now, true)))
                    + " scheduleWaitMs=" + state.lastScheduleWaitMs + " admissionWaitMs=" + state.lastAdmissionWaitMs
                    + " restMs=" + state.lastRestMs + " totalMs=" + state.lastTotalMs
                    + " p95LatencyMs=" + completion.p95Ms() + " p99LatencyMs=" + completion.p99Ms()
                    + " completionMetrics=" + completion;
        }
    }

    /** Completion durations cover the most recent 128 operations, with bounded memory per guild. */
    public Metrics metrics(long guildId) {
        RefreshState state = states.get(guildId);
        if (state == null) return new Metrics(0, 0, 0, 0, 0, 0, 0, 0, 0);
        synchronized (state) {
            long[] values = java.util.Arrays.copyOf(state.totalDurations, state.durationSamples);
            java.util.Arrays.sort(values);
            double mean = java.util.Arrays.stream(values).average().orElse(0);
            return new Metrics(state.successCount, state.failedCount, state.cancelledCount, state.skippedCount,
                    state.coalescedCount, state.unchangedCount, mean,
                    values.length == 0 ? 0 : values[(int) Math.ceil(values.length * .95) - 1],
                    values.length == 0 ? 0 : values[(int) Math.ceil(values.length * .99) - 1]);
        }
    }

    public record Metrics(long succeeded, long failed, long cancelled, long skipped, long coalesced,
                          long unchanged, double meanMs, long p95Ms, long p99Ms) {}

    boolean sameContent(long guildId, Update update) {
        RefreshState state = states.get(guildId);
        if (state == null) return false;
        synchronized (state) {
            return update.sameContent(state.lastSent);
        }
    }

    void recordUnchanged(long guildId) {
        RefreshState state = states.get(guildId);
        if (state != null) {
            synchronized (state) { state.unchangedCount++; }
        }
    }

    void submitted(long guildId) {
        RefreshState state = states.get(guildId);
        if (state != null) {
            synchronized (state) {
                state.submitted = true;
                state.admitted = true;
                state.admittedAt = nanoTime.getAsLong();
                state.lastAdmissionWaitMs = TimeUnit.NANOSECONDS.toMillis(state.admittedAt - state.startedAt);
                state.nextSubmission = nanoTime.getAsLong()
                        + TimeUnit.MILLISECONDS.toNanos(MIN_UPDATE_INTERVAL_MILLIS);
            }
        }
    }

    /** Counts PATCH actions handed to JDA, not renders, GET/POST work or HTTP retry attempts. */
    void patchSubmitted(long guildId, long channelId, long messageId, String requestId) {
        RefreshState state = states.get(guildId);
        if (state == null) return;
        synchronized (state) {
            state.sentCount++;
            submitted(guildId);
            Cooldown cooldown = state.cooldown;
            if (cooldown != null && !cooldown.matches(channelId, messageId)) state.cooldown = cooldown = null;
            Patch patch = new Patch(guildId, channelId, messageId, requestId, cooldown);
            state.patch = patch;
            activePatches.put(requestId, patch);
        }
    }

    /** The interceptor only publishes feedback for an active, identified request. */
    Long observeRateLimit(RateLimit limit) {
        if (!limit.confirmed() || !"MUSIC_PANEL_REFRESH".equals(limit.feature()) || limit.requestId() == null
                || !"PATCH".equals(limit.method()) || !MESSAGE_EDIT_ROUTE.equals(limit.route())) return null;
        Patch patch = activePatches.get(limit.requestId());
        if (patch == null || !Long.toUnsignedString(patch.channelId).equals(limit.majorResourceId())
                || !Long.toUnsignedString(patch.channelId).equals(limit.channelId())
                || !Long.toUnsignedString(patch.messageId).equals(limit.messageId())) return null;
        patch.feedback.updateAndGet(previous -> new Feedback(previous.count() + 1,
                limit.global() ? previous.observed() : Cooldown.observe(patch,
                        previous.observed() == null ? patch.baseline : previous.observed(), limit)));
        return patch.guildId;
    }

    private Patch detachPatch(RefreshState state) {
        Patch patch = state.patch;
        if (patch != null) {
            state.patch = null;
            activePatches.remove(patch.requestId, patch);
        }
        return patch;
    }

    void expireCooldowns() {
        long now = nanoTime.getAsLong();
        states.values().forEach(state -> {
            synchronized (state) { cooldownRemaining(state, now, true); }
        });
    }

    private static long cooldownRemaining(RefreshState state, long now, boolean progress) {
        Cooldown cooldown = state.cooldown;
        if (cooldown == null) return 0;
        if (!state.inFlight && cooldown.remaining(now, true) == 0 && now - cooldown.progressUntil() >= IDLE_RESET) {
            state.cooldown = null;
            return 0;
        }
        return cooldown.remaining(now, progress);
    }

    private record RateLimitKey(String route, String bucketHash, String majorResourceId, String scope) {}

    private record Cooldown(long channelId, long messageId, RateLimitKey key, long until, long progressUntil, int strikes) {
        // Foreground changes respect the resource deadline but can preempt optional progress updates.
        long remaining(long now, boolean progress) {
            return Math.max(Math.max(0, until - now), progress ? progressUntil - now : 0);
        }

        private static long progressDeadline(long now, int strikes) {
            int seconds = switch (strikes) {
                case 1 -> 15;
                case 2 -> 30;
                case 3 -> 60;
                default -> 120;
            };
            return now + TimeUnit.SECONDS.toNanos(seconds);
        }

        static Cooldown observe(Patch patch, Cooldown previous, RateLimit limit) {
            var key = new RateLimitKey(limit.route(), limit.bucketHash(), limit.majorResourceId(), limit.scope());
            long now = limit.observedAtNanos();
            int strikes = previous != null && (previous.key() == null || Objects.equals(previous.key(), key))
                    ? Math.min(5, previous.strikes() + 1) : 1;
            long interval = Math.max(limit.retryAfterMs(), strikes * 1_000L);
            long until = now + Math.min(Long.MAX_VALUE / 2, TimeUnit.MILLISECONDS.toNanos(interval));
            if (previous != null && previous.until() - until > 0) until = previous.until();
            return new Cooldown(patch.channelId, patch.messageId, key, until, progressDeadline(now, strikes), strikes);
        }

        Cooldown restartProgressDelay(long now, int level) {
            return level == 0 ? null : new Cooldown(channelId, messageId, key, until, progressDeadline(now, level), level);
        }

        boolean matches(long channelId, long messageId) {
            return this.channelId == channelId && this.messageId == messageId;
        }
    }

    private record Feedback(long count, Cooldown observed) {}

    private static final class Patch {
        final long guildId;
        final long channelId;
        final long messageId;
        final String requestId;
        final Cooldown baseline;
        final AtomicReference<Feedback> feedback;

        Patch(long guildId, long channelId, long messageId, String requestId, Cooldown cooldown) {
            this.guildId = guildId;
            this.channelId = channelId;
            this.messageId = messageId;
            this.requestId = requestId;
            this.baseline = cooldown;
            this.feedback = new AtomicReference<>(new Feedback(0, null));
        }

        Cooldown completedCooldown(Feedback feedback, long now, Throwable failure) {
            Cooldown observed = feedback.observed();
            if (observed != null) {
                // JDA may have spent the whole interval retrying. Start progress backoff at completion.
                return observed.restartProgressDelay(now, Math.min(MAX_PROGRESS_LEVEL, observed.strikes()));
            }
            if (feedback.count() != 0) return baseline; // Global limits belong to JDA and background admission.
            if (failure instanceof TimeoutException) {
                int level = baseline == null ? 1 : Math.min(MAX_PROGRESS_LEVEL, baseline.strikes() + 1);
                return new Cooldown(channelId, messageId, baseline == null ? null : baseline.key(),
                        now, Cooldown.progressDeadline(now, level), level);
            }
            // Require a clean PATCH after the full interval before speeding up again.
            if (failure == null && baseline != null && baseline.remaining(now, true) == 0) {
                return baseline.restartProgressDelay(now, baseline.strikes() - 1);
            }
            return baseline;
        }

        boolean matches(long channelId, long messageId) {
            return this.channelId == channelId && this.messageId == messageId;
        }
    }

    void discardPrepared(long guildId) {
        RefreshState state = states.get(guildId);
        if (state != null) {
            synchronized (state) {
                state.contentVersion++;
            }
        }
    }

    @Override
    public void close() {
        closed = true;
        states.keySet().forEach(this::clear);
    }

    public record Update(long channelId, long messageId, MusicPanelSnapshot snapshot,
                         Supplier<CompletableFuture<Void>> send) {
        boolean sameContent(Update other) {
            return other != null && channelId == other.channelId && messageId == other.messageId
                    && snapshot != null && other.snapshot != null && snapshot.sameContent(other.snapshot);
        }
    }

    private static final class RefreshState {
        private final ArrayDeque<ManualWork> manual = new ArrayDeque<>();
        private ManualWork activeManual;
        private final EnumSet<RefreshReason> pending = EnumSet.noneOf(RefreshReason.class);
        private ScheduledFuture<?> task;
        private long taskVersion;
        private boolean backgroundTask;
        private boolean batchOnly;
        private boolean inFlight;
        private CompletableFuture<Void> flightFinished;
        private long generation;
        private boolean submitted;
        private long nextSubmission;
        private long contentVersion;
        private long deliveryVersion;
        private long coalescedCount;
        private long scheduledCount;
        private long requestedAt;
        private long activeRequestedAt;
        private long startedAt;
        private long admittedAt;
        private boolean admitted;
        private long lastScheduleWaitMs;
        private long lastAdmissionWaitMs;
        private long lastRestMs;
        private long lastTotalMs;
        private long sentCount;
        private long preparedCount;
        private long unchangedCount;
        private long rateLimitedCount;
        private long cooldownDeferredCount;
        private Patch patch;
        private Cooldown cooldown;
        private long successCount;
        private long failedCount;
        private long cancelledCount;
        private long skippedCount;
        private final long[] totalDurations = new long[128];
        private int durationCursor;
        private int durationSamples;
        private Set<RefreshReason> activeReasons = Set.of();
        private boolean slowLogged;
        private long lastSlowLogAt;
        private Update lastSent;
    }

    private record ManualWork(Supplier<CompletableFuture<Update>> prepare, CompletableFuture<Void> result, long requestedAt) {
    }
}
