package com.norule.musicbot.discord.bot.service.leveling;

import com.norule.musicbot.domain.leveling.LevelRepository.Job;
import com.norule.musicbot.domain.leveling.LevelRepository.JobKind;
import com.norule.musicbot.domain.leveling.LevelRepository.NoticeReason;
import com.norule.musicbot.domain.leveling.LevelRepository.NoticeStatus;
import com.norule.musicbot.domain.leveling.LevelRepository.RewardWait;
import com.norule.musicbot.domain.leveling.LevelRepository.SettingsVersion;
import com.norule.musicbot.domain.leveling.LevelSettings;
import com.norule.musicbot.domain.monitoring.LatencyHistogram;
import com.norule.musicbot.i18n.I18nService;
import com.norule.musicbot.service.leveling.LevelingService;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.channel.middleman.GuildMessageChannel;
import net.dv8tion.jda.api.utils.MarkdownSanitizer;
import net.dv8tion.jda.api.utils.messages.MessageCreateData;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Instant;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.LongFunction;
import java.util.function.Supplier;
import java.util.stream.Collectors;

final class DiscordLevelingDelivery implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(DiscordLevelingDelivery.class);
    private static final int MAX_ATTEMPTS = 5;
    private static final int DELIVERY_WORKERS = 3;
    private static final int HEALTH_BATCH = 4;
    private static final int MAX_HEALTH_EVENTS = 2_048;
    private static final int MAX_UNCOMMITTED_NOTICES = 256;
    private final LevelingService leveling;
    private final Clock clock;
    private final Supplier<JDA> connected;
    private final Supplier<I18nService> i18n;
    private final LongFunction<String> language;
    private final BiConsumer<Guild, Long> verifyChannelExists;
    private final ScheduledExecutorService scheduler;
    private final DiscordLevelRewards rewards;
    private final ThreadPoolExecutor roleWorkers = workers("leveling-rewards-", DELIVERY_WORKERS);
    private final ThreadPoolExecutor noticeWorkers = workers("leveling-notices-", DELIVERY_WORKERS);
    private final ThreadPoolExecutor healthWorker = workers("leveling-reward-health-", 1);
    private final Set<Long> roleGuilds = ConcurrentHashMap.newKeySet();
    private final Set<Long> noticeGuilds = ConcurrentHashMap.newKeySet();
    private final Set<Long> healthGuilds = ConcurrentHashMap.newKeySet();
    private final Map<Job, NoticeReceipt> sentNotices = new ConcurrentHashMap<>();
    private final LinkedHashMap<HealthEvent, Integer> healthEvents = new LinkedHashMap<>();
    private final AtomicLong connectionEpoch = new AtomicLong();
    private long sweepEpoch = -1;
    private long sweepCursor;
    private Instant nextSweep = Instant.MIN;
    private Instant nextMetrics = Instant.MIN;
    private final LatencyHistogram queueWait = new LatencyHistogram();
    private final LatencyHistogram deliveryTime = new LatencyHistogram();
    private volatile String pendingStatus = "status=INITIALIZING";

    String metrics() {
        return "leveling " + pendingStatus + " activeRoles=" + roleGuilds.size() + " activeNotices=" + noticeGuilds.size()
                + " queueWait=" + queueWait.sample() + " deliveryTime=" + deliveryTime.sample();
    }
    private boolean reconnectSweep;
    private long lastRoleGuild;
    private long lastNoticeGuild;
    private volatile BooleanSupplier restPaused = () -> false;

    private record HealthEvent(long guildId, long deletedRole, Long userId) {}
    private record NoticeReceipt(long channelId, Instant retryAt) {}

    DiscordLevelingDelivery(LevelingService leveling, Clock clock, Supplier<JDA> connected,
                            Supplier<I18nService> i18n, LongFunction<String> language) {
        this(leveling, clock, connected, i18n, language, DiscordLevelNotification::verifyChannelExists);
    }

    DiscordLevelingDelivery(LevelingService leveling, Clock clock, Supplier<JDA> connected,
                            Supplier<I18nService> i18n, LongFunction<String> language, BiConsumer<Guild, Long> verifyChannelExists) {
        this(leveling, clock, connected, i18n, language, verifyChannelExists, DiscordLevelRewards::retrieveRoles);
    }

    DiscordLevelingDelivery(LevelingService leveling, Clock clock, Supplier<JDA> connected,
                            Supplier<I18nService> i18n, LongFunction<String> language, BiConsumer<Guild, Long> verifyChannelExists,
                            Function<Guild, Set<Long>> retrieveRoles) {
        this.leveling = leveling;
        this.clock = clock;
        this.connected = connected;
        this.i18n = i18n;
        this.language = language;
        this.verifyChannelExists = verifyChannelExists;
        rewards = new DiscordLevelRewards(leveling, clock, retrieveRoles);
        scheduler = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("leveling-delivery")::unstarted);
        scheduler.scheduleWithFixedDelay(this::tick, 2, 2, TimeUnit.SECONDS);
    }

    private static ThreadPoolExecutor workers(String name, int size) {
        return new ThreadPoolExecutor(size, size, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(size),
                Thread.ofPlatform().daemon().name(name, 0).factory());
    }

    void connectionChanged() {
        connectionEpoch.incrementAndGet();
    }

    void pauseAdmissionWhen(BooleanSupplier paused) {
        restPaused = paused;
    }

    void checkRewards(long guildId, long deletedRole, Long userId, int waitFlags) {
        HealthEvent event = new HealthEvent(guildId, deletedRole, userId);
        synchronized (healthEvents) {
            if (healthEvents.size() == MAX_HEALTH_EVENTS && !healthEvents.containsKey(event)) healthEvents.pollFirstEntry();
            healthEvents.merge(event, waitFlags, (previous, next) -> previous | next);
        }
    }

    private void tick() {
        try {
            scheduleNoticeReceipts();
            JDA jda = connected.get();
            if (jda == null || jda.getStatus() != JDA.Status.CONNECTED || restPaused.getAsBoolean()) return;
            long epoch = connectionEpoch.get();
            BooleanSupplier current = () -> !scheduler.isShutdown() && jda == connected.get()
                    && connectionEpoch.get() == epoch && jda.getStatus() == JDA.Status.CONNECTED;
            scheduleHealth(jda, epoch, current);
            scheduleJobs(jda, current, JobKind.ROLES, roleGuilds, roleWorkers);
            if (sentNotices.size() < MAX_UNCOMMITTED_NOTICES) {
                scheduleJobs(jda, current, JobKind.NOTIFICATION, noticeGuilds, noticeWorkers);
            }
            Instant now = clock.instant();
            if (!now.isBefore(nextMetrics)) {
                var counts = leveling.outboxCounts();
                pendingStatus = "sampledAt=" + now + " queued=" + counts.queued() + " waiting=" + counts.waiting();
                LOGGER.debug("LEVEL_OUTBOX_PENDING queued={} waiting={} activeRoles={} activeNotices={}",
                        counts.queued(), counts.waiting(), roleGuilds.size(), noticeGuilds.size());
                nextMetrics = now.plusSeconds(60);
            }
        } catch (RuntimeException failure) {
            logOutboxFailure(failure);
        }
    }

    private void scheduleNoticeReceipts() {
        // Keep a worker available to send other guilds' notifications when a receipt cannot be saved.
        if (noticeGuilds.size() >= DELIVERY_WORKERS - 1) return;
        for (var receipt : sentNotices.entrySet()) {
            Job job = receipt.getKey();
            if (clock.instant().isBefore(receipt.getValue().retryAt())) continue;
            if (!noticeGuilds.add(job.guildId())) continue;
            try {
                noticeWorkers.execute(() -> {
                    try {
                        saveNoticeReceipt(job, receipt.getValue().channelId());
                    } catch (RuntimeException failure) {
                        logOutboxFailure(failure);
                    } finally {
                        noticeGuilds.remove(job.guildId());
                    }
                });
            } catch (RejectedExecutionException shutdown) {
                noticeGuilds.remove(job.guildId());
            }
            return;
        }
    }

    private void saveNoticeReceipt(Job job, long channelId) {
        try {
            leveling.finishNotice(job, null, channelId, NoticeStatus.SENT, NoticeReason.SENT);
            sentNotices.remove(job);
        } catch (RuntimeException failure) {
            sentNotices.put(job, new NoticeReceipt(channelId, clock.instant().plusSeconds(5)));
            throw failure;
        }
    }

    private void scheduleJobs(JDA jda, BooleanSupplier current, JobKind kind, Set<Long> busy, ThreadPoolExecutor workers) {
        int slots = DELIVERY_WORKERS - busy.size();
        if (slots <= 0 || leveling.activeGuilds().isEmpty()) return;
        Set<Long> excluded = new HashSet<>(busy);
        boolean isRole = kind == JobKind.ROLES;
        if (isRole) excluded.addAll(healthGuilds);
        else sentNotices.keySet().forEach(job -> excluded.add(job.guildId()));
        for (Job job : leveling.pendingJobs(kind, excluded, isRole ? lastRoleGuild : lastNoticeGuild, slots)) {
            if (!busy.add(job.guildId())) continue;
            if (isRole) lastRoleGuild = job.guildId();
            else lastNoticeGuild = job.guildId();
            try {
                workers.execute(() -> {
                    long started = System.nanoTime();
                    long waitMs = Math.max(0, java.time.Duration.between(job.dueAt(), clock.instant()).toMillis());
                    try {
                        dispatch(jda, job, current);
                    } catch (RuntimeException failure) {
                        logOutboxFailure(failure);
                    } finally {
                        long durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
                        queueWait.record(waitMs);
                        deliveryTime.record(durationMs);
                        LOGGER.debug("LEVEL_OUTBOX_LATENCY guildId={} eventId={} kind={} waitMs={} durationMs={}", job.guildId(),
                                job.key(), job.kind(), waitMs, durationMs);
                        busy.remove(job.guildId());
                    }
                });
            } catch (RejectedExecutionException shutdown) {
                busy.remove(job.guildId());
            }
        }
    }

    private void scheduleHealth(JDA jda, long epoch, BooleanSupplier current) {
        if (!healthGuilds.isEmpty()) return;
        if (sweepEpoch != epoch) {
            sweepEpoch = epoch;
            sweepCursor = 0;
            nextSweep = Instant.MIN;
            reconnectSweep = true;
        }
        Map<HealthEvent, Integer> batch = new LinkedHashMap<>();
        synchronized (healthEvents) {
            var events = healthEvents.entrySet().iterator();
            while (events.hasNext() && batch.size() < HEALTH_BATCH) {
                var event = events.next();
                if (roleGuilds.contains(event.getKey().guildId())) continue;
                batch.put(event.getKey(), event.getValue());
                events.remove();
            }
        }
        if (batch.size() < HEALTH_BATCH && !clock.instant().isBefore(nextSweep)) {
            var guilds = leveling.rewardGuilds(sweepCursor, HEALTH_BATCH - batch.size());
            for (long guildId : guilds) {
                if (roleGuilds.contains(guildId)) break;
                int flags = RewardWait.CONNECTION.bit();
                if (reconnectSweep) flags |= RewardWait.TRANSIENT.bit() | RewardWait.ACCESS.bit() | RewardWait.MEMBER.bit();
                batch.merge(new HealthEvent(guildId, 0, null), flags, (existing, next) -> existing | next);
                sweepCursor = guildId;
            }
            if (guilds.isEmpty()) {
                sweepCursor = 0;
                nextSweep = clock.instant().plusSeconds(300);
                reconnectSweep = false;
            }
        }
        if (batch.isEmpty()) return;
        batch.keySet().forEach(event -> healthGuilds.add(event.guildId()));
        try {
            healthWorker.execute(() -> {
                try {
                    for (var entry : batch.entrySet()) {
                        if (!current.getAsBoolean()) break;
                        try {
                            validateGuild(jda, entry.getKey(), entry.getValue(), current);
                        } catch (RuntimeException failure) {
                            logOutboxFailure(failure);
                        }
                    }
                } finally {
                    healthGuilds.clear();
                }
            });
        } catch (RejectedExecutionException shutdown) {
            healthGuilds.clear();
        }
    }

    private void validateGuild(JDA jda, HealthEvent event, int waitFlags, BooleanSupplier current) {
        Guild guild = jda.getGuildById(event.guildId());
        if (!available(jda, guild, event.guildId())) return;
        BooleanSupplier guildCurrent = () -> current.getAsBoolean() && available(jda, guild, event.guildId());
        if (event.userId() == null) {
            rewards.verify(guild, event.deletedRole() == 0 ? Set.of() : Set.of(event.deletedRole()),
                    (waitFlags & RewardWait.ACCESS.bit()) != 0, guildCurrent);
        }
        if (waitFlags != 0 && guildCurrent.getAsBoolean()) leveling.resumeRoles(event.guildId(), event.userId(), waitFlags);
    }

    private static boolean available(JDA jda, Guild guild, long guildId) {
        return guild != null && jda.getGuildById(guildId) == guild
                && !jda.getUnavailableGuilds().contains(Long.toUnsignedString(guildId));
    }

    private void dispatch(JDA jda, Job job, BooleanSupplier connectionCurrent) {
        if (!connectionCurrent.getAsBoolean() || !leveling.jobCurrent(job)) return;
        NoticeReceipt received = sentNotices.get(job);
        if (received != null) {
            saveNoticeReceipt(job, received.channelId());
            return;
        }
        SettingsVersion version = leveling.active(job.guildId());
        boolean noticeJob = job.kind() == JobKind.NOTIFICATION;
        var notice = version == null ? null : version.settings().notification();
        long channelId = noticeJob && notice != null ? switch (notice.destination()) {
            case CHANNEL -> notice.channelId();
            case OFF, ORIGINAL -> job.channelId();
        } : job.channelId();
        if (version == null || (noticeJob && notice.destination() == LevelSettings.Destination.OFF)) {
            skip(job, channelId, NoticeReason.DISABLED);
            return;
        }
        if (noticeJob && !notice.matchesLevels(job.oldLevel(), job.level())) {
            skip(job, channelId, NoticeReason.CONDITION);
            return;
        }
        Guild guild = jda.getGuildById(job.guildId());
        if (!available(jda, guild, job.guildId())) {
            if (noticeJob) fail(job, channelId, NoticeReason.GUILD_UNAVAILABLE);
            else leveling.finishRoles(job, version.revision(), null, RewardWait.CONNECTION.bit(), Set.of(),
                    Map.of(0L, NoticeReason.REWARD_FAILED));
            return;
        }
        BooleanSupplier guildCurrent = () -> connectionCurrent.getAsBoolean() && available(jda, guild, job.guildId());
        BooleanSupplier current = () -> guildCurrent.getAsBoolean() && leveling.active(job.guildId()) == version
                && leveling.jobCurrent(job);
        var rank = leveling.rank(job.guildId(), job.userId());
        if (!rank.profile().present() || noticeJob && rank.profile().level() < job.level()) {
            skip(job, channelId, rank.profile().present() ? NoticeReason.LEVEL_CHANGED : NoticeReason.MEMBER_MISSING);
            return;
        }
        if (!current.getAsBoolean()) return;
        Instant lookupStarted = clock.instant();
        Member member;
        try {
            member = guild.retrieveMemberById(job.userId()).useCache(false).setCheck(current).timeout(5, TimeUnit.SECONDS).complete();
        } catch (RuntimeException failure) {
            if (!current.getAsBoolean()) return;
            NoticeReason reason = DiscordLevelNotification.failureReason(failure);
            if (reason == NoticeReason.MEMBER_MISSING) {
                skip(job, channelId, reason);
                leveling.membership(job.guildId(), job.userId(), false, lookupStarted);
            } else if (noticeJob) {
                fail(job, channelId, reason);
            } else {
                var api = DiscordLevelRewards.apiFailure(failure);
                if (Thread.currentThread().isInterrupted()) return;
                if (api == DiscordLevelRewards.ApiFailure.CANCELLED) api = DiscordLevelRewards.ApiFailure.TIMEOUT;
                Instant retryAt = api.retryable() ? retryAt(job, NoticeReason.DISCORD_ERROR) : null;
                int waitFor = switch (api) {
                    case MISSING_ACCESS, MISSING_PERMISSIONS -> RewardWait.ACCESS.bit();
                    default -> api.retryable() ? RewardWait.TRANSIENT.bit() : 0;
                };
                NoticeReason outcome = retryAt != null ? NoticeReason.REWARD_PENDING : waitFor == RewardWait.ACCESS.bit()
                        ? NoticeReason.REWARD_PERMISSION_BLOCKED : NoticeReason.REWARD_FAILED;
                leveling.finishRoles(job, version.revision(), retryAt, waitFor, Set.of(), Map.of(0L, outcome));
                LOGGER.warn("LEVEL_REWARD_FAILED guildId={} userId={} eventId={} operation=MEMBER_LOOKUP reason={} retryable={}",
                        job.guildId(), job.userId(), job.key(), api, api.retryable());
            }
            return;
        }
        if (!current.getAsBoolean()) return;
        if (member.getUser().isBot()) skip(job, channelId, NoticeReason.MEMBER_MISSING);
        else if (noticeJob) notify(guild, member, version, job, channelId, guildCurrent);
        else rewards.sync(guild, member, version, job, leveling.rank(job.guildId(), job.userId()).profile().level(),
                    lookupStarted, current);
    }

    private void skip(Job job, long channelId, NoticeReason reason) {
        if (job.kind() == JobKind.NOTIFICATION) {
            leveling.finishNotice(job, null, channelId, NoticeStatus.SKIPPED, reason);
        } else {
            leveling.finishJob(job, null);
        }
    }

    private void fail(Job job, long channelId, NoticeReason reason) {
        Instant retryAt = retryAt(job, reason);
        leveling.finishNotice(job, retryAt, channelId, retryAt == null ? NoticeStatus.FAILED : NoticeStatus.RETRY, reason);
    }

    private Instant retryAt(Job job, NoticeReason reason) {
        if (job.attempts() + 1 >= MAX_ATTEMPTS) return null;
        return switch (reason) {
            case GUILD_UNAVAILABLE, CHANNEL_MISSING, TIMEOUT, DISCORD_ERROR ->
                    clock.instant().plusSeconds(5L << job.attempts());
            default -> null;
        };
    }

    private void notify(Guild guild, Member member, SettingsVersion version, Job job, long channelId,
                        BooleanSupplier guildCurrent) {
        var notice = version.settings().notification();
        var granted = leveling.notificationRewards(job);
        String rewards = granted.stream().sorted().map(guild::getRoleById).filter(Objects::nonNull)
                .map(role -> MarkdownSanitizer.escape(role.getName())).collect(Collectors.joining(", "));
        if (notice.when() == LevelSettings.NoticeWhen.REWARD && granted.isEmpty()) {
            skip(job, channelId, leveling.notificationRewardReason(job));
            return;
        }
        var rank = leveling.rank(job.guildId(), job.userId());
        if (!rank.profile().present() || rank.profile().level() < job.level()) {
            skip(job, channelId, rank.profile().present() ? NoticeReason.LEVEL_CHANGED : NoticeReason.MEMBER_MISSING);
            return;
        }
        var message = DiscordLevelNotification.render(notice, member, job.oldLevel(), job.level(), rank.profile().totalXp(),
                rank.rank(), version.settings().formula(), rewards, i18n.get(), language.apply(job.guildId()), false);
        BooleanSupplier current = () -> guildCurrent.getAsBoolean() && leveling.active(job.guildId()) == version
                && leveling.jobCurrent(job);
        if (!current.getAsBoolean()) return;
        var future = sendNotice(guild, notice, job, channelId, message, current);
        Message sent;
        try {
            sent = future.get();
        } catch (InterruptedException stopped) {
            future.cancel(false);
            Thread.currentThread().interrupt();
            return;
        } catch (CancellationException cancelled) {
            if (current.getAsBoolean()) fail(job, channelId, NoticeReason.TIMEOUT);
            return;
        } catch (ExecutionException failure) {
            if (!current.getAsBoolean()) return;
            if (DiscordLevelNotification.isUnknownChannel(failure)) {
                recoverDeletedChannel(guild, member, version, job, channelId, guildCurrent);
            } else {
                fail(job, channelId, DiscordLevelNotification.failureReason(failure));
            }
            return;
        }
        long sentChannel = sent.getChannel().getIdLong();
        sentNotices.put(job, new NoticeReceipt(sentChannel, clock.instant()));
        DiscordLevelNotification.deleteLater(sent, notice, job.key());
        saveNoticeReceipt(job, sentChannel);
    }

    private CompletableFuture<Message> sendNotice(Guild guild, LevelSettings.Notification notice, Job job, long channelId,
                                                  MessageCreateData message, BooleanSupplier current) {
        try {
            var channel = resolveNoticeChannel(guild, channelId, current);
            return DiscordLevelNotification.send(channel, notice, message, job.guildId() + ":" + job.key(), current);
        } catch (RuntimeException failure) {
            return CompletableFuture.failedFuture(failure);
        }
    }

    private GuildMessageChannel resolveNoticeChannel(Guild guild, long channelId, BooleanSupplier current) {
        try {
            return DiscordLevelNotification.guildChannel(guild, channelId);
        } catch (DiscordLevelNotification.DeliveryFailure failure) {
            if (channelId <= 0 || failure.reason() != NoticeReason.CHANNEL_MISSING || !current.getAsBoolean()) throw failure;
            verifyChannelExists.accept(guild, channelId);
            // A gateway update may have populated the cache during the lookup.
            return DiscordLevelNotification.guildChannel(guild, channelId);
        }
    }

    private void recoverDeletedChannel(Guild guild, Member member, SettingsVersion version, Job job,
                                       long channelId, BooleanSupplier guildCurrent) {
        if (version.settings().notification().destination() == LevelSettings.Destination.ORIGINAL) {
            leveling.finishNotice(job, null, channelId, NoticeStatus.FAILED, NoticeReason.CHANNEL_MISSING);
            return;
        }
        SettingsVersion saved;
        synchronized (leveling) {
            if (!guildCurrent.getAsBoolean() || leveling.active(job.guildId()) != version) return;
            saved = leveling.resetDeletedNotificationChannel(job.guildId(), channelId);
        }
        if (saved == null || leveling.active(job.guildId()) != saved || !guildCurrent.getAsBoolean()) return;
        if (job.channelId() == channelId) {
            leveling.finishNotice(job, null, channelId, NoticeStatus.FAILED, NoticeReason.CHANNEL_MISSING);
        } else {
            notify(guild, member, saved, job, job.channelId(), guildCurrent);
        }
    }

    private void logOutboxFailure(RuntimeException failure) {
        if (!scheduler.isShutdown()) LOGGER.warn("Leveling outbox unavailable", failure);
    }

    @Override
    public void close() {
        scheduler.shutdownNow();
        roleWorkers.shutdownNow();
        noticeWorkers.shutdownNow();
        healthWorker.shutdownNow();
    }
}
