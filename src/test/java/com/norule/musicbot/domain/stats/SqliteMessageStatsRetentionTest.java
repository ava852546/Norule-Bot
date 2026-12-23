package com.norule.musicbot.domain.stats;

import com.norule.musicbot.domain.stats.MessageStatsRepository.Update;
import com.norule.musicbot.storage.sqlite.SqliteDatabase;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SqliteMessageStatsRetentionTest {
    @TempDir Path directory;

    @Test
    void expiresOnlyVoiceKeysOlderThan72HoursAndPreservesTotals() throws SQLException {
        Path path = directory.resolve("retention.db");
        var stats = new SqliteMessageStatsRepository(path, true);
        long now = System.currentTimeMillis() + 120_000;
        long cutoff = now - Duration.ofHours(72).toMillis();
        stats.recordEvents(interval(cutoff - 1));
        stats.recordEvents(interval(cutoff));
        stats.recordEvents(interval(now));
        stats.recordEvents(List.of(Update.message(7, 9, 500, 101)));
        stats.replayEvents(now);

        assertEquals(4, scalar(path, "SELECT count(*) FROM processed_voice_intervals_v1"));
        assertEquals(cutoff, scalar(path, "SELECT min(end_ms) FROM processed_voice_intervals_v1"));
        stats.recordEvents(interval(cutoff));
        stats.recordEvents(interval(now));
        stats.replayEvents(now + 1);
        assertEquals(4, scalar(path, "SELECT count(*) FROM processed_voice_intervals_v1"));
        stats.replayEvents(now + Duration.ofHours(1).toMillis());
        assertEquals(2, scalar(path, "SELECT count(*) FROM processed_voice_intervals_v1"));
        assertEquals(180, stats.getVoiceSeconds(7, 9));
        assertEquals(180_000, scalar(path, "SELECT sum(quantity) FROM guild_activity_hourly WHERE kind = 2"));
        assertEquals(1, scalar(path, "SELECT count(*) FROM processed_messages"));
    }

    @Test
    void waitsForAllPendingBatchesBeforePruningAfterRestart() throws SQLException {
        Path path = directory.resolve("backlog.db");
        var original = new SqliteMessageStatsRepository(path, true);
        for (int batch = 0; batch < 7; batch++) {
            original.recordEvents(interval(120_000));
        }
        var recovered = new SqliteMessageStatsRepository(path, true);
        long now = System.currentTimeMillis() + 120_000;
        recovered.replayEvents(now);
        assertEquals(2, scalar(path, "SELECT count(*) FROM processed_voice_intervals_v1"));
        recovered.replayEvents(now + 150);
        assertEquals(0, scalar(path, "SELECT count(*) FROM processed_voice_intervals_v1"));
        assertEquals(60, recovered.getVoiceSeconds(7, 9));
        assertEquals(60_000, scalar(path, "SELECT sum(quantity) FROM guild_activity_hourly WHERE kind = 2"));
    }

    @Test
    void advancesThroughFullPagesEvenWhenTheFirstPageHasNothingToDelete() throws SQLException {
        Path path = directory.resolve("pages.db");
        var stats = new SqliteMessageStatsRepository(path, true);
        long now = System.currentTimeMillis() + 120_000;
        new SqliteDatabase(path).initializeSchema("""
                WITH RECURSIVE ids(i) AS (VALUES(1) UNION ALL SELECT i+1 FROM ids WHERE i < 8193)
                INSERT INTO processed_voice_intervals_v1
                SELECT 1, 7, i, 500, 1000, CASE WHEN i <= 4096 THEN %d ELSE 2000 END FROM ids
                """.formatted(now));
        stats.replayEvents(now);
        assertEquals(8193, scalar(path, "SELECT count(*) FROM processed_voice_intervals_v1"));
        stats.replayEvents(now + 150);
        assertEquals(4097, scalar(path, "SELECT count(*) FROM processed_voice_intervals_v1"));
        stats.replayEvents(now + 300);
        assertEquals(4096, scalar(path, "SELECT count(*) FROM processed_voice_intervals_v1"));
        assertEquals(now, scalar(path, "SELECT min(end_ms) FROM processed_voice_intervals_v1"));
    }

    private static List<Update> interval(long end) {
        return List.of(Update.voice(7, 9, 500, end - 60_000, end),
                Update.activityVoice(7, 9, 500, end - 60_000, end));
    }

    private static long scalar(Path path, String sql) throws SQLException {
        try (var connection = new SqliteDatabase(path).open();
             var statement = connection.createStatement();
             var rows = statement.executeQuery(sql)) {
            assertTrue(rows.next());
            return rows.getLong(1);
        }
    }
}
