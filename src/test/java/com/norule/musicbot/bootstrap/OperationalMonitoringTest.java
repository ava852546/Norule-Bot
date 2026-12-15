package com.norule.musicbot.bootstrap;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.LoggingEvent;
import com.norule.musicbot.domain.music.MusicPlaybackMetrics;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class OperationalMonitoringTest {
    @TempDir Path temp;

    @Test
    void allConsoleReportsReadMemoryWithDebugOffAndPlaybackCountsSurviveSwitches() {
        var context = (ch.qos.logback.classic.LoggerContext) org.slf4j.LoggerFactory.getILoggerFactory();
        var bot = context.getLogger("com.norule.musicbot");
        var original = bot.getLevel();
        var config = com.norule.musicbot.config.domain.MusicConfig.defaultValues();
        var policy = new com.norule.musicbot.domain.music.CipherPolicy(false);
        var tracks = com.norule.musicbot.domain.music.YouTubePlaybackTrackFactory.youtubeSource();
        var player = new com.norule.musicbot.domain.music.MusicPlayerService(temp, id -> 10, id -> 30, id -> 20,
                config, temp.resolve("console.db"), policy,
                auth -> com.norule.musicbot.gateway.youtube.YouTubePlaybackRuntimeFactory.createSource(
                        config.getCipher(), policy, auth, tracks));
        var i18n = com.norule.musicbot.i18n.I18nService.load(temp.resolve("lang"), "en");
        try (var runtime = new GatewayMonitoringRuntime(
                new com.norule.musicbot.config.domain.GatewayMonitoringConfig(1, 300, 300, false, 1800, 1800, 3, 60),
                temp, com.norule.musicbot.config.domain.OperationalLoggingConfig.disabled())) {
            RuntimeBootstrap.applyDebug(context, false);
            for (int i = 0; i < 3; i++) {
                var request = player.playbackMetrics().begin(MusicPlaybackMetrics.Source.YOUTUBE, 1, null);
                request.attach();
                request.audioFrame(MusicPlaybackMetrics.Backend.YOUTUBE_SOURCE);
            }
            player.collectPlaybackObservations(false);
            RuntimeBootstrap.applyDebug(context, true);
            RuntimeBootstrap.applyDebug(context, false);
            for (var command : java.util.List.of("health", "stats music", "stats system", "stats discord", "stats sqlite")) {
                var output = new java.util.ArrayList<String>();
                assertTrue(ConsoleMonitoringCommands.handle(command, runtime, player, i18n, "en", output::add));
                assertTrue(output.size() > 1);
                if (command.equals("stats music")) assertTrue(output.toString().contains("PLAYED=3"));
            }
        } finally {
            bot.setLevel(original);
            player.shutdown();
        }
    }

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

}
