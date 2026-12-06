package com.norule.musicbot.bootstrap;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class RuntimeBootstrapLoggingTest {
    @Test
    void debugToggleFiltersApplicationDiagnosticsAndPreservesWarningsAndThirdPartyLevels() {
        Logger app = (Logger) LoggerFactory.getLogger("com.norule.musicbot");
        Logger db = (Logger) LoggerFactory.getLogger("com.norule.musicbot.storage.sqlite.SqliteWriteCoordinator");
        Logger wire = (Logger) LoggerFactory.getLogger("okhttp3.internal.http2.Http2");
        Logger source = (Logger) LoggerFactory.getLogger("com.norule.musicbot.gateway.youtube.CompanionPlaybackClient");
        var wireLevel = wire.getEffectiveLevel();
        var originalLevel = app.getLevel();
        var logs = new ListAppender<ILoggingEvent>();
        logs.start();
        db.addAppender(logs);
        try {
            RuntimeBootstrap.applyDebugLogging(false);
            db.debug("DB_WRITE_METRICS");
            db.warn("DB_WRITE_QUEUE_PRESSURE");
            RuntimeBootstrap.applyDebugLogging(true);
            db.debug("DB_WRITE_METRICS");
            db.error("DB_WRITE_FAILED");
            assertEquals(wireLevel, wire.getEffectiveLevel());
            assertFalse(source.isDebugEnabled());
            RuntimeBootstrap.applyDebugLogging(false);
            db.debug("DB_WRITE_METRICS");
            assertEquals(List.of(Level.WARN, Level.DEBUG, Level.ERROR),
                    logs.list.stream().map(ILoggingEvent::getLevel).toList());
        } finally {
            db.detachAppender(logs);
            logs.stop();
            app.setLevel(originalLevel);
        }
    }
}
