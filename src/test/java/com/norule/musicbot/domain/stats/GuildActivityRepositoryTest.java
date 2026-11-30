package com.norule.musicbot.domain.stats;

import com.norule.musicbot.service.stats.GuildActivityService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class GuildActivityRepositoryTest {
    @TempDir Path temp;

    @Test
    void combinesLegacyAndCurrentActivityWithoutDoubleCountingAndSplitsVoiceAtMidnight() {
        Path file = temp.resolve("stats.db");
        var stats = new SqliteMessageStatsRepository(file);
        Instant firstDay = Instant.parse("2026-06-01T00:00:00Z");
        Instant midnight = firstDay.plus(1, ChronoUnit.DAYS);
        long currentMessage = snowflake(midnight.plusSeconds(4));
        assertTrue(stats.incrementIfNewMessage(1, 5, snowflake(firstDay.plusSeconds(10))));
        assertTrue(stats.incrementIfNewMessage(1, 5, currentMessage, 10));
        assertFalse(stats.incrementIfNewMessage(1, 5, currentMessage, 10));
        stats.incrementIfNewMessage(2, 9, currentMessage + 1, 20);
        stats.incrementIfNewMessage(1, 8, snowflake(firstDay.minusSeconds(1)));

        var writer = new GuildActivityService(stats.activity());
        writer.trackVoice(1, 5, 11, midnight.minusSeconds(30).toEpochMilli(), midnight.plusSeconds(60).toEpochMilli());
        writer.trackVoice(1, 6, 11, midnight.plusSeconds(10).toEpochMilli(), midnight.plusSeconds(40).toEpochMilli());
        writer.trackMusic(1, 5L, midnight.plusSeconds(10).toEpochMilli());
        writer.trackMusic(1, null, midnight.plusSeconds(12).toEpochMilli());
        stats.incrementVoiceSeconds(1, 5, 90);

        var reopened = new SqliteMessageStatsRepository(file);
        var report = new GuildActivityService(reopened.activity()).report(1, 3, midnight.plus(1, ChronoUnit.DAYS));
        assertEquals(LocalDate.of(2026, 6, 1), report.days().getFirst().date());
        assertEquals(1, report.days().get(0).activity().activeMembers());
        assertEquals(30_000, report.days().get(0).activity().voiceMillis());
        assertEquals(2, report.days().get(1).activity().activeMembers());
        assertEquals(1, report.days().get(1).activity().messages());
        assertEquals(90_000, report.days().get(1).activity().voiceMillis());
        assertEquals(2, report.days().get(1).activity().musicPlays());
        assertEquals(0, report.days().getLast().activity().activeMembers());
        assertEquals(24, report.hours().size());
        assertEquals(2, report.hours().getFirst().activeMembers());
        assertEquals(2, report.hours().getFirst().messages());
        assertEquals(30_000, report.hours().getLast().voiceMillis());
        assertEquals(1, report.channels().getFirst().messages());
        assertEquals(120_000, report.channels().getLast().voiceMillis());
        assertEquals(2, report.channels().size());
        assertEquals(2, reopened.getMessageCount(1, 5));
        assertEquals(90, reopened.getVoiceSeconds(1, 5));
    }

    @Test
    void retentionUsesMatureJoinCohortsAndFirstDepartureOfEachStay() {
        var repository = new SqliteMessageStatsRepository(temp.resolve("stats.db")).activity();
        Instant now = Instant.parse("2026-06-30T12:00:00Z");
        long day = GuildActivityRepository.DAY_MILLIS;
        long end = now.toEpochMilli();
        long olderJoin = end - 35 * day;
        repository.recordMembership(1, 10, olderJoin, true);
        repository.recordMembership(1, 10, olderJoin, true);
        repository.recordMembership(1, 10, olderJoin + 7 * day, false);
        repository.recordMembership(1, 10, end - 10 * day, true);
        repository.recordMembership(1, 11, olderJoin, true);
        repository.recordMembership(1, 11, end - day, false);
        repository.recordMembership(1, 12, end - 6 * day, true);
        repository.recordMembership(1, 13, end - 1, false);
        repository.recordMembership(2, 10, olderJoin, true);

        var days = new GuildActivityService(repository).report(1, 90, now).days();
        var older = membershipOn(days, "2026-05-26");
        assertEquals(2, older.joined());
        assertEquals(2, older.eligible7());
        assertEquals(1, older.retained7());
        assertEquals(2, older.eligible30());
        assertEquals(1, older.retained30());
        var rejoin = membershipOn(days, "2026-06-20");
        assertEquals(1, rejoin.eligible7());
        assertEquals(1, rejoin.retained7());
        assertEquals(0, rejoin.eligible30());
        assertEquals(1, membershipOn(days, "2026-06-24").joined());
        assertEquals(0, membershipOn(days, "2026-06-24").eligible7());
        assertEquals(1, days.getLast().membership().left());
    }

    private static GuildActivityRepository.Membership membershipOn(List<GuildActivityService.Day> days, String date) {
        LocalDate target = LocalDate.parse(date);
        return days.stream().filter(day -> day.date().equals(target)).findFirst().orElseThrow().membership();
    }

    private static long snowflake(Instant timestamp) {
        return (timestamp.toEpochMilli() - 1_420_070_400_000L) << 22;
    }
}
