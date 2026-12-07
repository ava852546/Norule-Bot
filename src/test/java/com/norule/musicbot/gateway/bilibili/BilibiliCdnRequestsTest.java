package com.norule.musicbot.gateway.bilibili;

import com.norule.musicbot.config.domain.MusicConfig;
import com.norule.musicbot.domain.music.bilibili.BilibiliCircuitBreaker.State;
import com.norule.musicbot.domain.music.bilibili.BilibiliFailureStage;
import com.norule.musicbot.domain.music.bilibili.BilibiliRequestException;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.*;

class BilibiliCdnRequestsTest {
    private final TestClock clock = new TestClock();
    private final BilibiliCdnRequests cdn = new BilibiliCdnRequests(
            new MusicConfig.Bilibili.CircuitBreaker(true, 2, 60, 3), clock);

    @Test
    void restrictedVideoReleasesItsSlotAndDoesNotTripTheCdn() {
        for (int i = 0; i < 8; i++) {
            cdn.finish(cdn.acquire("restricted", "id"), false, 403, false, 0);
        }
        assertEquals(State.CLOSED, cdn.state());
        cdn.finish(cdn.acquire("other-video", "other"), true, 206, false, 0);
    }

    @Test
    void cooldownPermitsOneProbeAndIgnoresResponsesFromThePreviousGeneration() {
        var old = cdn.acquire("old", "old");
        fail();
        fail();
        assertEquals(State.OPEN, cdn.state());
        var failure = assertThrows(BilibiliRequestException.class, () -> cdn.acquire("other", "blocked"));
        assertEquals(BilibiliFailureStage.CDN, failure.stage());
        assertFalse(failure.retryable());
        clock.advance(3_000);
        var probe = cdn.acquire("other", "probe");
        assertEquals(State.HALF_OPEN, probe.state());
        cdn.finish(old, true, 200, false, 0);
        assertThrows(BilibiliRequestException.class, () -> cdn.acquire("other", "duplicate-probe"));
        cdn.finish(probe, false, 567, true, 0);
        assertEquals(State.OPEN, cdn.state());
        clock.advance(3_000);
        cdn.finish(cdn.acquire("other", "recovered"), true, 206, false, 0);
        assertEquals(State.CLOSED, cdn.state());
    }

    @Test
    void retryAfterAndAdmissionAreSharedAcrossVideosWithoutHoldingAWorker() {
        var attempts = java.util.stream.IntStream.range(0, 4)
                .mapToObj(i -> cdn.acquire("video-" + i, "correlation-" + i)).toList();
        assertThrows(BilibiliRequestException.class, () -> cdn.acquire("fifth", "fifth"));
        cdn.finish(attempts.getFirst(), false, 429, true, 9_000);
        assertFalse(cdn.mayRetry(attempts.get(1)));
        for (var attempt : attempts.subList(1, attempts.size())) cdn.finish(attempt, false, 403, false, 0);
        clock.advance(8_999);
        assertThrows(BilibiliRequestException.class, () -> cdn.acquire("other", "early"));
        clock.advance(1);
        cdn.finish(cdn.acquire("other", "ready"), true, 200, false, 0);
        long first = BilibiliCdnRequests.backoffMillis(0);
        long second = BilibiliCdnRequests.backoffMillis(1);
        assertTrue(first >= 250 && first <= 375);
        assertTrue(second >= 500 && second <= 750);
    }

    private void fail() {
        cdn.finish(cdn.acquire("video", "failed"), false, 567, true, 0);
    }

    private static final class TestClock extends Clock {
        private Instant now = Instant.parse("2026-12-07T00:00:00Z");

        void advance(long millis) { now = now.plusMillis(millis); }
        @Override public Instant instant() { return now; }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
    }
}
