package com.norule.musicbot.storage.sqlite;

import com.norule.musicbot.storage.sqlite.SqliteDatabase.Priority;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;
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
}
