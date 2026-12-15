package com.norule.musicbot.storage.sqlite;

import com.norule.musicbot.domain.stats.MessageStatsRepository.Update;
import com.norule.musicbot.domain.stats.SqliteMessageStatsRepository;
import com.norule.musicbot.domain.leveling.LevelRepository.Award;
import com.norule.musicbot.domain.leveling.LevelRepository.Source;
import com.norule.musicbot.domain.leveling.LevelSettings;
import com.norule.musicbot.service.leveling.LevelingService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class SqliteJournalRecoveryTest {
    @TempDir Path directory;

    @Test
    void distinguishesStartupRecoveryFromNewBatchesAndDeduplicatedEvents() {
        Path path = directory.resolve("journal-metrics.db");
        new SqliteMessageStatsRepository(path, true).recordEvents(sampleEvents());
        var reopened = new SqliteMessageStatsRepository(path, true);
        reopened.recordEvents(sampleEvents());
        assertEquals(2, statsMetrics().DB_JOURNAL_PENDING());
        reopened.replayEvents();
        assertEquals(new SqliteWriteJournal.Metrics("stats", 0, 1, 1, 3), statsMetrics());
        reopened.replayEvents();
        assertEquals(new SqliteWriteJournal.Metrics("stats", 0, 1, 1, 3), statsMetrics());
    }

    private SqliteWriteJournal.Metrics statsMetrics() {
        return SqliteDatabase.metrics().stream().filter(db -> db.name().equals("journal-metrics.db"))
                .flatMap(db -> db.journals().stream()).findFirst().orElseThrow();
    }

    @Test
    void durableStatsSurviveExternalLockAndRemainIdempotentAfterReopening() throws Exception {
        Path path = directory.resolve("stats.db");
        var store = new SqliteMessageStatsRepository(path, true);
        try (var external = DriverManager.getConnection("jdbc:sqlite:" + path);
             var statement = external.createStatement()) {
            statement.execute("BEGIN IMMEDIATE");
            store.recordEvents(sampleEvents());
            store.replayEvents(); // Exhaust the finite coordinator retry while the external writer still holds the lock.
            assertEquals(0, store.getMessageCount(7, 9));
            assertEquals(0, store.getVoiceSeconds(7, 9));
            statement.execute("ROLLBACK");
        }
        var reopened = new SqliteMessageStatsRepository(path, true);
        reopened.replayEvents();
        assertEquals(1, reopened.getMessageCount(7, 9));
        assertEquals(120, reopened.getVoiceSeconds(7, 9));

        reopened.recordEvents(sampleEvents());
        reopened.replayEvents();
        assertEquals(1, reopened.getMessageCount(7, 9));
        assertEquals(120, reopened.getVoiceSeconds(7, 9));
    }

    @Test
    void canReplayAfterProcessTerminationBothBeforeAndAfterCommit() throws Exception {
        for (String boundary : List.of("before", "after")) {
            Path path = directory.resolve(boundary + ".db");
            Path ready = directory.resolve(boundary + ".ready");
            String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
            String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
            var child = new ProcessBuilder(java, "-cp", classpath, CrashProbe.class.getName(),
                    path.toString(), ready.toString(), boundary).redirectErrorStream(true)
                    .redirectOutput(directory.resolve(boundary + ".log").toFile()).start();
            try {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
                while (child.isAlive() && !Files.exists(ready) && System.nanoTime() < deadline) {
                    Thread.sleep(25);
                }
                assertTrue(Files.exists(ready), () -> "Child did not reach " + boundary + " commit");
            } finally {
                child.destroyForcibly();
                assertTrue(child.waitFor(5, TimeUnit.SECONDS));
            }
            var recovered = new SqliteMessageStatsRepository(path, true);
            assertEquals(boundary.equals("before") ? 0 : 1, recovered.getMessageCount(7, 9));
            recovered.replayEvents();
            assertEquals(1, recovered.getMessageCount(7, 9));
            assertEquals(120, recovered.getVoiceSeconds(7, 9));
        }
    }

    @Test
    void levelingRecoversAnAwardAndItsExistingOutboxOnlyOnce() throws Exception {
        var database = new SqliteDatabase(directory.resolve("xp.db"));
        var repository = new LevelingSqliteRepository(database);
        Instant at = Instant.parse("2026-12-06T09:00:00Z");
        long revision = repository.saveSettings(7, 10, 0, LevelSettings.DEFAULT.withEnabled(true), at).revision();
        var award = new Award(7, 9, 100, Source.TEXT, "text:101", at, LocalDate.of(2026, 12, 6),
                250, 10_000, 0, 0, null, revision);
        var journal = new SqliteLevelingEventJournal(database);
        journal.append(List.of(award), List.of());
        journal.append(List.of(award), List.of());
        try (var leveling = new LevelingService(repository, Clock.fixed(at, ZoneOffset.UTC), guild -> {},
                new SqliteLevelingEventJournal(database))) {
            assertEquals(250, leveling.rank(7, 9).profile().totalXp());
            assertEquals(1, repository.recentNotices(7).size());
        }
        assertEquals(0, new SqliteLevelingEventJournal(database).pending());
    }

    private static List<Update> sampleEvents() {
        return List.of(Update.message(7, 9, 100, 101), Update.voice(7, 9, 500, 1_000, 121_000),
                Update.activityVoice(7, 9, 500, 1_000, 121_000));
    }

    public static final class CrashProbe {
        public static void main(String[] args) throws Exception {
            Path database = Path.of(args[0]);
            var durable = new SqliteMessageStatsRepository(database, true);
            durable.recordEvents(sampleEvents());
            if (args[2].equals("after")) {
                new SqliteMessageStatsRepository(database).recordEvents(sampleEvents());
                signalAndWait(args[1]);
            } else {
                try (var connection = DriverManager.getConnection("jdbc:sqlite:" + database);
                     var statement = connection.createStatement()) {
                    statement.execute("BEGIN IMMEDIATE");
                    statement.executeUpdate("INSERT INTO processed_messages(message_id, guild_id, user_id) VALUES (101, 7, 9)");
                    signalAndWait(args[1]);
                }
            }
        }

        private static void signalAndWait(String ready) throws Exception {
            Files.writeString(Path.of(ready), "ready");
            Thread.sleep(TimeUnit.MINUTES.toMillis(1));
        }
    }
}
