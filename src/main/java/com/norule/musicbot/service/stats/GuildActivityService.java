package com.norule.musicbot.service.stats;

import com.norule.musicbot.domain.stats.GuildActivityRepository;
import com.norule.musicbot.domain.stats.GuildActivityRepository.Activity;
import com.norule.musicbot.domain.stats.GuildActivityRepository.Channel;
import com.norule.musicbot.domain.stats.GuildActivityRepository.Membership;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.LongStream;

public final class GuildActivityService {
    public static final int MAX_DAYS = 90;

    private final GuildActivityRepository repository;

    public GuildActivityService(GuildActivityRepository repository) {
        this.repository = repository;
    }

    public void trackVoice(long guild, long user, long channel, long start, long end) {
        if (end > start) {
            repository.recordVoice(guild, user, channel, start, end);
        }
    }

    public void trackMusic(long guild, Long requester, long at) {
        repository.recordMusic(guild, requester == null ? 0 : requester, at);
    }

    public void trackMembership(long guild, long user, long at, boolean joined) {
        repository.recordMembership(guild, user, at, joined);
    }

    public Report report(long guildId, int days, Instant now) {
        if (days < 1 || days > MAX_DAYS) {
            throw new IllegalArgumentException("Invalid analytics period");
        }
        long endDay = now.atOffset(ZoneOffset.UTC).toLocalDate().toEpochDay() + 1;
        long firstDay = endDay - days;
        var snapshot = repository.read(guildId, firstDay, endDay, now.toEpochMilli());
        var daily = indexed(snapshot.days(), Activity::bucket);
        var membership = indexed(snapshot.membership(), Membership::day);
        var hours = indexed(snapshot.hours(), Activity::bucket);
        return new Report(
                LongStream.range(firstDay, endDay).mapToObj(day -> new Day(LocalDate.ofEpochDay(day),
                        daily.getOrDefault(day, emptyActivity(day)),
                        membership.getOrDefault(day, new Membership(day, 0, 0, 0, 0, 0, 0)))).toList(),
                LongStream.range(0, 24).mapToObj(hour -> hours.getOrDefault(hour, emptyActivity(hour))).toList(),
                List.copyOf(snapshot.channels()));
    }

    private static Activity emptyActivity(long bucket) {
        return new Activity(bucket, 0, 0, 0, 0);
    }

    private static <T> Map<Long, T> indexed(List<T> rows, Function<T, Long> key) {
        return rows.stream().collect(Collectors.toMap(key, Function.identity()));
    }

    public record Day(LocalDate date, Activity activity, Membership membership) {}

    public record Report(List<Day> days, List<Activity> hours, List<Channel> channels) {}
}
