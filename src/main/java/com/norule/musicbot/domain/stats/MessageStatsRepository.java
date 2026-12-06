package com.norule.musicbot.domain.stats;

import java.util.List;

public interface MessageStatsRepository {
    boolean incrementIfNewMessage(long guildId, long userId, long messageId);

    default boolean incrementIfNewMessage(long guildId, long userId, long messageId, long channelId) {
        return incrementIfNewMessage(guildId, userId, messageId);
    }

    long getMessageCount(long guildId, long userId);

    List<UserMessageCount> getTopMessageCounts(long guildId, int limit);

    void incrementVoiceSeconds(long guildId, long userId, long seconds);

    long getVoiceSeconds(long guildId, long userId);

    List<UserVoiceTime> getTopVoiceSeconds(long guildId, int limit);
    GuildActivityRepository activity();

    default void recordEvents(List<Update> events) {
        for (Update event : events) {
            switch (event.kind()) {
                case MESSAGE -> incrementIfNewMessage(event.guildId(), event.userId(), event.messageId(), event.channelId());
                case VOICE -> incrementVoiceSeconds(event.guildId(), event.userId(), event.voiceSeconds());
                case ACTIVITY_VOICE -> activity().recordVoice(event.guildId(), event.userId(), event.channelId(),
                        event.startMillis(), event.endMillis());
                case JOIN, LEAVE -> activity().recordMembership(event.guildId(), event.userId(), event.startMillis(),
                        event.kind() == Kind.JOIN);
            }
        }
    }

    default void replayEvents() {}

    enum Kind { MESSAGE, VOICE, ACTIVITY_VOICE, JOIN, LEAVE }

    record Update(Kind kind, long guildId, long userId, long channelId, long messageId, long startMillis, long endMillis) {
        public static Update message(long guildId, long userId, long channelId, long messageId) {
            return new Update(Kind.MESSAGE, guildId, userId, channelId, messageId, 0, 0);
        }

        public static Update voice(long guildId, long userId, long channelId, long startMillis, long endMillis) {
            return new Update(Kind.VOICE, guildId, userId, channelId, 0, startMillis, endMillis);
        }

        public static Update activityVoice(long guildId, long userId, long channelId, long startMillis, long endMillis) {
            return new Update(Kind.ACTIVITY_VOICE, guildId, userId, channelId, 0, startMillis, endMillis);
        }

        public static Update membership(long guildId, long userId, long at, boolean joined) {
            return new Update(joined ? Kind.JOIN : Kind.LEAVE, guildId, userId, 0, 0, at, 0);
        }

        public long voiceSeconds() {
            return Math.max(0, endMillis - startMillis) / 1000;
        }
    }
}

