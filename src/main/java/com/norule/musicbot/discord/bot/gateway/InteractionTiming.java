package com.norule.musicbot.discord.bot.gateway;

import net.dv8tion.jda.api.interactions.Interaction;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Captures local elapsed times without retaining the interaction or its token. */
public final class InteractionTiming {
    private static final ThreadLocal<InteractionTiming> CURRENT = new ThreadLocal<>();
    private static final Map<Long, InteractionTiming> SUBMITTED = new LinkedHashMap<>();
    private final long interactionId;
    private final long receivedAt;
    private final long receivedNanos = System.nanoTime();
    private final long eventAgeMs;
    private long dispatchNanos;
    private volatile long queuedNanos;
    private volatile long startedNanos;
    private volatile long completedNanos;
    private volatile long submittedNanos;
    private volatile long acknowledgedNanos;
    private volatile long httpStartedNanos;
    private volatile long httpCompletedNanos;

    private InteractionTiming(Interaction event, long nowMillis) {
        interactionId = event.getIdLong();
        receivedAt = nowMillis;
        eventAgeMs = nowMillis - event.getTimeCreated().toInstant().toEpochMilli();
    }

    static void receive(Interaction event, Runnable dispatch) {
        InteractionTiming previous = CURRENT.get();
        CURRENT.set(new InteractionTiming(event, System.currentTimeMillis()));
        try {
            dispatch.run();
        } finally {
            if (previous == null) CURRENT.remove();
            else CURRENT.set(previous);
        }
    }

    static void routed() {
        InteractionTiming timing = CURRENT.get();
        if (timing != null) timing.dispatchNanos = System.nanoTime();
    }

    public static InteractionTiming current(Interaction event, long nowMillis) {
        InteractionTiming timing = CURRENT.get();
        return timing != null && timing.interactionId == event.getIdLong() ? timing
                : new InteractionTiming(event, nowMillis);
    }

    public void queued() { queuedNanos = System.nanoTime(); }
    public void started() { startedNanos = System.nanoTime(); }
    public void completed() { completedNanos = System.nanoTime(); }
    public void submitted() {
        submittedNanos = System.nanoTime();
        synchronized (SUBMITTED) {
            while (!SUBMITTED.isEmpty()) {
                var oldest = SUBMITTED.entrySet().iterator().next();
                if (SUBMITTED.size() < 4096 && submittedNanos - oldest.getValue().submittedNanos < TimeUnit.SECONDS.toNanos(3)) break;
                SUBMITTED.remove(oldest.getKey());
            }
            SUBMITTED.put(interactionId, this);
        }
    }

    public void ackCompleted() {
        acknowledgedNanos = System.nanoTime();
        release();
    }

    public void release() {
        synchronized (SUBMITTED) { SUBMITTED.remove(interactionId, this); }
    }

    static InteractionTiming httpStarted(String path) {
        if (!path.startsWith("/interactions/") || !path.endsWith("/callback")) return null;
        int idStart = "/interactions/".length();
        int idEnd = path.indexOf('/', idStart);
        if (idEnd <= idStart) return null;
        try {
            long id = Long.parseUnsignedLong(path, idStart, idEnd, 10);
            synchronized (SUBMITTED) {
                var timing = SUBMITTED.get(id);
                if (timing != null && timing.httpStartedNanos == 0) timing.httpStartedNanos = System.nanoTime();
                return timing;
            }
        } catch (NumberFormatException invalidId) {
            return null;
        }
    }

    void httpCompleted() { httpCompletedNanos = System.nanoTime(); }

    public boolean handlerStarted() { return startedNanos != 0; }
    public boolean handlerCompleted() { return completedNanos != 0; }
    boolean requestSent() { return httpStartedNanos != 0; }

    public String localDeadlineStage() {
        if (eventAgeMs >= 2000) return "GATEWAY_DELAY";
        Long dispatchWait = elapsed(receivedNanos, dispatchNanos);
        if (dispatchWait != null && eventAgeMs + dispatchWait >= 2000) return "DISPATCH_DELAY";
        return "INTERACTION_EXPIRED";
    }

    public long eventAgeNowMs() {
        return eventAgeMs + elapsed(receivedNanos, System.nanoTime());
    }

    public String fields() {
        long now = acknowledgedNanos == 0 ? System.nanoTime() : acknowledgedNanos;
        long started = startedNanos;
        long completed = completedNanos;
        long submitted = submittedNanos;
        return " interactionId=" + interactionId + " receivedAt=" + receivedAt
                + " eventAgeMs=" + eventAgeMs + " dispatchAt=" + wallTime(dispatchNanos)
                + " dispatchWaitMs=" + elapsed(receivedNanos, dispatchNanos)
                + " handlerStartedAt=" + wallTime(started) + " handlerCompletedAt=" + wallTime(completed)
                + " queueWaitMs=" + elapsed(queuedNanos, started) + " processingMs=" + elapsed(started, completed)
                + " ackSubmittedAt=" + wallTime(submitted) + " ackCompletedAt=" + wallTime(acknowledgedNanos)
                + " restQueueWaitMs=" + elapsed(submitted, httpStartedNanos)
                + " restLatencyMs=" + elapsed(httpStartedNanos, httpCompletedNanos)
                + " ackRoundTripMs=" + elapsed(submitted, acknowledgedNanos)
                + " ackLatencyMs=" + (eventAgeMs + elapsed(receivedNanos, now))
                + " deadlineRemainingMs=" + (submitted == 0 ? null : 3000 - eventAgeMs - elapsed(receivedNanos, submitted));
    }

    private Long wallTime(long nanos) {
        return nanos == 0 ? null : receivedAt + elapsed(receivedNanos, nanos);
    }

    private static Long elapsed(long start, long end) {
        return start == 0 || end == 0 || end < start ? null : TimeUnit.NANOSECONDS.toMillis(end - start);
    }
}
