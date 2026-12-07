package com.norule.musicbot.domain.music;

import com.sedmelluq.discord.lavaplayer.player.AudioPlayer;
import com.sedmelluq.discord.lavaplayer.player.AudioPlayerManager;
import com.sedmelluq.discord.lavaplayer.tools.FriendlyException;
import com.sedmelluq.discord.lavaplayer.track.AudioTrack;

import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

public class GuildMusicManager {
    private final AudioPlayer player;
    private final TrackScheduler scheduler;
    private final AudioPlayerSendHandler sendHandler;
    private final BooleanSupplier connectedChecker;
    private final Consumer<AudioPlayerSendHandler> detachHandler;

    public GuildMusicManager(AudioPlayerManager manager,
                             Runnable stateListener,
                             Consumer<AudioTrack> queueExhaustedListener,
                             Consumer<AudioTrack> trackStartListener,
                             Consumer<AudioTrack> trackEndListener,
                             BiConsumer<AudioTrack, FriendlyException> trackExceptionListener,
                             BiConsumer<AudioTrack, Long> trackStuckListener,
                             BooleanSupplier connectedChecker) {
        this(manager, stateListener, queueExhaustedListener, trackStartListener, trackEndListener,
                trackExceptionListener, trackStuckListener, connectedChecker, ignored -> {});
    }

    GuildMusicManager(AudioPlayerManager manager, Runnable stateListener,
                      Consumer<AudioTrack> queueExhaustedListener, Consumer<AudioTrack> trackStartListener,
                      Consumer<AudioTrack> trackEndListener, BiConsumer<AudioTrack, FriendlyException> trackExceptionListener,
                      BiConsumer<AudioTrack, Long> trackStuckListener, BooleanSupplier connectedChecker,
                      Consumer<AudioPlayerSendHandler> detachHandler) {
        this.detachHandler = detachHandler;
        this.player = manager.createPlayer();
        this.scheduler = new TrackScheduler(player);
        this.scheduler.setStateListener(stateListener);
        this.scheduler.setQueueExhaustedListener(queueExhaustedListener);
        this.scheduler.setTrackStartListener(trackStartListener);
        this.scheduler.setTrackEndListener(trackEndListener);
        this.scheduler.setTrackExceptionListener(trackExceptionListener);
        this.scheduler.setTrackStuckListener(trackStuckListener);
        this.sendHandler = new AudioPlayerSendHandler(player, scheduler);
        this.connectedChecker = connectedChecker == null ? () -> true : connectedChecker;
        player.addListener(scheduler);
    }

    void stopAndClose() {
        scheduler.quiesce();
        try {
            player.stopTrack();
        } finally {
            close();
        }
    }

    void close() {
        try {
            detachHandler.accept(sendHandler);
        } finally {
            player.removeListener(scheduler);
            scheduler.close();
            player.destroy();
        }
    }

    public AudioPlayer getPlayer() {
        return player;
    }

    public TrackScheduler getScheduler() {
        return scheduler;
    }

    public AudioPlayerSendHandler getSendHandler() {
        return sendHandler;
    }

    public boolean isConnected() {
        return connectedChecker.getAsBoolean();
    }
}



