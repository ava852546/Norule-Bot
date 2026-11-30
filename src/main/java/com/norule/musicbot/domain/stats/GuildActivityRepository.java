package com.norule.musicbot.domain.stats;

import java.util.List;

public interface GuildActivityRepository {
    long HOUR_MILLIS = 3_600_000L;
    long DAY_MILLIS = 24 * HOUR_MILLIS;

    void recordVoice(long guildId, long userId, long channelId, long startedAt, long endedAt);

    void recordMusic(long guildId, long requesterId, long playedAt);

    void recordMembership(long guildId, long userId, long at, boolean joined);

    Snapshot read(long guildId, long firstDay, long endDay, long observedAt);

    record Activity(long bucket, long activeMembers, long messages, long voiceMillis, long musicPlays) {}

    record Channel(long id, long messages, long voiceMillis) {}

    record Membership(long day, long joined, long left, long eligible7, long retained7, long eligible30, long retained30) {}

    record Snapshot(List<Activity> days, List<Activity> hours, List<Channel> channels, List<Membership> membership) {}
}
