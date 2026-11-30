package com.norule.musicbot.discord.bot.service.leveling;

import com.norule.musicbot.discord.bot.service.privateroom.PrivateRoomService;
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
        this.voice = new VoiceXpService(leveling);
        this.clock = clock;
        scheduler = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("leveling-voice")::unstarted);
        scheduler.scheduleWithFixedDelay(this::tick, 5, 5, TimeUnit.SECONDS);
        delivery = new DiscordLevelingDelivery(leveling, clock, () -> connected, i18n, language);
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

    public synchronized void ready(JDA jda) {
        connected = jda;
        if (!scheduler.isShutdown()) scheduler.execute(this::tick);
    }

    public synchronized void unavailable(Long guildId) {
        if (guildId == null) {
            connected = null;
            nextSettlement.clear();
        } else {
            nextSettlement.remove(guildId);
        }
        voice.discontinue(guildId);
    }

    public synchronized void observeGuild(Guild guild) {
        if (connected == guild.getJDA() && leveling.active(guild.getIdLong()) != null) {
            observeGuild(guild, clock.instant());
        }
    }

    public synchronized void voiceChanged(Guild guild, AudioChannel left, AudioChannel joined) {
        if (connected != guild.getJDA() || leveling.active(guild.getIdLong()) == null) {
            return;
        }
        Instant now = clock.instant();
        if (left != null) {
            observe(guild, left, now);
        }
        if (joined != null && joined != left) {
            observe(guild, joined, now);
        }
    }

    public void voiceStateChanged(Member member) {
        GuildVoiceState state = member.getVoiceState();
        if (state != null && state.getChannel() != null) {
            voiceChanged(member.getGuild(), null, state.getChannel());
        }
    }

    public synchronized void channelDeleted(Guild guild, long channelId) {
        voice.observe(guild.getIdLong(), channelId, leveling.active(guild.getIdLong()), Map.of(), clock.instant());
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
        Set<Long> active = leveling.activeGuilds();
        synchronized (this) {
            if (connected != jda) return;
            nextSettlement.keySet().retainAll(active);
            voice.prune(clock.instant(), active);
        }
        for (long guildId : active) {
            Guild guild = jda.getGuildById(guildId);
            if (guild == null) continue;
            synchronized (this) {
                if (connected != jda) return;
                var settings = leveling.active(guildId);
                Instant now = clock.instant();
                if (settings != null && !nextSettlement.getOrDefault(guildId, Instant.MIN).isAfter(now)) {
                    observeGuild(guild, now);
                    nextSettlement.put(guildId, now.plusSeconds(settings.settings().options().voiceSettlementSeconds()));
                }
            }
        }
    }

    private void observeGuild(Guild guild, Instant now) {
        guild.getVoiceChannels().forEach(channel -> observe(guild, channel, now));
        guild.getStageChannels().forEach(channel -> observe(guild, channel, now));
    }

    private void observe(Guild guild, AudioChannel channel, Instant now) {
        long guildId = guild.getIdLong();
        long channelId = channel.getIdLong();
        var settings = leveling.active(guildId);
        Map<Long, Set<Long>> eligible = settings == null ? Map.of() : eligible(guild, channel, settings.settings());
        voice.observe(guildId, channelId, settings, eligible, now);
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
        scheduler.shutdownNow();
        unavailable(null);
        delivery.close();
        leveling.close();
    }
}
