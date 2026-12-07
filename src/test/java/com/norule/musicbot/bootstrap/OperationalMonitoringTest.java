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
    void stdinContinuesAfterAStatisticsFailureAndStopsAtStop() throws Exception {
        String input = " \n\tstats   system\n" + "stats music\n".repeat(100)
                + " unknown \nstats\nhelp\nhealth\nstats discord\nstats sqlite\nreload\nstop\nignored";
        var dispatched = new java.util.ArrayList<String>();
        try (var reader = new java.io.BufferedReader(new java.io.StringReader(input))) {
            RuntimeBootstrap.readConsoleCommands(reader, command -> {
                dispatched.add(command);
                if ("stats system".equals(command)) throw new IllegalStateException("collector fixture failed");
            });
        }
        assertEquals(100, java.util.Collections.frequency(dispatched, "stats music"));
        assertEquals(java.util.List.of("unknown", "stats", "help", "health", "stats discord", "stats sqlite", "reload", "stop"),
                dispatched.subList(101, dispatched.size()));
    }

    @Test
    void stdinLoopHonorsInterruptionAndLetsJvmErrorsPropagate() throws Exception {
        try (var reader = new java.io.BufferedReader(new java.io.StringReader("help\nstop\n"))) {
            RuntimeBootstrap.readConsoleCommands(reader, command -> {
                assertEquals("help", command);
                Thread.currentThread().interrupt();
            });
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        try (var reader = new java.io.BufferedReader(new java.io.StringReader("help\nstop\n"))) {
            assertThrows(AssertionError.class, () -> RuntimeBootstrap.readConsoleCommands(reader, command -> {
                throw new AssertionError(command);
            }));
        }
    }

    @Test
    void collectorsKeepIndependentLastGoodValuesAndRecover() {
        var first = new MonitoringCollector<Integer>("first", 0);
        var second = new MonitoringCollector<Integer>("second", 60);
        assertTrue(first.describe().contains("status=INITIALIZING"));
        first.collect(() -> 9, value -> false);
        first.collect(() -> { throw new IllegalStateException("fixture"); }, value -> false);
        second.collect(() -> 4, value -> false);
        assertTrue(first.describe().contains("status=FAILED stale=true"));
        assertEquals(9, first.value());
        assertNull(first.currentValue());
        assertEquals(4, second.currentValue());
        first.collect(() -> 0, value -> value == 0);
        assertTrue(first.describe().contains("status=NO_DATA"));
        assertTrue(first.describe().contains("failures=1"));
    }

    @Test
    void utf8ConsolePathPreservesChineseSpacing() throws Exception {
        var output = new java.io.ByteArrayOutputStream();
        try (var console = new java.io.PrintStream(
                new RuntimeBootstrap.TeeOutputStream(output, java.nio.charset.StandardCharsets.UTF_8),
                true, java.nio.charset.StandardCharsets.UTF_8)) {
            console.println(RedactedLogMessage.redact("系統資源｜無資料｜Bot 已啟動並上線。"));
        }
        assertTrue(output.toString(java.nio.charset.StandardCharsets.UTF_8).contains("系統資源｜無資料｜Bot 已啟動並上線。"));
    }

    @Test
    void cgroupV2ReadsProcessScopedUsageAndInheritedLimit() throws Exception {
        Path proc = Files.createDirectory(temp.resolve("proc"));
        Path group = Files.createDirectory(temp.resolve("cgroup"));
        Path child = Files.createDirectory(group.resolve("bot"));
        Files.writeString(proc.resolve("status"), "VmRSS:\t 2048 kB\n");
        Files.writeString(proc.resolve("cgroup"), "0::" + child + "\n");
        Files.writeString(proc.resolve("mountinfo"), "15 1 0:1 " + group + " " + group + " rw - cgroup2 cgroup rw\n");
        Files.writeString(child.resolve("memory.current"), "768000\n");
        Files.writeString(child.resolve("memory.max"), "max\n");
        Files.writeString(group.resolve("memory.max"), "1048576\n");
        Files.writeString(child.resolve("cpu.stat"), "usage_usec 10\n");
        var collector = new LinuxResourceMonitor(proc);
        var sample = collector.sample();
        assertEquals(2_097_152L, sample.processRssBytes());
        assertEquals(768_000L, sample.containerMemoryUsageBytes());
        assertEquals(1_048_576L, sample.containerMemoryLimitBytes());
        assertNull(sample.containerCpuCores());
        Files.writeString(child.resolve("cpu.stat"), "usage_usec 20\n");
        assertTrue(collector.sample().containerCpuCores() > 0);
        assertNull(new LinuxResourceMonitor(temp.resolve("missing")).sample().processRssBytes());
    }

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
