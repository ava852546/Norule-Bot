package com.norule.musicbot.discord.bot.service.leveling;

import com.norule.musicbot.discord.bot.ops.selfrole.SelfRolePermissionValidator;
import com.norule.musicbot.domain.leveling.LevelRepository.Job;
import com.norule.musicbot.domain.leveling.LevelRepository.JobKind;
import com.norule.musicbot.domain.leveling.LevelRepository.Reward;
import com.norule.musicbot.domain.leveling.LevelSettings;
import com.norule.musicbot.i18n.I18nService;
import com.norule.musicbot.service.leveling.LevelingService;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.channel.middleman.GuildMessageChannel;
import net.dv8tion.jda.api.entities.channel.middleman.MessageChannel;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.requests.ErrorResponse;
import net.dv8tion.jda.api.utils.MarkdownSanitizer;
import net.dv8tion.jda.api.utils.messages.MessageCreateBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Instant;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.LongFunction;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

final class DiscordLevelingDelivery implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(DiscordLevelingDelivery.class);
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{([a-z_]+)}");
    private final LevelingService leveling;
    private final Clock clock;
    private final Supplier<JDA> connected;
    private final Supplier<I18nService> i18n;
    private final LongFunction<String> language;
    private final ScheduledExecutorService scheduler;
    private final SelfRolePermissionValidator roles = new SelfRolePermissionValidator();

    DiscordLevelingDelivery(LevelingService leveling, Clock clock, Supplier<JDA> connected,
                            Supplier<I18nService> i18n, LongFunction<String> language) {
        this.leveling = leveling;
        this.clock = clock;
        this.connected = connected;
        this.i18n = i18n;
        this.language = language;
        scheduler = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("leveling-delivery")::unstarted);
        scheduler.scheduleWithFixedDelay(this::tick, 2, 2, TimeUnit.SECONDS);
    }

    private void tick() {
        JDA jda = connected.get();
        if (jda == null || leveling.activeGuilds().isEmpty()) return;
        try {
            for (Job job : leveling.pendingJobs()) {
                if (jda != connected.get() || Thread.currentThread().isInterrupted()) return;
                dispatch(jda, job);
            }
        } catch (RuntimeException failure) {
            if (!Thread.currentThread().isInterrupted()) LOGGER.warn("Leveling outbox unavailable", failure);
        }
    }

    private void dispatch(JDA jda, Job job) {
        var version = leveling.active(job.guildId());
        if (version == null) {
            leveling.finishJob(job, null);
            return;
        }
        try {
            Guild guild = jda.getGuildById(job.guildId());
            if (guild == null) {
                retry(job);
                return;
            }
            Member member = guild.retrieveMemberById(job.userId()).useCache(false).timeout(5, TimeUnit.SECONDS).complete();
            if (!leveling.jobCurrent(job)) return;
            if (!member.getUser().isBot() && leveling.active(job.guildId()) == version && jda == connected.get()) {
                if (job.kind() == JobKind.ROLES) {
                    sync(guild, member, version.settings(), job);
                } else {
                    notify(guild, member, job, version.settings().notification());
                }
            } else if (!member.getUser().isBot()) {
                retry(job);
                return;
            }
            leveling.finishJob(job, null);
        } catch (ErrorResponseException failure) {
            if (failure.getErrorResponse() == ErrorResponse.UNKNOWN_MEMBER) {
                leveling.membership(job.guildId(), job.userId(), false, clock.instant());
                leveling.finishJob(job, null);
            } else {
                retry(job);
            }
        } catch (RuntimeException failure) {
            if (!Thread.currentThread().isInterrupted()) retry(job);
        }
    }

    private void retry(Job job) {
        if (job.attempts() >= 4) {
            LOGGER.warn("Leveling delivery exhausted retries for guild {}, member {}, type {}", job.guildId(), job.userId(), job.kind());
            leveling.finishJob(job, null);
        } else {
            Instant retryAt = clock.instant().plusSeconds(5L << job.attempts());
            leveling.finishJob(job, retryAt);
        }
    }

    private void sync(Guild guild, Member member, LevelSettings settings, Job job) {
        long guildId = guild.getIdLong();
        long userId = member.getIdLong();
        var profile = leveling.rank(guildId, userId).profile();
        if (!profile.present()) return;
        List<Reward> eligible = leveling.rewards(guildId).stream().filter(reward -> reward.level() <= profile.level()).toList();
        int highest = eligible.isEmpty() ? 0 : eligible.getLast().level();
        Set<Long> desired = eligible.stream().filter(reward -> settings.rewardMode() == LevelSettings.RewardMode.STACK
                || reward.level() == highest).map(Reward::roleId).collect(Collectors.toUnmodifiableSet());
        Set<Long> held = member.getRoles().stream().map(Role::getIdLong).collect(Collectors.toUnmodifiableSet());
        boolean added = true;
        for (long id : desired) {
            if (!held.contains(id) && !changeRole(guild, member, id, true, job)) added = false;
        }
        if (!added) throw new IllegalStateException("Level reward could not be added");
        for (long id : leveling.managedRoles(guildId, userId)) {
            if (!held.contains(id)) {
                if (!desired.contains(id)) leveling.completeRoleChange(guildId, userId, id, false);
            } else if (!desired.contains(id)) {
                if (!changeRole(guild, member, id, false, job)) throw new IllegalStateException("Level reward could not be removed");
            }
        }
    }

    private boolean changeRole(Guild guild, Member member, long roleId, boolean add, Job job) {
        long guildId = guild.getIdLong();
        if (leveling.active(guildId) == null || connected.get() != guild.getJDA() || !leveling.jobCurrent(job)) return false;
        if (guild.getRoleById(roleId) == null && !add) {
            leveling.completeRoleChange(guildId, member.getIdLong(), roleId, false);
            return true;
        }
        Role role;
        try {
            role = roles.target(guild, null, Long.toString(roleId));
        } catch (IllegalArgumentException blocked) {
            return false;
        }
        if (!guild.getSelfMember().canInteract(member)) return false;
        var change = add ? guild.addRoleToMember(member, role) : guild.removeRoleFromMember(member, role);
        change.reason("NoRule leveling reward").timeout(5, TimeUnit.SECONDS).complete();
        leveling.completeRoleChange(guildId, member.getIdLong(), roleId, add);
        return true;
    }

    private void notify(Guild guild, Member member, Job job, LevelSettings.Notification notice) {
        if (notice.destination() == LevelSettings.Destination.OFF || leveling.active(guild.getIdLong()) == null) return;
        Set<Long> managed = leveling.managedRoles(job.guildId(), job.userId());
        Map<Long, Role> held = member.getRoles().stream().collect(Collectors.toMap(Role::getIdLong, role -> role));
        String rewards = leveling.rewards(job.guildId()).stream()
                .filter(reward -> reward.level() > job.oldLevel() && reward.level() <= job.level())
                .map(Reward::roleId).filter(managed::contains).filter(held::containsKey)
                .map(id -> MarkdownSanitizer.escape(held.get(id).getName())).collect(Collectors.joining(", "));
        if (notice.when() == LevelSettings.NoticeWhen.REWARD && rewards.isEmpty()) return;
        if (notice.when() == LevelSettings.NoticeWhen.MILESTONE && job.level() / notice.milestone() == job.oldLevel() / notice.milestone()) return;

        var current = leveling.rank(job.guildId(), job.userId());
        if (!current.profile().present() || current.profile().level() < job.level()) return;
        long rank = current.rank();
        String lang = language.apply(job.guildId());
        String user = MarkdownSanitizer.escape(member.getEffectiveName());
        String template = notice.template().isBlank() ? i18n.get().t(lang, "leveling.notification") : notice.template();
        if (template.equals("leveling.notification")) template = "{user} reached level {level}.";
        Map<String, String> values = Map.of("user", notice.mention() ? member.getAsMention() : user,
                "username", MarkdownSanitizer.escape(member.getUser().getName()), "old_level", Integer.toString(job.oldLevel()),
                "level", Integer.toString(job.level()), "xp", Long.toString(job.xp()), "rank", Long.toString(rank),
                "server", MarkdownSanitizer.escape(guild.getName()), "role", rewards.isEmpty() ? "—" : rewards);
        String body = PLACEHOLDER.matcher(template).replaceAll(match -> Matcher.quoteReplacement(values.getOrDefault(match.group(1), match.group())));
        if (body.isBlank()) return;
        MessageChannel channel;
        if (notice.destination() == LevelSettings.Destination.DIRECT) {
            channel = member.getUser().openPrivateChannel().timeout(5, TimeUnit.SECONDS).complete();
        } else {
            long target = notice.destination() == LevelSettings.Destination.CHANNEL ? notice.channelId() : job.channelId();
            var found = guild.getGuildChannelById(target);
            if (found == null) found = guild.getThreadChannelById(target);
            if (!(found instanceof GuildMessageChannel guildChannel) || !guildChannel.canTalk()) return;
            channel = guildChannel;
        }
        var message = new MessageCreateBuilder().setAllowedMentions(List.of());
        if (notice.mention()) message.mentionUsers(member.getId());
        if (notice.embed()) {
            String title = i18n.get().t(lang, "leveling.level_up");
            var embed = new EmbedBuilder().setTitle(title.equals("leveling.level_up") ? "Level up" : title)
                    .setDescription(truncate(body, 4_000)).setColor(notice.color());
            if (!notice.image().isEmpty()) embed.setImage(notice.image());
            message.setEmbeds(embed.build());
            if (notice.mention() && body.contains(member.getAsMention())) {
                message.setContent(member.getAsMention());
            }
        } else {
            message.setContent(truncate(body, 2_000));
        }
        if (leveling.jobCurrent(job) && connected.get() == guild.getJDA()) {
            String nonce = UUID.nameUUIDFromBytes((job.guildId() + ":" + job.key()).getBytes(StandardCharsets.UTF_8))
                    .toString().replace("-", "").substring(0, 24);
            channel.sendMessage(message.build()).setNonce(nonce).timeout(5, TimeUnit.SECONDS).complete();
        }
    }

    private static String truncate(String value, int limit) {
        if (value.length() <= limit) return value;
        return value.substring(0, Character.isHighSurrogate(value.charAt(limit - 1)) ? limit - 1 : limit);
    }

    @Override
    public void close() {
        scheduler.shutdownNow();
    }
}
