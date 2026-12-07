package com.norule.musicbot.bootstrap;

import com.norule.musicbot.domain.music.MusicPlaybackMetrics.Counts;
import com.norule.musicbot.domain.music.MusicPlaybackMetrics.Counter;
import com.norule.musicbot.domain.music.MusicPlaybackMetrics.Period;
import com.norule.musicbot.domain.music.MusicPlayerService;
import com.norule.musicbot.i18n.I18nService;

import java.lang.management.ManagementFactory;
import java.util.Comparator;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;

/** Only invoked by RuntimeBootstrap's standard-input command dispatch. */
final class ConsoleMonitoringCommands {
    private ConsoleMonitoringCommands() { }

    static boolean handle(String command, GatewayMonitoringRuntime runtime, MusicPlayerService player,
                          I18nService i18n, String lang, Consumer<String> print) {
        String[] parts = command.split(" ");
        if ("health".equals(command)) {
            print.accept(i18n.t(lang, "monitoring.health"));
            var health = runtime.lastHealth();
            print.accept(runtime.healthStatus());
            if (health.isEmpty()) print.accept(i18n.t(lang, "monitoring.no_data"));
            health.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> {
                var value = entry.getValue();
                print.accept(entry.getKey() + " " + value.state() + " reason=" + value.reason()
                        + " changedAt=" + value.changedAt() + " stages=" + value.stages());
            });
            print.accept("bilibiliCircuitBreakers=" + player.bilibiliCircuitStates());
            return true;
        }
        if (parts.length < 2 || !"stats".equals(parts[0])) return false;
        if ("music".equals(parts[1]) && parts.length <= 3) {
            Period period;
            try {
                period = parts.length == 3 ? Period.parse(parts[2]) : Period.SINCE_START;
            } catch (IllegalArgumentException invalidPeriod) {
                print.accept(i18n.t(lang, "monitoring.music_usage"));
                return true;
            }
            print.accept(i18n.t(lang, "monitoring.music") + " " + period);
            var snapshot = player.playbackMetrics().snapshot(period);
            String noData = i18n.t(lang, "monitoring.no_data");
            if (snapshot.sources().isEmpty()) print.accept(noData);
            snapshot.sources().entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry ->
                    print.accept(entry.getKey() + " " + summarize(entry.getValue(), noData)));
            snapshot.backends().entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry ->
                    print.accept(entry.getKey() + " " + entry.getValue()));
            print.accept("droppedEvents=" + snapshot.droppedEvents() + " recentWindowTruncated=" + snapshot.recentWindowTruncated());
            return true;
        }
        return switch (command) {
            case "stats system" -> {
                print.accept(i18n.t(lang, "monitoring.system"));
                print.accept("uptimeMs=" + ManagementFactory.getRuntimeMXBean().getUptime());
                print.accept(runtime.jvmStatus());
                print.accept(runtime.musicStatus());
                print.accept(runtime.musicThreads().toString());
                yield true;
            }
            case "stats discord" -> {
                print.accept(i18n.t(lang, "monitoring.discord"));
                runtime.discordStatus().forEach(print);
                yield true;
            }
            case "stats sqlite" -> {
                print.accept(i18n.t(lang, "monitoring.sqlite"));
                print.accept(runtime.sqliteStatus());
                yield true;
            }
            default -> false;
        };
    }

    private static String summarize(Counts counts, String noData) {
        long decided = counts.count(Counter.PLAYED) + counts.count(Counter.FAILED);
        long metadata = counts.count(Counter.METADATA_READY) + counts.count(Counter.METADATA_FAILED);
        long streams = counts.count(Counter.STREAM_READY) + counts.count(Counter.STREAM_FAILED);
        var topErrors = counts.errors().entrySet().stream()
                .sorted(Map.Entry.<String, Long>comparingByValue(Comparator.reverseOrder()).thenComparing(Map.Entry.comparingByKey()))
                .limit(5).toList();
        return "counts=" + counts.counters() + " playback=" + percentage(counts.finalRate(), noData)
                + " startupDecisions=" + decided
                + " firstPlayback=" + percentage(rate(counts.count(Counter.FIRST_PLAYED), decided), noData)
                + " metadata=" + percentage(rate(counts.count(Counter.METADATA_READY), metadata), noData)
                + " stream=" + percentage(rate(counts.count(Counter.STREAM_READY), streams), noData)
                + " fallback=" + percentage(counts.rate(Counter.FALLBACK_PLAYED, Counter.FALLBACK), noData)
                + " retry=" + percentage(counts.rate(Counter.RETRY_PLAYED, Counter.RETRY), noData)
                + " averageStartupMs=" + counts.averageStartupMs() + " p95StartupMs=" + counts.p95StartupMs()
                + " p50StartupMs=" + counts.p50StartupMs() + " p99StartupMs=" + counts.p99StartupMs()
                + " startupSamples=" + counts.startupSamples() + " smallSample=" + counts.smallSample()
                + " percentileMethod=" + counts.percentileMethod()
                + " errors=" + topErrors + " affectedGuildsAtLeast=" + counts.affectedGuildsLowerBound();
    }

    private static Double rate(long successful, long total) { return total == 0 ? null : (double) successful / total; }

    private static String percentage(Double ratio, String noData) {
        return ratio == null ? noData : String.format(Locale.ROOT, "%.1f%%", ratio * 100);
    }
}
