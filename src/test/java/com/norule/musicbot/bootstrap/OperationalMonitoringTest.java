package com.norule.musicbot.bootstrap;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.LoggingEvent;
import ch.qos.logback.core.util.FileSize;
import com.norule.musicbot.domain.music.MusicPlaybackMetrics;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class OperationalMonitoringTest {
    @TempDir Path temp;

    @Test
    void redactsFieldsAndSignedUrlsAcrossCausesAndSuppressedErrors() {
        String unsafe = "sp_dc=spotify-cookie PO Token=pot-value client_secret=client-value "
                + "password=db-value https://audio.example.com/file?signature=cdn-value";
        var cause = new java.io.IOException("Authorization: Bearer header-value");
        var parent = new IllegalArgumentException(unsafe, cause);
        parent.addSuppressed(new IllegalStateException("Cookie: raw-cookie; sp_dc=other"));
        var event = new LoggingEvent(getClass().getName(),
                (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(getClass()), Level.WARN, unsafe, parent, null);
        var stackConverter = new RedactedLogMessage.ThrowableChain();
        stackConverter.start();
        String output = new RedactedLogMessage().convert(event) + stackConverter.convert(event);
        for (String secret : new String[] {"spotify-cookie", "pot-value", "client-value", "db-value", "cdn-value", "header-value", "raw-cookie"}) {
            assertFalse(output.contains(secret), secret);
        }
        assertTrue(output.contains("Caused by: java.io.IOException"));
        assertTrue(output.contains("Suppressed: java.lang.IllegalStateException"));
        assertTrue(output.contains("at com.norule.musicbot.bootstrap.OperationalMonitoringTest"));
    }

    @Test
    void allConsoleStringsExistInEachBundledLocale() throws Exception {
        var expected = java.util.Set.of("health", "no_data", "music", "system", "discord", "sqlite", "music_usage");
        for (String locale : java.util.List.of("en", "zh-TW", "zh-CN")) {
            try (var resource = getClass().getResourceAsStream("/defaults/lang/" + locale + ".yml")) {
                assertNotNull(resource);
                java.util.Map<?, ?> bundle = new org.yaml.snakeyaml.Yaml().load(resource);
                var monitoring = assertInstanceOf(java.util.Map.class, bundle.get("monitoring"));
                assertEquals(expected, monitoring.keySet(), locale);
                for (String key : expected) assertFalse(assertInstanceOf(String.class, monitoring.get(key)).isBlank());
            }
        }
    }

    @Test
    void hourlyHistorySurvivesRestartAndTruncatedFileIsIgnored() throws Exception {
        var metrics = new MusicPlaybackMetrics();
        var request = metrics.begin(MusicPlaybackMetrics.Source.YOUTUBE, 1, null);
        request.attach();
        request.audioFrame(MusicPlaybackMetrics.Backend.YOUTUBE_SOURCE);
        metrics.collect();
        Path history = temp.resolve("monitoring/music-metrics.bin");
        var store = new MusicMetricsHistoryStore(history);
        store.save(metrics);
        var restart = new MusicPlaybackMetrics();
        store.restore(restart);
        assertEquals(1, restart.snapshot(MusicPlaybackMetrics.Period.DAYS_30).sources().get(MusicPlaybackMetrics.Source.YOUTUBE)
                .count(MusicPlaybackMetrics.Counter.PLAYED));
        assertEquals(0, restart.snapshot(MusicPlaybackMetrics.Period.SINCE_START).sources().get(MusicPlaybackMetrics.Source.YOUTUBE)
                .count(MusicPlaybackMetrics.Counter.PLAYED));
        Files.write(history, new byte[] { 1, 2 });
        var corrupt = new MusicPlaybackMetrics();
        store.restore(corrupt);
        assertTrue(corrupt.snapshot(MusicPlaybackMetrics.Period.DAYS_30).sources().isEmpty());
    }

    @Test
    void rollingFileCompressesArchivesAndKeepsUnrelatedFiles() throws Exception {
        Path archives = Files.createDirectory(temp.resolve("archive"));
        Path unrelated = Files.writeString(archives.resolve("database.sqlite"), "keep");
        var past = java.time.LocalDate.now(java.time.ZoneOffset.UTC).minusDays(4);
        Files.writeString(archives.resolve("norule." + past + ".0.log.gz"), "expired");
        try (var log = new RollingConsoleLog(temp, 1, FileSize.valueOf("16MB"), FileSize.valueOf("1KB"))) {
            for (int i = 0; i < 64; i++) log.write("line-" + i + " " + "x".repeat(1_024));
        }
        assertEquals("keep", Files.readString(unrelated));
        assertTrue(Files.readString(temp.resolve("norule.log")).contains("line-63"));
        try (var files = Files.list(archives)) {
            assertTrue(files.anyMatch(path -> !path.getFileName().toString().contains(past.toString())
                    && path.getFileName().toString().endsWith(".log.gz")));
        }
        assertFalse(Files.exists(archives.resolve("norule." + past + ".0.log.gz")));
    }
}
