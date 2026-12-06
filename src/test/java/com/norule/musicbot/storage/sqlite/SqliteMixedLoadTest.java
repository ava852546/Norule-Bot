package com.norule.musicbot.storage.sqlite;

import com.norule.musicbot.domain.music.MusicDiagnostics.Event;
import com.norule.musicbot.domain.stats.MessageStatsRepository.Update;
import com.norule.musicbot.domain.stats.SqliteMessageStatsRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SqliteMixedLoadTest {
    private static final int GUILDS = 521;
    @TempDir Path directory;

    @Test
    void mixedWritesAndReadsAtOneTwoAndFiveEventsPerGuild() throws Exception {
        Path path = directory.resolve("mixed-load.db");
        var db = new SqliteDatabase(path);
        var stats = new SqliteMessageStatsRepository(path);
        var settings = new GuildSettingsSqliteRepository(db);
        var diagnostics = new MusicDiagnosticsSqliteRepository(db);
        long[] batchLatency = new long[3];
        try (var workers = Executors.newFixedThreadPool(3)) {
            int offset = 0;
            long total = 0;
            for (int multiplier : new int[]{1, 2, 5}) {
                long firstMessage = total * GUILDS + 1;
                var statsWork = workers.submit(() -> {
                    var batch = new ArrayList<Update>(100);
                    for (int guild = 1; guild <= GUILDS; guild++) {
                        for (int event = 0; event < multiplier; event++) {
                            long message = firstMessage + (long) (guild - 1) * multiplier + event;
                            batch.add(Update.message(guild, guild, 1, message));
                            if (batch.size() == 100) {
                                stats.recordEvents(batch);
                                batch.clear();
                            }
                        }
                    }
                    if (!batch.isEmpty()) {
                        stats.recordEvents(batch);
                    }
                });
                var diagnosticWork = workers.submit(() -> {
                    for (int guild = 1; guild <= GUILDS; guild++) {
                        diagnostics.save(new Event(guild, "request", Instant.now(), null, null, "", "", "", ""));
                    }
                });
                int revision = multiplier;
                long start = System.nanoTime();
                var dashboardWork = workers.submit(() -> {
                    for (int guild = 1; guild <= GUILDS; guild += 10) {
                        settings.saveGuildPayload(guild, "revision: " + revision);
                        assertEquals("revision: " + revision, settings.findGuildPayload(guild));
                        stats.getMessageCount(guild, guild);
                    }
                });
                statsWork.get(30, TimeUnit.SECONDS);
                diagnosticWork.get(30, TimeUnit.SECONDS);
                dashboardWork.get(30, TimeUnit.SECONDS);
                batchLatency[offset++] = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
                total += multiplier;
                for (int guild = 1; guild <= GUILDS; guild++) {
                    assertEquals(total, stats.getMessageCount(guild, guild));
                }
            }
        }
        System.out.println("SQLite mixed-load elapsed milliseconds (1x, 2x, 5x) = " + Arrays.toString(batchLatency));
    }
}
