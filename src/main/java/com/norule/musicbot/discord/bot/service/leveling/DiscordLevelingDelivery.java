package com.norule.musicbot.discord.bot.service.leveling;

import com.norule.musicbot.discord.bot.service.roles.DiscordRolePermissions;
import com.norule.musicbot.discord.bot.service.roles.RoleAssignmentFailure;
import com.norule.musicbot.domain.leveling.LevelRepository.Job;
import com.norule.musicbot.domain.leveling.LevelRepository.JobKind;
import com.norule.musicbot.domain.leveling.LevelRepository.NoticeReason;
import com.norule.musicbot.domain.leveling.LevelRepository.NoticeStatus;
import com.norule.musicbot.domain.leveling.LevelRepository.Reward;
import com.norule.musicbot.domain.leveling.LevelRepository.SettingsVersion;
import com.norule.musicbot.domain.leveling.LevelSettings;
import com.norule.musicbot.domain.roles.RoleAssignmentReason;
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
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.LongFunction;
import java.util.function.Supplier;
import java.util.stream.Collectors;

final class DiscordLevelingDelivery implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(DiscordLevelingDelivery.class);
    private static final int MAX_ATTEMPTS = 5;
    private final LevelingService leveling;
    private final Clock clock;
    private final Supplier<JDA> connected;
    private final Supplier<I18nService> i18n;
    private final LongFunction<String> language;
    private final BiConsumer<Guild, Long> verifyChannelExists;
    private final ScheduledExecutorService scheduler;
    private final DiscordRolePermissions roles = new DiscordRolePermissions();
    private boolean sending;

    DiscordLevelingDelivery(LevelingService leveling, Clock clock, Supplier<JDA> connected,
                            Supplier<I18nService> i18n, LongFunction<String> language) {
        this(leveling, clock, connected, i18n, language, DiscordLevelNotification::verifyChannelExists);
    }

    DiscordLevelingDelivery(LevelingService leveling, Clock clock, Supplier<JDA> connected,
                            Supplier<I18nService> i18n, LongFunction<String> language, BiConsumer<Guild, Long> verifyChannelExists) {
        this.leveling = leveling;
        this.clock = clock;
        this.connected = connected;
        this.i18n = i18n;
        this.language = language;
        this.verifyChannelExists = verifyChannelExists;
        scheduler = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("leveling-delivery")::unstarted);
        scheduler.scheduleWithFixedDelay(this::tick, 2, 2, TimeUnit.SECONDS);
    }

    private void tick() {
        JDA jda = connected.get();
        if (sending || jda == null || leveling.activeGuilds().isEmpty()) return;
        try {
            drain(jda, leveling.pendingJobs().iterator());
        } catch (RuntimeException failure) {
            logOutboxFailure(failure);
        }
    }

    private void drain(JDA jda, Iterator<Job> jobs) {
        while (jobs.hasNext() && currentConnection(jda)) {
            dispatch(jda, jobs.next(), jobs);
            if (sending) return;
        }
    }

    private void dispatch(JDA jda, Job job, Iterator<Job> remaining) {
        if (!leveling.jobCurrent(job)) return;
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
        try {
            Guild guild = jda.getGuildById(job.guildId());
            if (guild == null) {
                fail(job, channelId, NoticeReason.GUILD_UNAVAILABLE);
                return;
            }
            var rank = leveling.rank(job.guildId(), job.userId());
            if (!rank.profile().present()) {
                skip(job, channelId, NoticeReason.MEMBER_MISSING);
                return;
            }
            if (noticeJob && rank.profile().level() < job.level()) {
                skip(job, channelId, NoticeReason.LEVEL_CHANGED);
                return;
            }

            Member member = guild.retrieveMemberById(job.userId()).useCache(false).timeout(5, TimeUnit.SECONDS).complete();
            if (member.getUser().isBot()) {
                skip(job, channelId, NoticeReason.MEMBER_MISSING);
                return;
            }
            if (!currentConnection(jda) || leveling.active(job.guildId()) != version || !leveling.jobCurrent(job)) return;
            if (noticeJob) {
                // Load the latest ranking and XP after the member lookup and reward attempt.
                notify(jda, guild, member, version, job, channelId, remaining);
            } else if (sync(guild, member, version, job, rank.profile().level())) {
                leveling.finishJob(job, null);
            } else if (leveling.active(job.guildId()) == version && currentConnection(jda)) {
                leveling.finishJob(job, retryAt(job, NoticeReason.ROLE_UNAVAILABLE));
            }
        } catch (RuntimeException failure) {
            if (!currentConnection(jda)) return;
            NoticeReason reason = DiscordLevelNotification.failureReason(failure);
            if (reason == NoticeReason.MEMBER_MISSING) {
                skip(job, channelId, reason);
                leveling.membership(job.guildId(), job.userId(), false, clock.instant());
            } else {
                fail(job, channelId, reason);
            }
        }
    }

    private boolean currentConnection(JDA jda) {
        return !scheduler.isShutdown() && jda == connected.get();
    }

    private void skip(Job job, long channelId, NoticeReason reason) {
        if (job.kind() == JobKind.NOTIFICATION) {
            leveling.finishNotice(job, null, channelId, NoticeStatus.SKIPPED, reason);
        } else {
            if (reason != NoticeReason.DISABLED) rewardLog(job, job.key(), 0, reason.name(), false);
            leveling.finishJob(job, null);
        }
    }

    private void fail(Job job, long channelId, NoticeReason reason) {
        Instant retryAt = retryAt(job, reason);
        if (job.kind() == JobKind.NOTIFICATION) {
            leveling.finishNotice(job, retryAt, channelId, retryAt == null ? NoticeStatus.FAILED : NoticeStatus.RETRY, reason);
        } else {
            rewardLog(job, job.key(), 0, reason.name(), false);
            leveling.finishJob(job, retryAt);
        }
    }

    private Instant retryAt(Job job, NoticeReason reason) {
        if (job.attempts() + 1 >= MAX_ATTEMPTS) return null;
        return switch (reason) {
            case GUILD_UNAVAILABLE, CHANNEL_MISSING, TIMEOUT, DISCORD_ERROR, ROLE_UNAVAILABLE ->
                    clock.instant().plusSeconds(5L << job.attempts());
            default -> null;
        };
    }

    private boolean sync(Guild guild, Member member, SettingsVersion version, Job job, int level) {
        long guildId = guild.getIdLong();
        long userId = member.getIdLong();
        List<Reward> eligible = leveling.rewards(guildId).stream().filter(reward -> reward.level() <= level).toList();
        int highest = eligible.isEmpty() ? 0 : eligible.getLast().level();
        Set<Long> desired = eligible.stream().filter(reward -> version.settings().rewardMode() == LevelSettings.RewardMode.STACK
                || reward.level() == highest).map(Reward::roleId).collect(Collectors.toUnmodifiableSet());
        Set<Long> held = member.getRoles().stream().map(Role::getIdLong).collect(Collectors.toUnmodifiableSet());
        boolean added = true;
        for (long id : desired) {
            if (!held.contains(id) && !changeRole(guild, member, version, id, true, job)) added = false;
        }
        if (!added) return false;
        boolean removed = true;
        for (long id : leveling.managedRoles(guildId, userId)) {
            if (!desired.contains(id)) {
                if (!held.contains(id)) leveling.completeRoleChange(guildId, userId, id, false);
                else if (!changeRole(guild, member, version, id, false, job)) removed = false;
            }
        }
        return removed;
    }

    private boolean changeRole(Guild guild, Member member, SettingsVersion version, long roleId, boolean add, Job job) {
        long guildId = guild.getIdLong();
        if (leveling.active(guildId) != version || !currentConnection(guild.getJDA()) || !leveling.jobCurrent(job)) return false;
        if (guild.getRoleById(roleId) == null && !add) {
            leveling.completeRoleChange(guildId, member.getIdLong(), roleId, false);
            return true;
        }
        Role role;
        try {
            role = roles.target(guild, null, roleId);
            roles.recipient(guild, member, role);
        } catch (RoleAssignmentFailure blocked) {
            rewardFailed(job, roleId, add, blocked.reason());
            return false;
        }
        try {
            var change = add ? guild.addRoleToMember(member, role) : guild.removeRoleFromMember(member, role);
            change.reason("NoRule leveling reward").timeout(5, TimeUnit.SECONDS).complete();
        } catch (RuntimeException failure) {
            if (currentConnection(guild.getJDA())) {
                rewardFailed(job, roleId, add, roles.changeFailure(guild, member, role, failure).reason());
            }
            return false;
        }
        if (add) {
            String eventId = leveling.recordRewardGrant(job, roleId);
            rewardLog(job, eventId == null ? job.key() : eventId, roleId, NoticeReason.LEVEL_UP.name(), true);
        } else {
            leveling.completeRoleChange(guildId, member.getIdLong(), roleId, false);
        }
        return true;
    }

    private void rewardFailed(Job job, long roleId, boolean add, RoleAssignmentReason reason) {
        rewardLog(job, job.key(), roleId, reason.name(), false);
        // Guild-wide restrictions are checked live. Retain failures specific to a grant attempt.
        if (add && (reason == RoleAssignmentReason.MEMBER_HIERARCHY || reason == RoleAssignmentReason.DISCORD_API)) {
            try {
                leveling.recordRewardFailure(job, roleId, reason);
            } catch (IllegalStateException storageFailure) {
                LOGGER.warn("Could not save leveling reward failure guild={} roleId={}", job.guildId(), roleId, storageFailure);
            }
        }
    }

    private void notify(JDA jda, Guild guild, Member member, SettingsVersion version, Job job, long channelId,
                        Iterator<Job> remaining) {
        var notice = version.settings().notification();
        String rewards = leveling.notificationRewards(job).stream().sorted().map(guild::getRoleById).filter(Objects::nonNull)
                .map(role -> MarkdownSanitizer.escape(role.getName())).collect(Collectors.joining(", "));
        if (notice.when() == LevelSettings.NoticeWhen.REWARD && rewards.isEmpty()) {
            skip(job, channelId, NoticeReason.NO_REWARD);
            return;
        }
        var rank = leveling.rank(job.guildId(), job.userId());
        if (!rank.profile().present() || rank.profile().level() < job.level()) {
            skip(job, channelId, rank.profile().present() ? NoticeReason.LEVEL_CHANGED : NoticeReason.MEMBER_MISSING);
            return;
        }
        var message = DiscordLevelNotification.render(notice, member, job.oldLevel(), job.level(), rank.profile().totalXp(),
                rank.rank(), version.settings().formula(), rewards, i18n.get(), language.apply(job.guildId()), false);
        BooleanSupplier current = () -> currentConnection(jda) && leveling.active(job.guildId()) == version;
        if (!current.getAsBoolean() || !leveling.jobCurrent(job)) return;
        var future = sendNotice(guild, notice, job, channelId, message, current);
        sending = true;
        future.whenCompleteAsync((sent, failure) -> {
            sending = false;
            try {
                if (failure == null) {
                    DiscordLevelNotification.deleteLater(sent, notice, job.key());
                    leveling.finishNotice(job, null, sent.getChannel().getIdLong(), NoticeStatus.SENT, NoticeReason.SENT);
                } else if (current.getAsBoolean()) {
                    if (DiscordLevelNotification.isUnknownChannel(failure)) {
                        recoverDeletedChannel(jda, guild, member, version, job, channelId, remaining);
                    } else {
                        fail(job, channelId, DiscordLevelNotification.failureReason(failure));
                    }
                }
                if (!sending) drain(jda, remaining);
            } catch (RuntimeException unavailable) {
                logOutboxFailure(unavailable);
            }
        }, scheduler);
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

    private void recoverDeletedChannel(JDA jda, Guild guild, Member member, SettingsVersion version, Job job,
                                       long channelId, Iterator<Job> remaining) {
        if (version.settings().notification().destination() == LevelSettings.Destination.ORIGINAL) {
            leveling.finishNotice(job, null, channelId, NoticeStatus.FAILED, NoticeReason.CHANNEL_MISSING);
            return;
        }
        SettingsVersion saved;
        synchronized (leveling) {
            if (!currentConnection(jda) || leveling.active(job.guildId()) != version) return;
            saved = leveling.resetDeletedNotificationChannel(job.guildId(), channelId);
        }
        if (saved == null || leveling.active(job.guildId()) != saved || !currentConnection(jda)) return;
        if (job.channelId() == channelId) {
            leveling.finishNotice(job, null, channelId, NoticeStatus.FAILED, NoticeReason.CHANNEL_MISSING);
        } else {
            notify(jda, guild, member, saved, job, job.channelId(), remaining);
        }
    }

    private static void rewardLog(Job job, String eventId, long roleId, String reason, boolean granted) {
        var log = granted ? LOGGER.atInfo() : LOGGER.atWarn();
        log.log("LEVEL_REWARD_{} guildId={} userId={} channelId={} oldLevel={} newLevel={} eventId={} roleId={} reason={}",
                granted ? "GRANTED" : "FAILED", job.guildId(), job.userId(), job.channelId(), job.oldLevel(), job.level(),
                eventId, roleId, reason);
    }

    private void logOutboxFailure(RuntimeException failure) {
        if (!scheduler.isShutdown()) LOGGER.warn("Leveling outbox unavailable", failure);
    }

    @Override
    public void close() {
        scheduler.shutdownNow();
    }
}
