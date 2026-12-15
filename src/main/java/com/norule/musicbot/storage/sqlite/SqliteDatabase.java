package com.norule.musicbot.storage.sqlite;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;

public final class SqliteDatabase {
    private static final Map<Path, SqliteWriteCoordinator> DATABASES = new ConcurrentHashMap<>();
    private final SqliteWriteCoordinator coordinator;

    public SqliteDatabase(Path dbFilePath) {
        this.coordinator = DATABASES.computeIfAbsent(databasePath(dbFilePath), SqliteWriteCoordinator::new);
    }

    private static Path databasePath(Path path) {
        try {
            Class.forName("org.sqlite.JDBC");
            Path absolute = path.toAbsolutePath().normalize();
            Path parent = Files.createDirectories(absolute.getParent()).toRealPath();
            Path resolved = parent.resolve(absolute.getFileName());
            return Files.exists(resolved) || Files.isSymbolicLink(resolved) ? resolved.toRealPath() : resolved;
        } catch (IOException | ClassNotFoundException failure) {
            throw new IllegalStateException("Failed to prepare SQLite database", failure);
        }
    }

    /** Opens a short-lived read connection. The caller closes it. */
    public Connection open() throws SQLException {
        return coordinator.openRead();
    }

    public Path path() {
        return coordinator.path();
    }

    public SqliteWriteJournal openJournal(String feature) {
        return coordinator.openJournal(feature);
    }

    public <T> T write(String feature, String operation, Priority priority, Work<T> work) throws SQLException {
        try {
            return submit(feature, operation, priority, work).get();
        } catch (InterruptedException interrupted) {
            coordinator.recordInterruptedWait();
            // Admission is final. A caller interrupted here cannot assume the transaction was cancelled.
            Thread.currentThread().interrupt();
            throw new SQLException("Interrupted while awaiting an admitted SQLite write", interrupted);
        } catch (ExecutionException failure) {
            if (failure.getCause() instanceof SQLException sql) {
                throw sql;
            }
            if (failure.getCause() instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (failure.getCause() instanceof Error error) {
                throw error;
            }
            throw new SQLException("SQLite write failed", failure.getCause());
        }
    }

    /** The work owns only SQL in this transaction. Run blocking completion callbacks elsewhere. */
    public <T> CompletableFuture<T> submit(String feature, String operation, Priority priority, Work<T> work) {
        return coordinator.submit(feature, operation, priority, work);
    }

    public void initializeSchema(String... statements) {
        try {
            write("schema", "initialize", Priority.CRITICAL, connection -> {
                try (Statement statement = connection.createStatement()) {
                    for (String sql : statements) {
                        if (sql != null && !sql.isBlank()) {
                            statement.execute(sql);
                        }
                    }
                }
                return null;
            });
        } catch (SQLException failure) {
            throw new IllegalStateException("Failed to initialize SQLite schema", failure);
        }
    }

    public static void shutdownAll(Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        var databases = java.util.List.copyOf(DATABASES.values());
        databases.forEach(SqliteWriteCoordinator::stopAdmission);
        databases.forEach(database -> database.drain(deadline));
    }

    public static java.util.List<Metrics> metrics() {
        return DATABASES.values().stream().map(SqliteWriteCoordinator::metrics)
                .sorted(java.util.Comparator.comparing(Metrics::name)).toList();
    }

    public record Metrics(String name, boolean initialized, int queueDepth, long committed, long failed, long busy,
                          long interrupted, com.norule.musicbot.domain.monitoring.LatencyHistogram.Sample queueWait,
                          com.norule.musicbot.domain.monitoring.LatencyHistogram.Sample transactionTime,
                          long bytes, long walBytes, java.util.List<SqliteWriteJournal.Metrics> journals) { }

    public enum Priority {
        CRITICAL, HIGH, NORMAL, LOW
    }

    public static final class WriteAdmissionException extends SQLException {
        private final boolean accepting;

        WriteAdmissionException(boolean accepting) {
            super("SQLite write admission rejected");
            this.accepting = accepting;
        }

        public boolean queueFull() {
            return accepting;
        }
    }

    @FunctionalInterface
    public interface Work<T> {
        T run(Connection connection) throws SQLException;
    }
}
