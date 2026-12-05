package com.norule.musicbot.discord.bot.service.leveling;

import com.norule.musicbot.discord.bot.service.privateroom.PrivateRoomService;
import com.norule.musicbot.domain.leveling.LevelRepository.SettingsVersion;
import com.norule.musicbot.domain.leveling.LevelSettings;
import com.norule.musicbot.i18n.I18nService;
import com.norule.musicbot.service.leveling.LevelingService;
import com.norule.musicbot.service.leveling.VoiceXpService;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.GuildVoiceState;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.channel.ChannelType;
import net.dv8tion.jda.api.entities.channel.attribute.IThreadContainer;
import net.dv8tion.jda.api.entities.channel.middleman.AudioChannel;
import net.dv8tion.jda.api.entities.channel.concrete.ThreadChannel;
import net.dv8tion.jda.api.events.message.MessageReceivedEvent;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.LongFunction;
import java.util.function.Supplier;
import java.util.stream.Collectors;

public final class DiscordLevelingEvents implements AutoCloseable {
    private final LevelingService leveling;
    private final VoiceXpService voice;
    private final Clock clock;
    private final ScheduledExecutorService scheduler;
    private final DiscordLevelingDelivery delivery;
    private final Map<Long, Instant> nextSettlement = new HashMap<>();
    private volatile JDA connected;

