package com.norule.musicbot.domain.music;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import com.norule.musicbot.storage.sqlite.SqliteDatabase;
import com.norule.musicbot.storage.sqlite.SqliteDatabase.Priority;
import com.sedmelluq.discord.lavaplayer.player.DefaultAudioPlayerManager;
import com.sedmelluq.discord.lavaplayer.tools.FriendlyException;
import com.sedmelluq.discord.lavaplayer.track.AudioTrackInfo;
import com.sedmelluq.discord.lavaplayer.track.BaseAudioTrack;
import com.sedmelluq.discord.lavaplayer.track.playback.LocalAudioTrackExecutor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class MusicDataPersistenceTest {
    @TempDir Path directory;

    @Test
    void playbackUpdateReturnsWhileTheSharedSqliteWriterIsBlocked() throws Exception {
        Path path = directory.resolve("music.db");
        var service = new MusicDataService(directory, null, null, null, path);
        service.getVolume(1);
        var db = new SqliteDatabase(path);
        try (var hold = holdWriter(db)) {
            var playback = new FutureTask<>(() -> {
                Thread.currentThread().interrupt();
                service.recordTrackStarted(1, entry("track"));
                service.recordTrackFinished(1, 75);
                return Thread.currentThread().isInterrupted();
            });
            Thread.ofVirtual().start(playback);
            assertTrue(playback.get(1, TimeUnit.SECONDS));
            assertEquals(1, service.getRecentHistory(1, 10).size());
            assertFalse(service.stopPersistence(Duration.ofMillis(50)));
        } finally {
            assertTrue(service.stopPersistence(Duration.ofSeconds(10)));
        }
        var restored = new MusicDataService(directory, null, null, null, path);
        assertEquals("track", restored.getRecentHistory(1, 10).getFirst().title());
        assertEquals(75, restored.getStats(1).todayPlaybackMillis());
        assertEquals(1, restored.getStats(1).topRequesterCount());
    }

    @Test
    void concurrentProducersRetainHistoryCountersAndGuildIsolationAcrossShutdown() throws Exception {
        Path path = directory.resolve("bulk.db");
        var service = new MusicDataService(directory, ignored -> 101, null, null, path);
        var db = new SqliteDatabase(path);
        for (int guild = 1; guild <= 500; guild++) service.getVolume(guild);

        try (var hold = holdWriter(db); var producers = Executors.newVirtualThreadPerTaskExecutor()) {
            var ready = new CountDownLatch(100);
            var start = new CountDownLatch(1);
            var requests = new ArrayList<CompletableFuture<Void>>();
            for (int index = 0; index < 100; index++) {
                int batch = index;
                requests.add(CompletableFuture.runAsync(() -> {
                    ready.countDown();
                    try {
                        awaitRelease(start);
                    } catch (SQLException failure) {
                        throw new AssertionError(failure);
                    }
                    service.recordTrackStarted(1, entry("common"));
                    service.recordTrackFinished(1, 7);
                    for (int guild = batch * 5 + 1; guild <= batch * 5 + 5; guild++) {
                        service.recordTrackStarted(guild, entry("guild-" + guild));
                    }
                }, producers));
            }
            try {
                assertTrue(ready.await(5, TimeUnit.SECONDS));
            } finally {
                start.countDown();
            }
            CompletableFuture.allOf(requests.toArray(CompletableFuture[]::new)).get(5, TimeUnit.SECONDS);
            service.setVolume(500, 37);
            service.reload(500);
            assertEquals(37, service.getVolume(500));
            service.release(500);
        } finally {
            assertTrue(service.stopPersistence(Duration.ofSeconds(30)));
        }
        var restored = new MusicDataService(directory, ignored -> 101, null, null, path);
        assertEquals(100, restored.getRecentHistory(1, 101).stream().filter(e -> e.title().equals("common")).count());
        assertEquals(101, restored.getStats(1).topRequesterCount());
        assertEquals(700, restored.getStats(1).todayPlaybackMillis());
        assertEquals(37, restored.getVolume(500));
        for (int guild = 2; guild <= 500; guild++) {
            assertEquals(List.of("guild-" + guild), restored.getRecentHistory(guild, 10).stream()
                    .map(MusicDataService.PlaybackEntry::title).toList());
        }
    }

    @Test
    void failedSnapshotRollsBackAllSqliteTablesAndNextRevisionRecovers() throws Exception {
        Path path = directory.resolve("rollback.db");
        var service = new MusicDataService(directory, null, null, null, path);
        var db = new SqliteDatabase(path);
        try {
            service.recordTrackStarted(1, entry("first"));
            service.savePlaylist(1, "saved", List.of(entry("first")), 7L, "listener");
            db.initializeSchema("""
                    CREATE TRIGGER refuse_stats BEFORE INSERT ON music_requester_stats
                    WHEN NEW.play_count > 1 BEGIN SELECT RAISE(ABORT, 'fixture'); END
                    """);
            service.recordTrackStarted(1, entry("second"));
            service.addPlaylistTrack(1, "saved", entry("second"), 7L);

            var beforeRecovery = new MusicDataService(directory, null, null, null, path);
            assertEquals(1, beforeRecovery.getRecentHistory(1, 10).size());
            assertEquals(1, beforeRecovery.getPlaylistTracks(1, "saved").size());
            assertEquals(1, beforeRecovery.getStats(1).topRequesterCount());
            db.initializeSchema("DROP TRIGGER refuse_stats");
            service.recordTrackStarted(1, entry("third"));
        } finally {
            assertTrue(service.stopPersistence(Duration.ofSeconds(10)));
        }
        var restored = new MusicDataService(directory, null, null, null, path);
        assertEquals(List.of("third", "second", "first"), restored.getRecentHistory(1, 10).stream()
                .map(MusicDataService.PlaybackEntry::title).toList());
        assertEquals(2, restored.getPlaylistTracks(1, "saved").size());
        assertEquals(3, restored.getStats(1).topRequesterCount());
    }

    @Test
    void sqliteAdmissionBackpressureRecoversWithoutBlockingThePlaybackProducer() throws Exception {
        Path path = directory.resolve("pressure.db");
        var service = new MusicDataService(directory, null, null, null, path);
        service.getVolume(1);
        var db = new SqliteDatabase(path);
        var backpressure = new CountDownLatch(1);
        var logger = (Logger) LoggerFactory.getLogger(MusicDataService.class);
        var observer = new AppenderBase<ILoggingEvent>() {
            @Override protected void append(ILoggingEvent event) {
                if (event.getFormattedMessage().startsWith("event=MUSIC_PERSISTENCE_BACKPRESSURE ")) backpressure.countDown();
            }
        };
        observer.start();
        logger.addAppender(observer);
        var queue = new ArrayList<CompletableFuture<Void>>();
        try (var hold = holdWriter(db)) {
            for (int i = 1; i < 7_000; i++) {
                queue.add(db.submit("pressure-fixture", "fill", Priority.NORMAL, connection -> null));
            }
            service.recordTrackStarted(1, entry("during pressure"));
            assertTrue(backpressure.await(5, TimeUnit.SECONDS));
            service.recordTrackFinished(1, 42);
        } finally {
            logger.detachAppender(observer);
            observer.stop();
            assertTrue(service.stopPersistence(Duration.ofSeconds(30)));
            CompletableFuture.allOf(queue.toArray(CompletableFuture[]::new)).get(30, TimeUnit.SECONDS);
        }
        var restored = new MusicDataService(directory, null, null, null, path);
        assertEquals(1, restored.getRecentHistory(1, 10).size());
        assertEquals(42, restored.getStats(1).todayPlaybackMillis());
    }

    @Test
    void consoleStopDrainsMusicBeforeTheSharedWriterInASeparateJvm() throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        var child = new ProcessBuilder(java, "-cp", classpath, GracefulShutdownProbe.class.getName(),
                directory.toString(), "stop").redirectErrorStream(true)
                .redirectOutput(directory.resolve("child.log").toFile()).start();
        try {
            awaitFile(directory.resolve("ready"));
            try (var command = child.outputWriter()) {
                command.write("stop\n");
            }
            awaitFile(directory.resolve("shutting-down"));
            assertTrue(child.isAlive());
            Files.createFile(directory.resolve("release"));
            assertTrue(child.waitFor(15, TimeUnit.SECONDS));
            assertEquals(0, child.exitValue());
            GracefulShutdownProbe.verify(directory);
        } finally {
            if (child.isAlive()) child.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"YouTube Companion failure", "YouTube Source failure", "Bilibili HTTP 403",
            "Bilibili HTTP 567", "retry exhausted"})
    void realLavaplayerFailureCanInterruptTheCallbackThatRecordsTheEnd(String failureMessage) throws Exception {
        Path path = directory.resolve("playback.db");
        var service = new MusicDataService(directory, null, null, null, path);
        service.getVolume(1);
        var audio = new DefaultAudioPlayerManager();
        var failed = new FixtureTrack("failed", failureMessage);
        var next = new FixtureTrack("next", null);
        var interruptObserved = new CompletableFuture<Boolean>();
        var ends = new AtomicInteger();
        var replaced = new CompletableFuture<Boolean>();
        var manager = new GuildMusicManager(audio, null, null,
                track -> service.recordTrackStarted(1, entry(track.getInfo().title)),
                track -> {
                    ends.incrementAndGet();
                    service.recordTrackFinished(1, 100);
                    if (track == failed) interruptObserved.complete(Thread.currentThread().isInterrupted());
                }, null, null, null);
        var scheduler = manager.getScheduler();
        scheduler.setTrackExceptionListener((track, failure) ->
                replaced.complete(scheduler.skipIfCurrent(track, scheduler.getPlaybackGeneration())));
        try (var hold = holdWriter(new SqliteDatabase(path))) {
            scheduler.queue(failed);
            scheduler.queue(next);
            failed.release.countDown();
            assertTrue(replaced.get(5, TimeUnit.SECONDS));
            assertTrue(interruptObserved.get(5, TimeUnit.SECONDS));
            assertSame(next, manager.getPlayer().getPlayingTrack());
            assertEquals(1, ends.get());
            manager.stopAndClose();
            assertEquals(2, ends.get());
        } finally {
            manager.close();
            audio.shutdown();
            assertTrue(service.stopPersistence(Duration.ofSeconds(10)));
        }
        var restored = new MusicDataService(directory, null, null, null, path);
        assertEquals(List.of("next", "failed"), restored.getRecentHistory(1, 10).stream()
                .map(MusicDataService.PlaybackEntry::title).toList());
        assertEquals(200, restored.getStats(1).todayPlaybackMillis());
    }

    @Test
    void batchPlaylistAddRespectsOwnerDuplicatesAndHundredTrackLimit() throws Exception {
        Path path = directory.resolve("batch.db");
        var service = new MusicDataService(directory, null, null, ignored -> 200, path);
        assertEquals(MusicDataService.PlaylistMutationStatus.SUCCESS,
                service.savePlaylist(1, "saved", List.of(entry("first")), 7L, "listener").status());
        var inputs = new ArrayList<MusicDataService.PlaybackEntry>();
        inputs.add(entry("first"));
        for (int i = 1; i <= 104; i++)
            inputs.add(entry("song-" + i));
        assertEquals(MusicDataService.PlaylistMutationStatus.NOT_OWNER,
                service.addPlaylistTracks(1, "saved", inputs, 8L).status());
        assertEquals(1, service.getPlaylistTracks(1, "saved").size());
        var result = service.addPlaylistTracks(1, "saved", inputs, 7L);
        assertEquals(99, result.batchAdded());
        assertEquals(1, result.batchSkipped());
        assertEquals(100, result.trackCount());
        var titles = service.getPlaylistTracks(1, "saved").stream().map(MusicDataService.PlaybackEntry::title).toList();
        assertTrue(titles.contains("song-99"));
        assertFalse(titles.contains("song-100"));
        var full = service.addPlaylistTracks(1, "saved", inputs, 7L);
        assertEquals(0, full.batchAdded());
        assertEquals(100, full.batchSkipped());
        assertEquals(MusicDataService.PlaylistMutationStatus.EMPTY,
                service.addPlaylistTracks(1, "saved", List.of(), 7L).status());
        assertTrue(service.stopPersistence(Duration.ofSeconds(10)));
        var restored = new MusicDataService(directory, null, null, ignored -> 200, path);
        assertEquals(titles,
                restored.getPlaylistTracks(1, "saved").stream().map(MusicDataService.PlaybackEntry::title).toList());
        assertTrue(restored.stopPersistence(Duration.ofSeconds(10)));
    }


    private static MusicDataService.PlaybackEntry entry(String title) {
        return new MusicDataService.PlaybackEntry(System.currentTimeMillis(), title, "artist", "fixture",
                "", "", 60_000, 7L, "listener");
    }

    private static void awaitFile(Path path) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (!Files.exists(path) && System.nanoTime() < deadline) Thread.sleep(25);
        if (!Files.exists(path)) throw new IllegalStateException("Fixture timed out waiting for " + path.getFileName());
    }

    public static final class GracefulShutdownProbe {
        public static void main(String[] args) throws Exception {
            Path dir = Path.of(args[0]);
            if ("verify".equals(args[1])) {
                verify(dir);
                return;
            }
            Path path = dir.resolve("shutdown.db");
            var music = new MusicDataService(dir, null, null, null, path);
            music.getVolume(1);
            music.getVolume(2);
            var db = new SqliteDatabase(path);
            var executing = new CountDownLatch(1);
            db.submit("shutdown-fixture", "holdWriter", Priority.NORMAL, connection -> {
                executing.countDown();
                try {
                    awaitFile(dir.resolve("release"));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new SQLException(interrupted);
                }
                return null;
            });
            if (!executing.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("Writer did not start");
            music.recordTrackStarted(1, entry("first"));
            music.recordTrackStarted(2, entry("second"));
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                try {
                    Files.createFile(dir.resolve("shutting-down"));
                    boolean drained = music.stopPersistence(Duration.ofSeconds(10));
                    SqliteDatabase.shutdownAll(Duration.ofSeconds(5));
                    if (drained) Files.createFile(dir.resolve("drained"));
                } catch (Exception failure) {
                    throw new IllegalStateException(failure);
                }
            }));
            Files.createFile(dir.resolve("ready"));
            if ("stop".equals(args[1]) && "stop".equals(new BufferedReader(new InputStreamReader(System.in)).readLine())) {
                System.exit(0);
            }
            new CountDownLatch(1).await();
        }

        private static void verify(Path dir) {
            assertTrue(Files.exists(dir.resolve("drained")));
            var music = new MusicDataService(dir, null, null, null, dir.resolve("shutdown.db"));
            assertEquals("first", music.getRecentHistory(1, 10).getFirst().title());
            assertEquals("second", music.getRecentHistory(2, 10).getFirst().title());
        }
    }

    private static WriterHold holdWriter(SqliteDatabase db) throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        CompletableFuture<Void> blocked = db.submit("test", "holdWriter", Priority.NORMAL, connection -> {
            entered.countDown();
            awaitRelease(release);
            return null;
        });
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        return new WriterHold(release, blocked);
    }

    private static void awaitRelease(CountDownLatch release) throws SQLException {
        try {
            if (!release.await(15, TimeUnit.SECONDS)) throw new SQLException("Test writer was not released");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new SQLException(interrupted);
        }
    }

    private record WriterHold(CountDownLatch release, CompletableFuture<Void> completed) implements AutoCloseable {
        @Override
        public void close() throws Exception {
            release.countDown();
            completed.get(5, TimeUnit.SECONDS);
        }
    }

    private static final class FixtureTrack extends BaseAudioTrack {
        private final CountDownLatch release = new CountDownLatch(1);
        private final String failure;

        private FixtureTrack(String name, String failure) {
            super(new AudioTrackInfo(name, "fixture", 60_000, name, false, ""));
            this.failure = failure;
        }

        @Override
        public void process(LocalAudioTrackExecutor executor) throws InterruptedException {
            if (release.await(10, TimeUnit.SECONDS) && failure != null) {
                throw new FriendlyException(failure, FriendlyException.Severity.COMMON, null);
            }
        }
    }
}
