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
    private volatile JvmResourceSample lastJvm;
    private volatile List<SqliteDatabase.Metrics> lastSqlite = List.of();
    private volatile Map<MusicPlaybackMetrics.Backend, MusicPlaybackMetrics.Health> lastHealth = Map.of();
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
        scheduler.scheduleWithFixedDelay(() -> safely(() -> sampleResources()),
                config.resourceIntervalSeconds(), config.resourceIntervalSeconds(), TimeUnit.SECONDS);
    }

    GatewayLifecycleListener listener() {
        return listener;
    }

    DiscordOperationalLogPublisher operationalLogs() {
        return operationalLogs;
    }

    void watch(JDA jda, MusicPlayerService player, MusicCommandListener commands) {
        operationalLogs.connected(jda);
        musicHistory.restore(player.playbackMetrics());
        scheduler.scheduleWithFixedDelay(() -> safely(() -> {
            player.collectPlaybackObservations(false);
            lastHealth = player.playbackMetrics().evaluateHealth(player.installedMusicBackends());
        }), 0, 1, TimeUnit.SECONDS);
        scheduler.scheduleWithFixedDelay(() -> safely(() -> {
            var metrics = player.playbackMetrics().snapshot(MusicPlaybackMetrics.Period.HOUR_1);
            LOGGER.info("event=MUSIC_METRICS_SAMPLE period=1h sources={} backends={} droppedEvents={}",
                    metrics.sources(), metrics.backends(), metrics.droppedEvents());
            LOGGER.info("event=DISCORD_METRICS_SAMPLE gateway={} music={} panels={}",
                    discord(jda, commands), player.musicResources(), commands.panelRuntimeMetrics());
        }), 60, 60, TimeUnit.SECONDS);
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
        lastJvm = jvm.sample();
        operationalLogs.publish(lastJvm);
        lastSqlite = SqliteDatabase.metrics();
        LOGGER.info("event=RUNTIME_METRICS_SAMPLE uptimeMs={} heapUsed={} heapMax={} nonHeapUsed={} "
                        + "processCpu={} liveThreads={} sqlite={}", ManagementFactory.getRuntimeMXBean().getUptime(),
                lastJvm.heapUsed(), lastJvm.heapMax(), lastJvm.nonHeapUsed(), lastJvm.processCpu(), lastJvm.liveThreads(), lastSqlite);
    }

    JvmResourceSample lastJvm() { return lastJvm; }
    JvmResourceMonitor.MusicThreads musicThreads() { return jvm.musicThreads(); }
    List<SqliteDatabase.Metrics> lastSqlite() { return lastSqlite; }
    Map<MusicPlaybackMetrics.Backend, MusicPlaybackMetrics.Health> lastHealth() { return lastHealth; }

    DiscordSnapshot discord(JDA jda, MusicCommandListener commands) {
        var rest = commands.rateLimitInterceptor();
        var gateway = monitor.snapshot();
        Double resumeRate = gateway.completedReconnects() == 0 ? null
                : (double) gateway.resumedReconnects() / gateway.completedReconnects();
        return new DiscordSnapshot(jda.getGatewayPing(), jda.getGuildCache().size(), gateway.status(), gateway.reconnects(),
                gateway.completedReconnects(), gateway.resumedReconnects(), resumeRate, rest.httpAttempts(),
                rest.rateLimitedAttempts(), DeferredInteractionResponse.ackLatency());
    }

    record DiscordSnapshot(long pingMs, long guilds, String status, long reconnects, long completedReconnects,
                           long resumedReconnects, Double resumeRate, long restAttempts, long http429,
                           LatencyHistogram.Sample ackLatency) { }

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