    public DiscordLevelingEvents(LevelingService leveling, Clock clock, Supplier<I18nService> i18n,
                                 LongFunction<String> language) {
        this.leveling = leveling;
        this.voice = leveling.voiceTracker();
        this.clock = clock;
        scheduler = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("leveling-voice")::unstarted);
        scheduler.scheduleWithFixedDelay(this::tick, 5, 5, TimeUnit.SECONDS);
        delivery = new DiscordLevelingDelivery(leveling, clock, () -> connected, i18n, language);
        leveling.onVoiceSettingsChanged(this::prepareSettingsRefresh);
    }

    public void message(MessageReceivedEvent event) {
        if (!event.isFromGuild() || event.getAuthor().isBot() || event.isWebhookMessage() || event.getMember() == null
                || leveling.active(event.getGuild().getIdLong()) == null) {
            return;
        }
        long parentId = 0;
        if (event.getChannel().getType().isThread()) {
            ThreadChannel thread = event.getChannel().asThreadChannel();
            IThreadContainer parent = thread.getParentChannel();
            if (parent != null) {
                parentId = parent.getIdLong();
            }
        }
        leveling.text(event.getGuild().getIdLong(), event.getAuthor().getIdLong(), event.getChannel().getIdLong(),
                parentId, roles(event.getMember()), event.getMessageIdLong(), event.getMessage().getTimeCreated().toInstant(),
                event.getMessage().getContentRaw());
    }

    public void membership(Guild guild, long userId, boolean present) {
        leveling.membership(guild.getIdLong(), userId, present, clock.instant());
    }

    public void rolesRemoved(Member member, List<Role> roles) {
        roles.forEach(role -> leveling.observeRoleRemoval(member.getGuild().getIdLong(), member.getIdLong(), role.getIdLong()));
        voiceStateChanged(member);
    }

    public void ready(JDA jda) {
        synchronized (leveling) {
            if (scheduler.isShutdown()) return;
            connected = jda;
            scheduler.execute(this::tick);
        }
    }

    public void unavailable(Long guildId) {
        synchronized (leveling) {
            if (guildId == null) {
                connected = null;
                nextSettlement.clear();
            } else {
                nextSettlement.remove(guildId);
            }
            voice.discontinue(guildId);
        }
    }

    public void observeGuild(Guild guild) {
        synchronized (leveling) {
            var settings = leveling.active(guild.getIdLong());
            if (connected == guild.getJDA() && settings != null) {
                observeGuild(guild, settings, clock.instant());
            }
        }
    }

    public void voiceChanged(Guild guild, AudioChannel left, AudioChannel joined) {
        synchronized (leveling) {
            var settings = leveling.active(guild.getIdLong());
            if (connected != guild.getJDA() || settings == null) return;
            Instant now = clock.instant();
            if (left != null) observe(guild, left, settings, now);
            if (joined != null && joined != left) observe(guild, joined, settings, now);
        }
    }

    public void voiceStateChanged(Member member) {
        GuildVoiceState state = member.getVoiceState();
        if (state != null && state.getChannel() != null) {
            voiceChanged(member.getGuild(), null, state.getChannel());
        }
    }

    public void channelDeleted(Guild guild, long channelId, boolean audio) {
        long guildId = guild.getIdLong();
        if (audio) {
            synchronized (leveling) {
                voice.observe(guildId, channelId, leveling.active(guildId), Map.of(), clock.instant());
            }
        }
        try {
            leveling.resetDeletedNotificationChannel(guildId, channelId);
        } catch (RuntimeException failure) {
            LoggerFactory.getLogger(DiscordLevelingEvents.class).warn(
                    "Could not reset leveling notification channel {} in guild {}", channelId, guildId, failure);
        }
    }

    private void tick() {
        JDA jda = connected;
        if (jda == null) {
            return;
        }
        try {
            refresh(jda);
        } catch (RuntimeException failure) {
            LoggerFactory.getLogger(DiscordLevelingEvents.class).warn("Leveling voice observation failed", failure);
        }
    }

    private void refresh(JDA jda) {
        Set<Long> active;
        synchronized (leveling) {
            if (connected != jda) return;
            active = leveling.activeGuilds();
            nextSettlement.keySet().retainAll(active);
            voice.prune(clock.instant(), active);
        }
        for (long guildId : active) {
            Guild guild = jda.getGuildById(guildId);
            if (guild == null) continue;
            synchronized (leveling) {
                if (connected != jda) return;
                var settings = leveling.active(guildId);
                Instant now = clock.instant();
                if (settings != null && !nextSettlement.getOrDefault(guildId, Instant.MIN).isAfter(now)) {
                    observeGuild(guild, settings, now);
                    nextSettlement.put(guildId, now.plusSeconds(settings.settings().options().voiceSettlementSeconds()));
                }
            }
        }
    }

    // Settings saves and voice observations share the leveling monitor so intervals cannot cross revisions.
    private Consumer<Instant> prepareSettingsRefresh(long guildId, LevelSettings proposed) {
        JDA jda = connected;
        Guild guild = jda == null ? null : jda.getGuildById(guildId);
        if (!proposed.enabled() || guild == null) return now -> nextSettlement.remove(guildId);

        Map<Long, Map<Long, Set<Long>>> eligibleByChannel = new HashMap<>();
        guild.getVoiceChannels().forEach(channel -> eligibleByChannel.put(channel.getIdLong(), eligible(guild, channel, proposed)));
        guild.getStageChannels().forEach(channel -> eligibleByChannel.put(channel.getIdLong(), eligible(guild, channel, proposed)));
        return now -> {
            var saved = leveling.active(guildId);
            eligibleByChannel.forEach((channelId, members) -> voice.observe(guildId, channelId, saved, members, now));
            nextSettlement.put(guildId, now.plusSeconds(proposed.options().voiceSettlementSeconds()));
        };
    }

    private void observeGuild(Guild guild, SettingsVersion settings, Instant now) {
        guild.getVoiceChannels().forEach(channel -> observe(guild, channel, settings, now));
        guild.getStageChannels().forEach(channel -> observe(guild, channel, settings, now));
    }

    private void observe(Guild guild, AudioChannel channel, SettingsVersion settings, Instant now) {
        voice.observe(guild.getIdLong(), channel.getIdLong(), settings, eligible(guild, channel, settings.settings()), now);
    }

    private static Map<Long, Set<Long>> eligible(Guild guild, AudioChannel channel, LevelSettings settings) {
        var rules = settings.voice();
        if (channel.equals(guild.getAfkChannel()) || (channel.getType() == ChannelType.STAGE && !rules.allowStage())
                || (!rules.allowPrivateRooms() && PrivateRoomService.isManagedPrivateRoom(guild.getIdLong(), channel.getIdLong()))) {
            return Map.of();
        }
        Map<Long, Set<Long>> members = new HashMap<>();
        for (Member member : channel.getMembers()) {
            GuildVoiceState state = member.getVoiceState();
            if (!member.getUser().isBot() && state != null && channel.equals(state.getChannel())
                    && (rules.allowSelfMute() || !state.isSelfMuted())
                    && (rules.allowSelfDeafen() || !state.isSelfDeafened())
                    && (rules.allowServerDeafen() || !state.isGuildDeafened())) {
                Set<Long> roles = roles(member);
                if (!settings.excludes(channel.getIdLong(), 0, roles)) members.put(member.getIdLong(), roles);
            }
        }
        return members.size() < rules.minimumHumans() ? Map.of() : members;
    }

    private static Set<Long> roles(Member member) {
        return member.getRoles().stream().map(role -> role.getIdLong()).collect(Collectors.toUnmodifiableSet());
    }

    @Override
    public void close() {
        synchronized (leveling) {
            scheduler.shutdownNow();
            leveling.onVoiceSettingsChanged(null);
            unavailable(null);
        }
        delivery.close();
        leveling.close();
    }
}
