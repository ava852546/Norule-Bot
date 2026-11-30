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
}

