package com.norule.musicbot.discord.bot.service.stats;

import com.norule.musicbot.domain.music.MusicDataService.PlaybackEntry;
import com.norule.musicbot.service.stats.GuildActivityService;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.middleman.AudioChannel;
import net.dv8tion.jda.api.events.guild.voice.GuildVoiceUpdateEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public final class GuildActivityEventTracker implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(GuildActivityEventTracker.class);
    private static final int MUSIC_QUEUE_SIZE = 256;

    private final GuildActivityService service;
    private final ConcurrentHashMap<VoiceMember, VoiceSession> voiceSessions = new ConcurrentHashMap<>();
    private final ArrayBlockingQueue<MusicPlay> musicPlays = new ArrayBlockingQueue<>(MUSIC_QUEUE_SIZE);
    private final AtomicBoolean musicQueueFull = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "guild-activity");
        thread.setDaemon(true);
        return thread;
    });

    public GuildActivityEventTracker(GuildActivityService service) {
        this.service = service;
        worker.scheduleWithFixedDelay(this::flushMusic, 1, 1, TimeUnit.SECONDS);
        worker.scheduleWithFixedDelay(() -> checkpointVoice(System.currentTimeMillis()), 1, 1, TimeUnit.MINUTES);
    }

    public void trackMusic(long guildId, PlaybackEntry entry) {
        if (!closed.get() && !musicPlays.offer(new MusicPlay(guildId, entry.requesterId(), entry.playedAtEpochMillis()))
                && musicQueueFull.compareAndSet(false, true)) {
            LOGGER.warn("Guild activity music queue is full");
        }
    }

    private void flushMusic() {
        musicQueueFull.set(false);
        for (int remaining = musicPlays.size(); remaining > 0; remaining--) {
            MusicPlay play = musicPlays.poll();
            try {
                service.trackMusic(play.guildId(), play.requesterId(), play.at());
            } catch (IllegalStateException e) {
                LOGGER.warn("Could not record guild music activity (guild {})", play.guildId());
                return;
            }
        }
    }

    public void trackMembership(Guild guild, User user, long at, boolean joined) {
        if (closed.get() || user.isBot()) {
            return;
        }
        try {
            service.trackMembership(guild.getIdLong(), user.getIdLong(), at, joined);
        } catch (IllegalStateException e) {
            LOGGER.warn("Could not record guild membership activity (guild {})", guild.getId());
        }
    }

    public void trackVoice(GuildVoiceUpdateEvent event) {
        if (closed.get() || event.getEntity().getUser().isBot()) {
            return;
        }
        VoiceMember member = new VoiceMember(event.getGuild().getIdLong(), event.getEntity().getIdLong());
        AudioChannel joined = event.getChannelJoined();
        long now = System.currentTimeMillis();
        voiceSessions.compute(member, (key, current) -> {
            if (current != null && joined != null && current.channelId() == joined.getIdLong()) {
                return current;
            }
            if (current != null && event.getChannelLeft() != null
                    && current.channelId() != event.getChannelLeft().getIdLong()) {
                return current;
            }
            if (current != null) {
                saveVoice(key, current, now);
            }
            return joined == null ? null : new VoiceSession(joined.getIdLong(), now);
        });
    }

    public void observeVoiceStates(Guild guild) {
        if (closed.get()) {
            return;
        }
        long now = System.currentTimeMillis();
        for (var state : guild.getVoiceStates()) {
            AudioChannel channel = state.getChannel();
            if (channel != null && !state.getMember().getUser().isBot()) {
                voiceSessions.putIfAbsent(new VoiceMember(guild.getIdLong(), state.getMember().getIdLong()),
                        new VoiceSession(channel.getIdLong(), now));
            }
        }
    }

    public void endVoiceObservation(Long guildId) {
        long now = System.currentTimeMillis();
        voiceSessions.forEach((member, ignored) -> {
            if (guildId == null || member.guildId() == guildId) {
                voiceSessions.computeIfPresent(member, (key, current) -> {
                    saveVoice(key, current, now);
                    return null;
                });
            }
        });
    }

    private void checkpointVoice(long now) {
        voiceSessions.forEach((member, ignored) -> voiceSessions.computeIfPresent(member, (key, current) -> {
            if (now > current.savedThrough() && saveVoice(key, current, now)) {
                return new VoiceSession(current.channelId(), now);
            }
            return current;
        }));
    }

    private boolean saveVoice(VoiceMember member, VoiceSession session, long now) {
        try {
            service.trackVoice(member.guildId(), member.userId(), session.channelId(), session.savedThrough(), now);
            return true;
        } catch (IllegalStateException e) {
            LOGGER.warn("Could not record guild voice activity (guild {})", member.guildId());
            return false;
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        worker.execute(() -> {
            flushMusic();
            endVoiceObservation(null);
        });
        worker.shutdown();
        try {
            if (!worker.awaitTermination(3, TimeUnit.SECONDS)) {
                worker.shutdownNow();
            }
        } catch (InterruptedException e) {
            worker.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    private record VoiceMember(long guildId, long userId) {}

    private record VoiceSession(long channelId, long savedThrough) {}

    private record MusicPlay(long guildId, Long requesterId, long at) {}
}
