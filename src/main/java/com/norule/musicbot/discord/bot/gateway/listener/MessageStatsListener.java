package com.norule.musicbot.discord.bot.gateway.listener;

import com.norule.musicbot.discord.bot.service.leveling.DiscordLevelingEvents;
import com.norule.musicbot.discord.bot.service.stats.GuildActivityEventTracker;
import com.norule.musicbot.discord.bot.service.stats.MessageStatsEventService;
import com.norule.musicbot.domain.stats.MessageStatsService;
import com.norule.musicbot.service.stats.GuildActivityService;
import net.dv8tion.jda.api.events.guild.GuildAvailableEvent;
import net.dv8tion.jda.api.events.guild.GuildJoinEvent;
import net.dv8tion.jda.api.events.guild.GuildLeaveEvent;
import net.dv8tion.jda.api.events.guild.GuildReadyEvent;
import net.dv8tion.jda.api.events.guild.GuildUnavailableEvent;
import net.dv8tion.jda.api.events.guild.member.GuildMemberJoinEvent;
import net.dv8tion.jda.api.events.guild.member.GuildMemberRemoveEvent;
import net.dv8tion.jda.api.events.guild.member.GuildMemberRoleAddEvent;
import net.dv8tion.jda.api.events.guild.member.GuildMemberRoleRemoveEvent;
import net.dv8tion.jda.api.events.guild.update.GuildUpdateAfkChannelEvent;
import net.dv8tion.jda.api.events.guild.voice.GenericGuildVoiceEvent;
import net.dv8tion.jda.api.events.guild.voice.GuildVoiceUpdateEvent;
import net.dv8tion.jda.api.events.channel.ChannelDeleteEvent;
import net.dv8tion.jda.api.events.message.MessageReceivedEvent;
import net.dv8tion.jda.api.events.session.ReadyEvent;
import net.dv8tion.jda.api.events.session.SessionDisconnectEvent;
import net.dv8tion.jda.api.events.session.SessionRecreateEvent;
import net.dv8tion.jda.api.events.session.SessionResumeEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;

public class MessageStatsListener extends ListenerAdapter implements AutoCloseable {
    private final MessageStatsEventService service;
    private final GuildActivityService activityService;
    private final GuildActivityEventTracker activityTracker;
    private final DiscordLevelingEvents leveling;

    public MessageStatsListener(MessageStatsService statsService, GuildActivityService activityService) {
        this(statsService, activityService, null);
    }

    public MessageStatsListener(MessageStatsService statsService, GuildActivityService activityService,
                                DiscordLevelingEvents leveling) {
        this.service = statsService == null ? null : new MessageStatsEventService(statsService);
        this.activityService = activityService;
        this.activityTracker = activityService == null ? null : new GuildActivityEventTracker(activityService);
        this.leveling = leveling;
    }

    public MessageStatsEventService service() {
        return service;
    }

    public GuildActivityService activityService() {
        return activityService;
    }

    public GuildActivityEventTracker activityTracker() {
        return activityTracker;
    }

    @Override
    public void onMessageReceived(MessageReceivedEvent event) {
        if (leveling != null) leveling.message(event);
        if (service != null) service.onMessageReceived(event);
    }

    @Override
    public void onGuildVoiceUpdate(GuildVoiceUpdateEvent event) {
        if (leveling != null) leveling.voiceChanged(event.getGuild(), event.getChannelLeft(), event.getChannelJoined());
        if (activityTracker != null) activityTracker.trackVoice(event);
        if (service != null) service.onGuildVoiceUpdate(event);
    }

    @Override
    public void onGenericGuildVoice(GenericGuildVoiceEvent event) {
        if (leveling != null && !(event instanceof GuildVoiceUpdateEvent)) leveling.voiceStateChanged(event.getMember());
    }

    @Override
    public void onGuildMemberRoleAdd(GuildMemberRoleAddEvent event) {
        if (leveling != null) leveling.voiceStateChanged(event.getMember());
    }

    @Override
    public void onGuildMemberRoleRemove(GuildMemberRoleRemoveEvent event) {
        if (leveling != null) leveling.rolesRemoved(event.getMember(), event.getRoles());
    }

    @Override
    public void onGuildUpdateAfkChannel(GuildUpdateAfkChannelEvent event) {
        if (leveling != null) leveling.voiceChanged(event.getGuild(), event.getOldValue(), event.getNewValue());
    }

    @Override
    public void onChannelDelete(ChannelDeleteEvent event) {
        if (leveling != null && event.isFromGuild() && event.getChannelType().isAudio()) {
            leveling.channelDeleted(event.getGuild(), event.getChannel().getIdLong());
        }
    }

    @Override
    public void onGuildMemberJoin(GuildMemberJoinEvent event) {
        if (leveling != null && !event.getUser().isBot()) leveling.membership(event.getGuild(), event.getUser().getIdLong(), true);
        if (activityTracker != null) activityTracker.trackMembership(event.getGuild(), event.getUser(),
                event.getMember().getTimeJoined().toInstant().toEpochMilli(), true);
    }

    @Override
    public void onGuildMemberRemove(GuildMemberRemoveEvent event) {
        if (leveling != null && !event.getUser().isBot()) leveling.membership(event.getGuild(), event.getUser().getIdLong(), false);
        if (activityTracker != null) activityTracker.trackMembership(event.getGuild(), event.getUser(), System.currentTimeMillis(), false);
    }

    @Override
    public void onReady(ReadyEvent event) {
        if (leveling != null) leveling.ready(event.getJDA());
    }

    @Override
    public void onGuildReady(GuildReadyEvent event) {
        if (leveling != null) leveling.observeGuild(event.getGuild());
        if (activityTracker != null) activityTracker.observeVoiceStates(event.getGuild());
    }

    @Override
    public void onGuildAvailable(GuildAvailableEvent event) {
        if (leveling != null) leveling.observeGuild(event.getGuild());
        if (activityTracker != null) activityTracker.observeVoiceStates(event.getGuild());
    }

    @Override
    public void onGuildJoin(GuildJoinEvent event) {
        if (leveling != null) leveling.observeGuild(event.getGuild());
        if (activityTracker != null) activityTracker.observeVoiceStates(event.getGuild());
    }

    @Override
    public void onGuildUnavailable(GuildUnavailableEvent event) {
        if (leveling != null) leveling.unavailable(event.getGuild().getIdLong());
        if (activityTracker != null) activityTracker.endVoiceObservation(event.getGuild().getIdLong());
    }

    @Override
    public void onGuildLeave(GuildLeaveEvent event) {
        if (leveling != null) leveling.unavailable(event.getGuild().getIdLong());
        if (activityTracker != null) activityTracker.endVoiceObservation(event.getGuild().getIdLong());
    }

    @Override
    public void onSessionDisconnect(SessionDisconnectEvent event) {
        if (leveling != null) leveling.unavailable(null);
        if (activityTracker != null) activityTracker.endVoiceObservation(null);
    }

    @Override
    public void onSessionResume(SessionResumeEvent event) {
        if (leveling != null) leveling.ready(event.getJDA());
        if (activityTracker != null) event.getJDA().getGuilds().forEach(activityTracker::observeVoiceStates);
    }

    @Override
    public void onSessionRecreate(SessionRecreateEvent event) {
        if (leveling != null) leveling.ready(event.getJDA());
        if (activityTracker != null) event.getJDA().getGuilds().forEach(activityTracker::observeVoiceStates);
    }

    @Override
    public void close() {
        if (leveling != null) leveling.close();
        if (activityTracker != null) activityTracker.close();
    }
}

