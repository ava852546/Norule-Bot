package com.norule.musicbot.bootstrap;

import com.norule.musicbot.config.domain.GatewayMonitoringConfig;
import com.norule.musicbot.config.domain.OperationalLoggingConfig;
import com.norule.musicbot.discord.bot.gateway.listener.GatewayLifecycleListener;
import com.norule.musicbot.discord.bot.gateway.listener.MusicCommandListener;
import com.norule.musicbot.discord.bot.gateway.DeferredInteractionResponse;
import com.norule.musicbot.discord.bot.infra.DiscordOperationalLogPublisher;
import com.norule.musicbot.domain.monitoring.JvmResourceSample;
import com.norule.musicbot.domain.monitoring.LatencyHistogram;
import com.norule.musicbot.domain.music.MusicPlaybackMetrics;
import com.norule.musicbot.domain.music.MusicPlayerService;
import com.norule.musicbot.service.monitoring.GatewayMonitorService;
import com.norule.musicbot.storage.sqlite.SqliteDatabase;
import net.dv8tion.jda.api.JDA;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.event.Level;

import java.io.IOException;
import java.nio.file.Path;
import java.lang.management.ManagementFactory;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Owns monitoring resources and the bridge to process shutdown. */
final class GatewayMonitoringRuntime implements AutoCloseable {
    static final int RECOVERY_EXIT_CODE = 75;
    private static final Logger LOGGER = LoggerFactory.getLogger(GatewayMonitoringRuntime.class);
    private final GatewayMonitorService monitor;
    private final GatewayLifecycleListener listener;
    private final GatewayRecoveryBudget recoveryBudget;
    private final int cooldownSeconds;
    private final DiscordOperationalLogPublisher operationalLogs;
    private final MusicMetricsHistoryStore musicHistory;
    private final JvmResourceMonitor jvm = new JvmResourceMonitor();
    private final MonitoringCollector<JvmResourceSample> jvmSamples;
    private final MonitoringCollector<List<SqliteDatabase.Metrics>> sqliteSamples;
    private final MonitoringCollector<MusicPlayerService.Resources> music = new MonitoringCollector<>("music.players", 120);
    private final MonitoringCollector<GatewaySnapshot> gateway = new MonitoringCollector<>("discord.gateway", 120);
    private final MonitoringCollector<RestSnapshot> rest = new MonitoringCollector<>("discord.rest", 120);
    private final MonitoringCollector<String> panels = new MonitoringCollector<>("discord.panels", 120);
    private final MonitoringCollector<String> leveling = new MonitoringCollector<>("discord.leveling", 120);
    private final MonitoringCollector<Map<MusicPlaybackMetrics.Backend, MusicPlaybackMetrics.Health>> health =
            new MonitoringCollector<>("music.backends", 10);
    private final MonitoringCollector<MusicPlaybackMetrics.Snapshot> musicMetrics = new MonitoringCollector<>("music.sources", 120);
    private final MonitoringCollector<Boolean> playbackEvents = new MonitoringCollector<>("music.events", 10);
    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(2, task -> {
        Thread thread = new Thread(task, "NoRuleMonitoring");
        // Keep terminal JDA shutdown observable until cleanup or controlled recovery completes.
        thread.setDaemon(false);
        return thread;
    });

    GatewayMonitoringRuntime(GatewayMonitoringConfig config, Path baseDir,
            OperationalLoggingConfig logging) {
        operationalLogs = new DiscordOperationalLogPublisher(logging, baseDir);
        musicHistory = new MusicMetricsHistoryStore(baseDir.resolve("data/monitoring/music-metrics.bin"));
        monitor = new GatewayMonitorService(config);
        listener = new GatewayLifecycleListener(monitor);
        recoveryBudget = new GatewayRecoveryBudget(baseDir.resolve("data/monitoring/gateway-recovery.count"),
                config.maxRecoveryRestarts());
        cooldownSeconds = config.restartCooldownSeconds();
        long staleAfter = 2L * config.resourceIntervalSeconds();
        jvmSamples = new MonitoringCollector<>("jvm", staleAfter);
        sqliteSamples = new MonitoringCollector<>("sqlite", staleAfter);
        scheduler.scheduleWithFixedDelay(() -> safely(() -> sampleResources()),
                0, config.resourceIntervalSeconds(), TimeUnit.SECONDS);
    }

