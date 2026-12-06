package com.norule.musicbot.storage.sqlite;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.norule.musicbot.storage.sqlite.SqliteDatabase.Priority;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class SqliteWriteCoordinatorTest {
    @TempDir Path directory;

    @Test
    void aliasesShareOneWriterAndEnforceReadOnlyConnections() throws Exception {
        var first = new SqliteDatabase(directory.resolve("db.sqlite"));
        first.initializeSchema("CREATE TABLE counts (value INTEGER NOT NULL)", "INSERT INTO counts VALUES (0)");
        var second = new SqliteDatabase(directory.resolve(".").resolve("db.sqlite"));
        var writes = new ArrayList<CompletableFuture<Integer>>();
        var active = new AtomicInteger();
        for (int index = 0; index < 300; index++) {
            var db = index % 2 == 0 ? first : second;
            var priority = index % 2 == 0 ? Priority.HIGH : Priority.NORMAL;
            writes.add(db.submit(priority.name(), "update", priority, connection -> {
                assertEquals(1, active.incrementAndGet());
                try (var statement = connection.createStatement()) {
                    return statement.executeUpdate("UPDATE counts SET value = value + 1");
                } finally {
                    active.decrementAndGet();
                }
            }));
        }
        CompletableFuture.allOf(writes.toArray(CompletableFuture[]::new)).get(15, TimeUnit.SECONDS);
        try (var read = first.open(); var statement = read.createStatement()) {
            assertThrows(SQLException.class, () -> statement.executeUpdate("UPDATE counts SET value = -1"));
            try (var result = statement.executeQuery("SELECT value FROM counts")) {
                assertTrue(result.next());
                assertEquals(300, result.getInt(1));
            }
            try (var result = statement.executeQuery("PRAGMA journal_mode")) {
                assertTrue(result.next());
                assertEquals("wal", result.getString(1));
            }
        }
    }

    @Test
    void debugDisabledStillLogsUnexpectedConstraintFailureAndCommitsOrdinaryWrites() throws Exception {
        var logger = (Logger) LoggerFactory.getLogger(SqliteWriteCoordinator.class);
        Level previous = logger.getLevel();
        var logs = new ListAppender<ILoggingEvent>();
        logs.start();
        logger.addAppender(logs);
        logger.setLevel(Level.INFO);
        var coordinator = new SqliteWriteCoordinator(directory.resolve("logs.sqlite"));
        try {
            coordinator.submit("leveling", "prepare", Priority.HIGH, connection -> {
                try (var statement = connection.createStatement()) {
                    statement.executeUpdate("CREATE TABLE sample (value INTEGER NOT NULL)");
                    return statement.executeUpdate("INSERT INTO sample VALUES (1)");
                }
            }).get(5, TimeUnit.SECONDS);
            var failed = coordinator.submit("leveling", "invalid", Priority.HIGH, connection -> {
                try (var statement = connection.createStatement()) {
                    return statement.executeUpdate("INSERT INTO sample VALUES (NULL)");
                }
            });
            assertThrows(ExecutionException.class, () -> failed.get(5, TimeUnit.SECONDS));
            coordinator.stopAdmission();
            coordinator.drain(System.nanoTime() + TimeUnit.SECONDS.toNanos(5));
            assertFalse(logs.list.stream().anyMatch(event -> event.getFormattedMessage().contains("event=DB_WRITE_METRICS")));
            assertTrue(logs.list.stream().anyMatch(event -> event.getLevel() == Level.ERROR
                    && event.getFormattedMessage().contains("event=DB_WRITE_FAILED")));
            logger.setLevel(Level.DEBUG);
            coordinator.drain(System.nanoTime() + TimeUnit.SECONDS.toNanos(5));
            assertTrue(logs.list.stream().anyMatch(event -> event.getLevel() == Level.DEBUG
                    && event.getFormattedMessage().contains("DB_WRITE_COMMITTED=1")));
        } finally {
            coordinator.stopAdmission();
            coordinator.drain(System.nanoTime() + TimeUnit.SECONDS.toNanos(5));
            logger.detachAppender(logs);
            logs.stop();
            logger.setLevel(previous);
        }
    }

    @Test
    void retriesExternalContentionAndRollsBackFailedTransaction() throws Exception {
        var path = directory.resolve("lock.sqlite");
        var db = new SqliteDatabase(path);
        db.initializeSchema("CREATE TABLE values_table (value INTEGER UNIQUE)");
        CompletableFuture<Integer> submitted;
        try (var external = DriverManager.getConnection("jdbc:sqlite:" + path);
             var lock = external.createStatement()) {
            lock.execute("BEGIN IMMEDIATE");
            submitted = db.submit("stats", "add", Priority.HIGH, connection -> {
                try (var statement = connection.createStatement()) {
                    return statement.executeUpdate("INSERT INTO values_table VALUES (1)");
                }
            });
            assertThrows(java.util.concurrent.TimeoutException.class, () -> submitted.get(500, TimeUnit.MILLISECONDS));
            lock.execute("COMMIT");
        }
        assertEquals(1, submitted.get(5, TimeUnit.SECONDS));
        var failed = db.submit("stats", "invalid", Priority.HIGH, connection -> {
            try (var statement = connection.createStatement()) {
                statement.executeUpdate("INSERT INTO values_table VALUES (2)");
                statement.executeUpdate("INSERT INTO values_table VALUES (1)");
                return null;
            }
        });
        assertInstanceOf(SQLException.class, assertThrows(ExecutionException.class,
                () -> failed.get(3, TimeUnit.SECONDS)).getCause());
        try (var read = db.open(); var statement = read.createStatement();
             var rows = statement.executeQuery("SELECT value FROM values_table")) {
            assertTrue(rows.next());
            assertEquals(1, rows.getInt(1));
            assertFalse(rows.next());
        }
    }

    @Test
    void lowPriorityFloodLeavesCapacityForCriticalWrites() throws Exception {
        var db = new SqliteDatabase(directory.resolve("pressure.db"));
        db.initializeSchema("CREATE TABLE settings (revision INTEGER)");
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var pending = new ArrayList<CompletableFuture<?>>();
        pending.add(db.submit("blocked", "wait", Priority.NORMAL, connection -> {
            started.countDown();
            try {
                if (!release.await(10, TimeUnit.SECONDS)) {
                    throw new SQLException("Test timed out waiting to release the writer");
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new SQLException(interrupted);
            }
            return null;
        }));
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS));
            for (int index = 1; index < 1_000; index++) {
                pending.add(db.submit("diagnostics", "save", Priority.LOW, connection -> null));
            }
            var overflow = db.submit("diagnostics", "save", Priority.LOW, connection -> fail("Unexpectedly admitted"));
            assertInstanceOf(SQLException.class, assertThrows(ExecutionException.class,
                    () -> overflow.get(1, TimeUnit.SECONDS)).getCause());
            pending.add(db.submit("settings", "save", Priority.CRITICAL, connection -> {
                try (var insert = connection.createStatement()) {
                    return insert.executeUpdate("INSERT INTO settings VALUES (1)");
                }
            }));
        } finally {
            release.countDown();
        }
        CompletableFuture.allOf(pending.toArray(CompletableFuture[]::new)).get(30, TimeUnit.SECONDS);
        try (var connection = db.open(); var statement = connection.createStatement();
             var rows = statement.executeQuery("SELECT revision FROM settings")) {
            assertTrue(rows.next());
            assertEquals(1, rows.getInt(1));
        }
    }
}
