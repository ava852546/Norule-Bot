package com.norule.musicbot.domain.music;

import com.norule.musicbot.domain.music.MusicPlaybackMetrics.Backend;
import com.norule.musicbot.domain.music.MusicPlaybackMetrics.Counter;
import com.norule.musicbot.domain.music.MusicPlaybackMetrics.Period;
import com.norule.musicbot.domain.music.MusicPlaybackMetrics.Source;
import com.norule.musicbot.domain.music.MusicPlaybackMetrics.Stage;
import com.norule.musicbot.domain.music.MusicPlaybackMetrics.State;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class MusicPlaybackMetricsTest {
    @Test
    void reportsOneTerminalOutcomePerTrackAndPreservesBatchAttribution() {
        var metrics = new MusicPlaybackMetrics(new TestClock(), 128);
        var first = metrics.begin(Source.SPOTIFY, 1, "request", MusicPlaybackMetrics.RequestOrigin.PLAYLIST_LOAD,
                "batch", "batch:0");
        var next = first.nextTrack();
        first.attach();
        first.queued();
        first.queued();
        first.audioFrame(Backend.COMPANION);
        first.audioFrame(Backend.COMPANION);
        first.completed();
        first.cancel(false);
        next.attach();
        next.queued();
        next.cancel(true);
        next.failure();
        var outcomes = metrics.collect();
        assertEquals(java.util.List.of(Counter.PLAYED, Counter.COMPLETED, Counter.SKIPPED),
                outcomes.stream().map(MusicPlaybackMetrics.Outcome::result).toList());
        assertEquals("batch", outcomes.getFirst().batchId());
        assertEquals("request", outcomes.getFirst().requestId());
        assertEquals(Source.SPOTIFY, outcomes.getFirst().source());
        assertEquals(Source.YOUTUBE, outcomes.getFirst().resolvedSource());
        assertEquals(Backend.COMPANION, outcomes.getFirst().backend());
        assertEquals(outcomes.get(0).trackId(), outcomes.get(1).trackId());
        assertNotEquals(outcomes.get(0).trackId(), outcomes.get(2).trackId());
        var counts = metrics.snapshot(Period.HOUR_1).sources().get(Source.SPOTIFY);
        assertEquals(1, counts.count(Counter.ENTRY_REQUESTED));
        assertEquals(0, counts.count(Counter.REQUESTED));
        assertEquals(2, counts.count(Counter.QUEUED));
        assertEquals(1, counts.count(Counter.COMPLETED));
        assertEquals(0, counts.count(Counter.FAILED));
    }

    @Test
    void hourWindowUsesEventTimeAndKeepsTheCutoffMillisecond() {
        var clock = new TestClock();
        var metrics = new MusicPlaybackMetrics(clock, 128);
        var request = metrics.begin(Source.YOUTUBE, 12, null);
        request.attach();
        request.queued();
        metrics.collect();
        clock.advance(Duration.ofHours(1));
        assertEquals(1, metrics.snapshot(Period.HOUR_1).sources().get(Source.YOUTUBE).count(Counter.QUEUED));
        clock.advance(Duration.ofMillis(1));
        assertTrue(metrics.snapshot(Period.HOUR_1).sources().isEmpty());
        request.audioFrame(Backend.YOUTUBE_SOURCE);
        metrics.collect();
        var counts = metrics.snapshot(Period.HOUR_1).sources().get(Source.YOUTUBE);
        assertEquals(1, counts.count(Counter.PLAYED));
        assertEquals(0, counts.count(Counter.QUEUED));
        assertTrue(counts.smallSample());
        assertEquals(counts.p95StartupMs(), counts.p99StartupMs());
        assertEquals("BUCKET_UPPER_BOUND", counts.percentileMethod());
    }

    @Test
    void separatesRequestSourceFromBackendAndRequiresAFrameForFinalSuccess() {
        var clock = new TestClock();
        var metrics = new MusicPlaybackMetrics(clock, 128);
        var request = metrics.begin(Source.SPOTIFY, 91, "request-1");
        request.metadata(Backend.SPOTIFY_API, true);
        request.metadata(Backend.SPOTIFY_API, true);
        assertTrue(request.attach());
        assertFalse(request.attach());
        request.attempt(Backend.YOUTUBE_SOURCE);
        request.streamReady(Backend.YOUTUBE_SOURCE);
        metrics.collect();
        assertNull(metrics.snapshot(Period.HOURS_24).sources().get(Source.SPOTIFY).finalRate());

        clock.advance(Duration.ofMillis(122));
        request.audioFrame(Backend.YOUTUBE_SOURCE);
        request.error(Backend.YOUTUBE_SOURCE, Stage.PLAYBACK, "CDN_FAILED", true);
        request.failure();
        metrics.collect();
        var snapshot = metrics.snapshot(Period.SINCE_START);
        var spotify = snapshot.sources().get(Source.SPOTIFY);
        assertEquals(1, spotify.count(Counter.REQUESTED));
        assertEquals(1, spotify.count(Counter.METADATA_READY));
        assertEquals(1, spotify.count(Counter.FIRST_PLAYED));
        assertEquals(1, spotify.count(Counter.INTERRUPTED));
        assertEquals(1, spotify.affectedGuildsLowerBound());
        assertEquals(1.0, spotify.finalRate());
        assertEquals(122L, spotify.averageStartupMs());
        assertEquals(250L, spotify.p95StartupMs());
        assertFalse(snapshot.sources().containsKey(Source.YOUTUBE));
        assertEquals(1, snapshot.backends().get(Backend.YOUTUBE_SOURCE).count(Counter.PLAYED));
    }

    @Test
    void deduplicatesRetriesAndKeepsFallbackAndCancellationOutcomesSeparate() {
        var metrics = new MusicPlaybackMetrics(new TestClock(), 128);
        var recovered = metrics.begin(Source.YOUTUBE, 1, null);
        recovered.attach();
        recovered.attempt(Backend.COMPANION);
        recovered.fallback();
        recovered.playbackRetry(1);
        recovered.playbackRetry(1);
        recovered.audioFrame(Backend.YOUTUBE_SOURCE);
        recovered.audioFrame(Backend.YOUTUBE_SOURCE);

        var cancelled = metrics.begin(Source.YOUTUBE, 2, null);
        cancelled.attach();
        cancelled.cancel(false);
        cancelled.failure();
        cancelled.error(Backend.COMPANION, Stage.CDN, "HTTP_FORBIDDEN", true);
        var skipped = metrics.begin(Source.YOUTUBE, 2, null);
        skipped.attach();
        skipped.cancel(true);
        skipped.audioFrame(Backend.COMPANION);
        var failed = metrics.begin(Source.YOUTUBE, 3, null);
        failed.attach();
        failed.failure();
        metrics.collect();
        var result = metrics.snapshot(Period.MINUTES_5).sources().get(Source.YOUTUBE);
        assertEquals(4, result.count(Counter.REQUESTED));
        assertEquals(1, result.count(Counter.RETRY));
        assertEquals(1, result.count(Counter.FALLBACK));
        assertEquals(1.0, result.rate(Counter.RETRY_PLAYED, Counter.RETRY));
        assertEquals(1.0, result.rate(Counter.FALLBACK_PLAYED, Counter.FALLBACK));
        assertEquals(1, result.count(Counter.CANCELLED));
        assertEquals(1, result.count(Counter.SKIPPED));
        assertEquals(0, result.count(Counter.FIRST_PLAYED));
        assertEquals(0.5, result.finalRate());
        assertTrue(result.errors().isEmpty());
    }

    @Test
    void healthUsesRequiredStageAndExpiresEvidenceWithoutProbing() {
        var clock = new TestClock();
        var metrics = new MusicPlaybackMetrics(clock, 128);
        var enabled = Map.of(Backend.COMPANION, true, Backend.EJS_CIPHER, true, Backend.SPOTIFY_API, false);
        metrics.observe(Backend.COMPANION, Stage.HTTP, null, 0);
        metrics.collect();
        assertEquals(State.UNKNOWN, metrics.evaluateHealth(enabled).get(Backend.COMPANION).state());
        assertEquals(State.DISABLED, metrics.evaluateHealth(enabled).get(Backend.SPOTIFY_API).state());

        for (int i = 0; i < 7; i++) metrics.observe(Backend.COMPANION, Stage.CDN, "HTTP_FORBIDDEN", 1, "one-video");
        metrics.collect();
        assertEquals(State.UNKNOWN, metrics.evaluateHealth(enabled).get(Backend.COMPANION).state());

        for (int i = 0; i < 5; i++) {
            metrics.observe(Backend.COMPANION, Stage.CDN, "HTTP_FORBIDDEN", i + 1, "video-" + i);
            metrics.observe(Backend.EJS_CIPHER, Stage.CIPHER, "CIPHER_FAILURE", 0);
        }
        metrics.collect();
        assertEquals(State.UNAVAILABLE, metrics.evaluateHealth(enabled).get(Backend.COMPANION).state());
        assertEquals(State.UNAVAILABLE, metrics.evaluateHealth(enabled).get(Backend.EJS_CIPHER).state());

        clock.advance(Duration.ofMillis(1));
        metrics.observe(Backend.COMPANION, Stage.CDN, null, 0);
        metrics.observe(Backend.COMPANION, Stage.PLAYBACK, null, 0);
        metrics.collect();
        var recovered = metrics.evaluateHealth(enabled).get(Backend.COMPANION);
        assertEquals(State.HEALTHY, recovered.state());
        assertEquals(clock.instant(), recovered.changedAt());
        clock.advance(Duration.ofMinutes(31));
        assertEquals(State.UNKNOWN, metrics.evaluateHealth(enabled).get(Backend.COMPANION).state());
    }

    @Test
    void bucketsAreBoundedAndRestoredWithoutChangingTheStartupCounter() {
        var clock = new TestClock();
        var metrics = new MusicPlaybackMetrics(clock, 16);
        for (int i = 0; i < 31 * 24; i++) {
            metrics.begin(Source.BILIBILI, i, "sample").failure();
            metrics.collect();
            clock.advance(Duration.ofHours(1));
        }
        var rows = metrics.exportHours();
        assertEquals(719, rows.size());
        var restored = new MusicPlaybackMetrics(clock, 16);
        restored.restoreHours(rows);
        assertEquals(719, restored.snapshot(Period.DAYS_30).sources().get(Source.BILIBILI).count(Counter.REQUESTED));
        assertEquals(0, restored.snapshot(Period.SINCE_START).sources().get(Source.BILIBILI).count(Counter.REQUESTED));
        for (int i = 0; i < 100; i++) restored.begin(Source.BILIBILI, 0, "sample");
        assertEquals(84L, restored.snapshot(Period.SINCE_START).droppedEvents());
    }

    @Test
    void concurrentObservationsAreCountedExactlyBelowTheQueueLimit() throws Exception {
        var metrics = new MusicPlaybackMetrics(new TestClock(), 16_384);
        try (var executor = Executors.newFixedThreadPool(8)) {
            var jobs = IntStream.range(0, 8).mapToObj(worker -> executor.submit(() -> {
                for (int i = 0; i < 250; i++) metrics.begin(Source.BILIBILI, worker, "sample").failure();
            })).toList();
            for (var job : jobs) job.get(5, TimeUnit.SECONDS);
        }
        metrics.collect();
        var snapshot = metrics.snapshot(Period.SINCE_START);
        assertEquals(0, snapshot.droppedEvents());
        assertEquals(2_000, snapshot.sources().get(Source.BILIBILI).count(Counter.REQUESTED));
        assertEquals(2_000, snapshot.sources().get(Source.BILIBILI).count(Counter.FAILED));
    }

    private static final class TestClock extends Clock {
        private Instant now = Instant.parse("2026-01-01T00:00:00Z");
        void advance(Duration duration) { now = now.plus(duration); }
        @Override public Instant instant() { return now; }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
    }
}