    GatewayLifecycleListener listener() {
        return listener;
    }

    DiscordOperationalLogPublisher operationalLogs() {
        return operationalLogs;
    }

    void watch(JDA jda, MusicPlayerService player, MusicCommandListener commands,
               com.norule.musicbot.discord.bot.service.leveling.DiscordLevelingEvents levelingEvents) {
        operationalLogs.connected(jda);
        musicHistory.restore(player.playbackMetrics());
        scheduler.scheduleWithFixedDelay(() -> safely(() -> {
            playbackEvents.collect(() -> {
                player.collectPlaybackObservations(false);
                return true;
            }, ignored -> false);
            var previousHealth = lastHealth();
            health.collect(() -> player.playbackMetrics().evaluateHealth(player.installedMusicBackends()), Map::isEmpty);
            logBackendHealthChanges(previousHealth, lastHealth());
        }), 0, 1, TimeUnit.SECONDS);
        scheduler.scheduleWithFixedDelay(() -> safely(() -> {
            musicMetrics.collect(() -> player.playbackMetrics().snapshot(MusicPlaybackMetrics.Period.HOUR_1),
                    value -> value.sources().isEmpty() && value.backends().isEmpty());
            music.collect(player::musicResources, value -> value.players() == 0, value -> {
                var failure = value.firstFailure();
                return failure == null ? null : new MonitoringCollector.PartialFailure(value.failedGuilds(),
                        Long.toString(failure.guildId()), failure.cause());
            });
            gateway.collect(() -> gatewaySnapshot(jda), ignored -> false);
            rest.collect(() -> restSnapshot(commands), ignored -> false);
            panels.collect(() -> commands.panelRuntimeMetrics().toString(), ignored -> false);
            leveling.collect(() -> levelingEvents == null ? "disabled" : levelingEvents.deliveryMetrics(),
                    ignored -> levelingEvents == null);
            LOGGER.atDebug().addArgument(musicMetrics::describe).log("event=MUSIC_METRICS_SAMPLE period=1h {}");
            LOGGER.atDebug().addArgument(health::describe).log("event=MUSIC_BACKEND_HEALTH_SAMPLE {}");
            LOGGER.atDebug().addArgument(gateway::describe).addArgument(rest::describe)
                    .addArgument(music::describe).addArgument(panels::describe)
                    .log("event=DISCORD_METRICS_SAMPLE gateway={} rest={} music={} panels={}");
        }), 0, 60, TimeUnit.SECONDS);
        scheduler.scheduleWithFixedDelay(() -> safely(() -> saveMusicHistory(player)), 5, 5, TimeUnit.MINUTES);
        scheduler.scheduleWithFixedDelay(() -> safely(() -> {
            if (monitor.checkOffline(jda.getStatus().name(), jda.getMaxReconnectDelay())) {
                LOGGER.warn("[Gateway] event=RECOVERY_COOLDOWN seconds={}", cooldownSeconds);
                scheduler.schedule(() -> safely(() -> recover(jda)), cooldownSeconds, TimeUnit.SECONDS);
            }
        }), 10, 10, TimeUnit.SECONDS);
    }

    void saveMusicHistory(MusicPlayerService player) { musicHistory.save(player.playbackMetrics()); }

    private void sampleResources() {
        jvmSamples.collect(jvm::sample, ignored -> false);
        sqliteSamples.collect(SqliteDatabase::metrics, List::isEmpty);
        LOGGER.atDebug().addArgument(() -> ManagementFactory.getRuntimeMXBean().getUptime())
                .addArgument(jvmSamples::describe).addArgument(sqliteSamples::describe)
                .log("event=RUNTIME_METRICS_SAMPLE uptimeMs={} {} {}");
        var sample = jvmSamples.currentValue();
        if (sample != null) operationalLogs.publish(sample);
    }

