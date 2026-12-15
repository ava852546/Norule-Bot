package com.norule.musicbot.service.music;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.*;

class MusicFailureLogTest {
    @Test
    void rateLimitsDuplicateWarningsAndEmitsAnExactSummaryAfterTtl() {
        var clock = new TestClock();
        var log = new MusicFailureLog(clock, 16, Duration.ofMinutes(5));
        var logger = (Logger) LoggerFactory.getLogger(MusicFailureLog.class);
        Level original = logger.getLevel();
        var capture = new ListAppender<ILoggingEvent>();
        capture.start();
        logger.addAppender(capture);
        logger.setLevel(Level.INFO);
        try {
            Throwable repeated = new IllegalStateException("CDN HTTP 567");
            for (int i = 0; i < 100; i++) log.report(failure(567, "BILIBILI_PLAYBACK_FAILED"), context(i % 7 + 1), repeated);
            assertEquals(1, capture.list.size());
            assertEquals(Level.WARN, capture.list.getFirst().getLevel());
            assertEquals(1, traces(capture));

            log.report(failure(403, "BILIBILI_PLAYBACK_FAILED"), context(5), repeated);
            log.report(failure(567, "BILIBILI_PLAYBACK_FAILED"), context(5), new java.io.IOException("other root cause"));
            assertEquals(3, traces(capture));
            clock.millis = 300_000;
            log.flush(false);
            assertTrue(capture.list.stream().anyMatch(event -> event.getLevel() == Level.WARN
                    && event.getFormattedMessage().contains("occurrences=100 suppressedStackTraces=99 affectedGuilds=7")));
            log.report(failure(567, "BILIBILI_PLAYBACK_FAILED"), context(6), repeated);
            assertEquals(4, traces(capture));
        } finally {
            logger.setLevel(original);
            logger.detachAppender(capture);
            capture.stop();
        }
    }

    @Test
    void capacityEvictsOldestAndDuplicatesKeepOnlyFirstTraceEvenInDebug() {
        var log = new MusicFailureLog(new TestClock(), 1, Duration.ofMinutes(5));
        var logger = (Logger) LoggerFactory.getLogger(MusicFailureLog.class);
        var capture = new ListAppender<ILoggingEvent>();
        Level original = logger.getLevel();
        capture.start();
        logger.addAppender(capture);
        logger.setLevel(Level.INFO);
        try {
            var error = new java.io.IOException("upstream status");
            log.report(failure(567, "BILIBILI_PLAYBACK_FAILED"), context(1), error);
            log.report(failure(403, "BILIBILI_PLAYBACK_FAILED"), context(2), error);
            log.report(failure(567, "BILIBILI_PLAYBACK_FAILED"), context(1), error);
            log.report(failure(null, "UNKNOWN"), context(1), error);
            log.report(failure(null, "UNKNOWN"), context(1), error);
            assertEquals(4, traces(capture));
            logger.setLevel(Level.DEBUG);
            log.report(failure(567, "BILIBILI_PLAYBACK_FAILED"), context(1), error);
            log.report(failure(567, "BILIBILI_PLAYBACK_FAILED"), context(1), error);
            assertEquals(5, traces(capture));
            log.flush(true);
            assertEquals(Level.WARN, capture.list.getLast().getLevel());
            assertTrue(capture.list.getLast().getFormattedMessage().contains("occurrences=2"));
            assertTrue(capture.list.getLast().getFormattedMessage().contains("correlationId=one"));
        } finally {
            logger.setLevel(original);
            logger.detachAppender(capture);
            capture.stop();
        }
    }

    private static long traces(ListAppender<ILoggingEvent> events) {
        return events.list.stream().filter(event -> event.getThrowableProxy() != null).count();
    }

    private static MusicFailureLog.Failure failure(Integer status, String category) {
        return new MusicFailureLog.Failure("BILIBILI", "BILIBILI_CDN", "BILIBILI_CDN", "CDN", category, status, true);
    }

    private static MusicFailureLog.Context context(long guild) {
        return new MusicFailureLog.Context("one", "one", guild, "video", 1, false, 2);
    }

    private static final class TestClock extends Clock {
        private long millis;
        @Override public Instant instant() { return Instant.ofEpochMilli(millis); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
    }
}
