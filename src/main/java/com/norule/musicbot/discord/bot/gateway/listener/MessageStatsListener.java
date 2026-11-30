package com.norule.musicbot.discord.bot.gateway.listener;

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
import net.dv8tion.jda.api.events.guild.voice.GuildVoiceUpdateEvent;
import net.dv8tion.jda.api.events.message.MessageReceivedEvent;
import net.dv8tion.jda.api.events.session.SessionDisconnectEvent;
import net.dv8tion.jda.api.events.session.SessionRecreateEvent;
import net.dv8tion.jda.api.events.session.SessionResumeEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;

public class MessageStatsListener extends ListenerAdapter implements AutoCloseable {
    private final MessageStatsEventService service;
    private final GuildActivityService activityService;
    private final GuildActivityEventTracker activityTracker;

    public MessageStatsListener(MessageStatsService statsService, GuildActivityService activityService) {
        this.service = new MessageStatsEventService(statsService);
        this.activityService = activityService;
        this.activityTracker = new GuildActivityEventTracker(activityService);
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
        service.onMessageReceived(event);
    }

    @Override
    public void onGuildVoiceUpdate(GuildVoiceUpdateEvent event) {
        activityTracker.trackVoice(event);
        service.onGuildVoiceUpdate(event);
    }

    @Override
    public void onGuildMemberJoin(GuildMemberJoinEvent event) {
        activityTracker.trackMembership(event.getGuild(), event.getUser(),
                event.getMember().getTimeJoined().toInstant().toEpochMilli(), true);
    }

    @Override
    public void onGuildMemberRemove(GuildMemberRemoveEvent event) {
        activityTracker.trackMembership(event.getGuild(), event.getUser(), System.currentTimeMillis(), false);
    }

    @Override
    public void onGuildReady(GuildReadyEvent event) {
        activityTracker.observeVoiceStates(event.getGuild());
    }

    @Override
    public void onGuildAvailable(GuildAvailableEvent event) {
        activityTracker.observeVoiceStates(event.getGuild());
    }

    @Override
    public void onGuildJoin(GuildJoinEvent event) {
        activityTracker.observeVoiceStates(event.getGuild());
    }

    @Override
    public void onGuildUnavailable(GuildUnavailableEvent event) {
        activityTracker.endVoiceObservation(event.getGuild().getIdLong());
    }

    @Override
    public void onGuildLeave(GuildLeaveEvent event) {
        activityTracker.endVoiceObservation(event.getGuild().getIdLong());
    }

    @Override
    public void onSessionDisconnect(SessionDisconnectEvent event) {
        activityTracker.endVoiceObservation(null);
    }

    @Override
    public void onSessionResume(SessionResumeEvent event) {
        event.getJDA().getGuilds().forEach(activityTracker::observeVoiceStates);
    }

    @Override
    public void onSessionRecreate(SessionRecreateEvent event) {
        event.getJDA().getGuilds().forEach(activityTracker::observeVoiceStates);
    }

    @Override
    public void close() {
        activityTracker.close();
    }
}