    String jvmStatus() { return jvmSamples.describe(); }
    JvmResourceSample currentJvmSample() { return jvmSamples.currentValue(); }
    String musicStatus() { return music.describe(); }
    String sqliteStatus() { return sqliteSamples.describe(); }
    String healthStatus() { return health.describe(); }
    List<String> discordStatus() { return List.of(gateway.describe(), rest.describe(), panels.describe(), leveling.describe()); }
    JvmResourceMonitor.MusicThreads musicThreads() { return jvm.musicThreads(); }
    Map<MusicPlaybackMetrics.Backend, MusicPlaybackMetrics.Health> lastHealth() {
        var value = health.value();
        return value == null ? Map.of() : value;
    }

    static void logBackendHealthChanges(Map<MusicPlaybackMetrics.Backend, MusicPlaybackMetrics.Health> previous,
                                        Map<MusicPlaybackMetrics.Backend, MusicPlaybackMetrics.Health> current) {
        current.forEach((backend, health) -> {
            var prior = previous.get(backend);
            var previousState = prior == null ? null : prior.state();
            if (health.state() == previousState) return;
            Level level = switch (health.state()) {
                case UNAVAILABLE -> Level.ERROR;
                case DEGRADED -> Level.WARN;
                case HEALTHY -> previousState == MusicPlaybackMetrics.State.DEGRADED
                        || previousState == MusicPlaybackMetrics.State.UNAVAILABLE ? Level.INFO : Level.DEBUG;
                case UNKNOWN, DISABLED -> Level.DEBUG;
            };
            LOGGER.atLevel(level).log("event=MUSIC_BACKEND_HEALTH_CHANGED backend={} previous={} state={} reason={}",
                    backend, previousState, health.state(), health.reason());
        });
    }

    private GatewaySnapshot gatewaySnapshot(JDA jda) {
        var gateway = monitor.snapshot();
        Double resumeRate = gateway.completedReconnects() == 0 ? null
                : (double) gateway.resumedReconnects() / gateway.completedReconnects();
        return new GatewaySnapshot(jda.getGatewayPing(), jda.getGuildCache().size(), gateway.status(), gateway.reconnects(),
                gateway.completedReconnects(), gateway.resumedReconnects(), resumeRate);
    }

    private RestSnapshot restSnapshot(MusicCommandListener commands) {
        var interceptor = commands.rateLimitInterceptor();
        return new RestSnapshot(interceptor.httpAttempts(), interceptor.rateLimitedAttempts(),
                DeferredInteractionResponse.ackLatency(),
                com.norule.musicbot.discord.bot.gateway.command.music.PlaylistCommandHandler.autocompleteAckLatency());
    }

    record GatewaySnapshot(long pingMs, long guilds, String status, long reconnects, long completedReconnects,
                           long resumedReconnects, Double resumeRate) { }
    record RestSnapshot(long restAttempts, long http429, LatencyHistogram.Sample ackLatency,
                        LatencyHistogram.Sample autocompleteAckLatency) { }

    private void recover(JDA jda) {
        if (!monitor.confirmRecovery(jda.getStatus().name(), jda.getMaxReconnectDelay())) {
            return;
        }
        try {
            if (!recoveryBudget.reserve()) {
                monitor.blockRecovery("PERSISTENT_RESTART_BUDGET_EXHAUSTED");
                return;
            }
        } catch (IOException failure) {
            LOGGER.error("[Gateway] Cannot persist recovery budget; automatic restart blocked", failure);
            monitor.blockRecovery("RESTART_BUDGET_STORAGE_FAILED");
            return;
        }
        // The existing cleanup hook runs; only the external process manager starts the next JVM.
        // A separate thread avoids shutdownNow() interrupting its own shutdown hook wait.
        new Thread(() -> {
            if (monitor.confirmRecovery(jda.getStatus().name(), jda.getMaxReconnectDelay())) {
                System.exit(RECOVERY_EXIT_CODE);
            }
        }, "NoRuleGatewayRecovery").start();
    }

    private static void safely(Runnable action) {
        try {
            action.run();
        } catch (RuntimeException failure) {
            LOGGER.error("[Monitoring] Scheduled check failed; subsequent checks remain enabled", failure);
        }
    }

    @Override
    public void close() {
        monitor.stop();
        scheduler.shutdownNow();
        jvm.close();
        operationalLogs.close();
    }
}
