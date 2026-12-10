package com.norule.musicbot.bootstrap;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.joran.JoranConfigurator;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.util.LogbackMDCAdapter;
import ch.qos.logback.core.ConsoleAppender;
import ch.qos.logback.core.read.ListAppender;
import com.norule.musicbot.config.domain.GatewayMonitoringConfig;
import com.norule.musicbot.config.domain.OperationalLoggingConfig;
import com.norule.musicbot.domain.monitoring.JvmResourceSample;
import com.norule.musicbot.domain.music.MusicPlaybackMetrics;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RuntimeBootstrapLoggingTest {
    @Test
    void scheduledResourcesReachTheSessionFileAtDefaultConsoleLevel(@TempDir Path directory) throws Exception {
        var context = (LoggerContext) LoggerFactory.getILoggerFactory();
        var config = new GatewayMonitoringConfig(1, 300, 300, false, 1800, 1800, 3, 60);
        try (var session = new SessionFileLog(context, directory, LocalDateTime.now());
             var runtime = new GatewayMonitoringRuntime(config, directory, OperationalLoggingConfig.disabled())) {
            var first = awaitNewSample(runtime, null);
            awaitNewSample(runtime, first);
            assertFalse(runtime.sqliteStatus().contains("sampledAt=null"));
            var snapshot = Files.readAllLines(session.path()).stream()
                    .filter(line -> line.contains("event=RUNTIME_METRICS_SAMPLE")).findFirst().orElseThrow();
            assertTrue(snapshot.contains("DEBUG"));
            assertTrue(snapshot.contains("collector=sqlite"));
            assertTrue(snapshot.contains("threadStates="));
        }
    }

    @Test
    void backendHealthOnlyLogsChangedOperationalStatesAtInfoAndAbove() {
        var logger = (Logger) LoggerFactory.getLogger(GatewayMonitoringRuntime.class);
        var originalLevel = logger.getLevel();
        var logs = new ListAppender<ILoggingEvent>();
        logs.start();
        logger.addAppender(logs);
        logger.setLevel(Level.INFO);
        var backend = MusicPlaybackMetrics.Backend.COMPANION;
        var healthy = Map.of(backend, health(MusicPlaybackMetrics.State.HEALTHY, "RECENT_PLAYBACK"));
        var degraded = Map.of(backend, health(MusicPlaybackMetrics.State.DEGRADED, "HTTP_ERROR"));
        var stillDegraded = Map.of(backend, health(MusicPlaybackMetrics.State.DEGRADED, "STREAM_ERROR"));
        var unavailable = Map.of(backend, health(MusicPlaybackMetrics.State.UNAVAILABLE, "STREAM_ERROR"));
        try {
            GatewayMonitoringRuntime.logBackendHealthChanges(Map.of(), healthy);
            GatewayMonitoringRuntime.logBackendHealthChanges(healthy, degraded);
            GatewayMonitoringRuntime.logBackendHealthChanges(degraded, stillDegraded);
            GatewayMonitoringRuntime.logBackendHealthChanges(stillDegraded, unavailable);
            GatewayMonitoringRuntime.logBackendHealthChanges(unavailable, healthy);
            assertEquals(List.of(Level.WARN, Level.ERROR, Level.INFO),
                    logs.list.stream().map(ILoggingEvent::getLevel).toList());
            assertTrue(logs.list.stream().noneMatch(event -> event.getFormattedMessage().contains("stages=")));
        } finally {
            logger.setLevel(originalLevel);
            logger.detachAppender(logs);
            logs.stop();
        }
    }

    private static MusicPlaybackMetrics.Health health(MusicPlaybackMetrics.State state, String reason) {
        return new MusicPlaybackMetrics.Health(state, reason, Instant.EPOCH, Map.of());
    }

    private static JvmResourceSample awaitNewSample(GatewayMonitoringRuntime runtime, JvmResourceSample previous)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            var sample = runtime.currentJvmSample();
            if (sample != null && sample != previous) return sample;
            TimeUnit.MILLISECONDS.sleep(20);
        }
        throw new AssertionError("JVM sample did not update: " + runtime.jvmStatus());
    }

    @Test
    void infoConsoleKeepsFullDiagnosticsAndExceptionsInFile(@TempDir Path directory) throws Exception {
        var context = loggingContext();
        try {
            var sink = (ConsoleAppender<?>) context.getLogger(Logger.ROOT_LOGGER_NAME).getAppender("STDOUT");
            var console = new ByteArrayOutputStream();
            sink.setOutputStream(console);
            var logger = context.getLogger(GatewayMonitoringRuntime.class);
            try (var session = new SessionFileLog(context, directory, LocalDateTime.now())) {
                var diagnostics = List.of("RUNTIME_METRICS_SAMPLE", "MUSIC_METRICS_SAMPLE", "DISCORD_METRICS_SAMPLE",
                        "MUSIC_BACKEND_HEALTH_SAMPLE", "DB_WRITE_METRICS");
                diagnostics.forEach(event -> logger.debug("event={}", event));
                logger.info("系統資源｜Bot 已啟動並上線。");
                logger.warn("event=MONITORING_COLLECTOR_FAILED");
                var failure = new IllegalStateException("password=must-redact");
                failure.setStackTrace(java.util.stream.IntStream.rangeClosed(1, 6)
                        .mapToObj(frame -> new StackTraceElement("example.Startup", "frame" + frame, "Startup.java", frame))
                        .toArray(StackTraceElement[]::new));
                logger.error("event=STARTUP_FAILURE_TEST", failure);

                var stdout = console.toString(StandardCharsets.UTF_8);
                var file = Files.readString(session.path());
                for (String event : diagnostics) {
                    assertEquals(1, file.lines().filter(line -> line.contains("DEBUG") && line.endsWith(event)).count());
                    assertFalse(stdout.contains(event));
                }
                assertTrue(stdout.contains("INFO 系統資源｜Bot 已啟動並上線。"));
                assertTrue(stdout.contains("WARN event=MONITORING_COLLECTOR_FAILED"));
                assertTrue(stdout.contains("ERROR event=STARTUP_FAILURE_TEST"));
                assertFalse(stdout.contains("frame6"));
                assertTrue(file.contains("frame6"));
                assertFalse(file.contains("must-redact"));
                assertFalse(stdout.contains("must-redact"));
            }
            assertEquals(Level.OFF, context.getLogger("org.apache.http.wire").getEffectiveLevel());
        } finally {
            context.stop();
        }
    }

    @Test
    void threeStartsInSameSecondKeepExistingFilesAndWriteDistinctSessions(@TempDir Path directory) throws Exception {
        var legacy = Files.writeString(directory.resolve("norule.log"), "legacy");
        var historical = Files.writeString(directory.resolve("console-2026-12-08_12-00-00.log"), "historical");
        var archive = Files.writeString(Files.createDirectory(directory.resolve("archive"))
                .resolve("norule.2026-12-01.0.log.gz"), "archive fixture");
        var startedAt = LocalDateTime.of(2026, 12, 8, 12, 0, 0);
        var context = loggingContext();
        try {
            var logger = context.getLogger(RuntimeBootstrap.class);
            for (int start = 1; start <= 3; start++) {
                try (var session = new SessionFileLog(context, directory, startedAt)) {
                    assertEquals("console-2026-12-08_12-00-0" + start + ".log", session.path().getFileName().toString());
                    logger.debug("session-start={}", start);
                    assertEquals(1, Files.readString(session.path()).lines().count());
                    assertTrue(Files.readString(session.path()).contains("session-start=" + start));
                }
            }
            assertEquals("legacy", Files.readString(legacy));
            assertEquals("historical", Files.readString(historical));
            assertEquals("archive fixture", Files.readString(archive));
        } finally {
            context.stop();
        }
    }

    private static LoggerContext loggingContext() throws Exception {
        var context = new LoggerContext();
        context.setMDCAdapter(new LogbackMDCAdapter());
        context.start();
        var config = new JoranConfigurator();
        config.setContext(context);
        config.doConfigure(RuntimeBootstrapLoggingTest.class.getResource("/logback.xml"));
        return context;
    }
}
