package com.norule.musicbot.storage.sqlite;

import com.norule.musicbot.storage.sqlite.SqliteDatabase.Priority;
import com.norule.musicbot.storage.sqlite.SqliteDatabase.Work;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.sqlite.SQLiteException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;

final class SqliteWriteCoordinator {
    private static final Logger LOG = LoggerFactory.getLogger(SqliteWriteCoordinator.class);
    private static final int CAPACITY = 10_000;
    private static final long[] RETRY_MS = {100, 250, 500, 1_000, 2_000};
    private static final long MAX_PRIORITY_AGE = TimeUnit.SECONDS.toNanos(2);
    private static final long IDLE_TIMEOUT = TimeUnit.SECONDS.toNanos(30);
    private static final long REPORT_INTERVAL = TimeUnit.MINUTES.toNanos(1);

    private final Path path;
    private final String jdbcUrl;
    private final Object queueLock = new Object();
    private final Map<String, ArrayDeque<Job<?>>> lanes = new LinkedHashMap<>();
    private final LongAdder queued = new LongAdder();
    private final LongAdder committed = new LongAdder();
    private final LongAdder retried = new LongAdder();
    private final LongAdder failed = new LongAdder();
    private final LongAdder rejected = new LongAdder();
    private final LongAdder dropped = new LongAdder();
    private final LongAdder busy = new LongAdder();
    private final LongAdder transactionMs = new LongAdder();
    private final LongAdder endToEndMs = new LongAdder();
    private final LongAdder interrupted = new LongAdder();
    private final com.norule.musicbot.domain.monitoring.LatencyHistogram queueWait = new com.norule.musicbot.domain.monitoring.LatencyHistogram();
    private final com.norule.musicbot.domain.monitoring.LatencyHistogram transactionTime = new com.norule.musicbot.domain.monitoring.LatencyHistogram();
    private volatile Thread worker;
    private volatile boolean initialized;
    private boolean accepting = true;
    private int depth;
    private long nextReport;
    private int pressureLevel;
    private long nextBusyWarning;
    private long nextSlowWarning;
    private boolean busyReported;
    private boolean slowReported;
    private final Map<Priority, Long> lastRejection = new EnumMap<>(Priority.class);
    private final Map<String, Long> lastFailure = new LinkedHashMap<>();
    private final Map<String, SqliteWriteJournal> journals = new java.util.concurrent.ConcurrentHashMap<>();

    SqliteWriteCoordinator(Path path) {
        this.path = path;
        this.jdbcUrl = "jdbc:sqlite:" + path;
    }

    Path path() {
        return path;
    }

    Connection openRead() throws SQLException {
        if (!initialized) {
            initialize();
        }
        return connect(true);
    }

    private synchronized void initialize() throws SQLException {
        if (initialized) {
            return;
        }
        try (var connection = connect(false);
             var statement = connection.createStatement();
             var mode = statement.executeQuery("PRAGMA journal_mode=WAL")) {
            if (!mode.next() || !"wal".equalsIgnoreCase(mode.getString(1))) {
                throw new SQLException("SQLite database did not enter WAL mode");
            }
        }
        initialized = true;
    }

    private Connection connect(boolean readOnly) throws SQLException {
        var connection = DriverManager.getConnection(jdbcUrl);
        try (var setup = connection.createStatement()) {
            setup.execute(readOnly ? "PRAGMA busy_timeout=5000" : "PRAGMA busy_timeout=250");
            setup.execute("PRAGMA synchronous=FULL");
            setup.execute("PRAGMA foreign_keys=ON");
            setup.execute("PRAGMA wal_autocheckpoint=1000");
            if (readOnly) {
                setup.execute("PRAGMA query_only=ON");
            }
            return connection;
        } catch (SQLException failure) {
            try {
                connection.close();
            } catch (SQLException closing) {
                failure.addSuppressed(closing);
            }
            throw failure;
        }
    }

    <T> CompletableFuture<T> submit(String feature, String operation, Priority priority, Work<T> work) {
        if (Thread.currentThread() == worker) {
            throw new IllegalStateException("SQLite write work cannot enqueue another write on the same database");
        }
        synchronized (queueLock) {
            int limit = switch (priority) {
                case CRITICAL -> CAPACITY;
                case HIGH -> 9_500;
                case NORMAL -> 7_000;
                case LOW -> 1_000;
            };
            if (!accepting || depth >= limit) {
                rejected.increment();
                if (priority == Priority.LOW) {
                    dropped.increment();
                }
                long now = System.nanoTime();
                Long previous = lastRejection.get(priority);
                if (previous == null || now - previous >= REPORT_INTERVAL) {
                    lastRejection.put(priority, now);
                    LOG.error("event={} feature={} operation={} priority={} accepting={} DB_WRITE_QUEUE_DEPTH={} "
                                    + "DB_WRITE_QUEUE_REJECTED={} DB_WRITE_DROPPED={}",
                            priority == Priority.LOW ? "DB_WRITE_DROPPED" : "DB_WRITE_QUEUE_REJECTED",
                            feature, operation, priority, accepting, depth, rejected.sum(), dropped.sum());
                }
                return CompletableFuture.failedFuture(new SqliteDatabase.WriteAdmissionException(accepting));
            }
            var job = new Job<>(feature, operation, priority, work);
            lanes.computeIfAbsent(feature, ignored -> new ArrayDeque<>()).add(job);
            queued.increment();
            depth++;
            if (worker == null) {
                worker = Thread.ofPlatform().daemon().name("sqlite-writer-" + path.getFileName()).start(this::run);
            }
            queueLock.notifyAll();
            return job.result;
        }
    }

    private void run() {
        try {
            for (Job<?> job; (job = nextJob()) != null; ) {
                run(job);
                report(false);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            synchronized (queueLock) {
                if (Thread.currentThread() == worker) {
                    worker = null;
                }
                queueLock.notifyAll();
            }
        }
    }

    private Job<?> nextJob() throws InterruptedException {
        synchronized (queueLock) {
            long idleDeadline = System.nanoTime() + IDLE_TIMEOUT;
            while (true) {
                long now = System.nanoTime();
                long wait = depth == 0 ? idleDeadline - now : IDLE_TIMEOUT;
                Job<?> next = null;
                for (var lane : lanes.values()) {
                    var head = lane.getFirst();
                    if (head.readyAt > now) {
                        wait = Math.min(wait, head.readyAt - now);
                    } else if (next == null || earlier(head, next, now)) {
                        next = head;
                    }
                }
                if (next != null) {
                    return next;
                }
                if (depth == 0 && (!accepting || wait <= 0)) {
                    worker = null;
                    return null;
                }
                TimeUnit.NANOSECONDS.timedWait(queueLock, wait);
            }
        }
    }

    private static boolean earlier(Job<?> candidate, Job<?> current, long now) {
        int candidatePriority = candidate.readyAt + MAX_PRIORITY_AGE <= now ? -1 : candidate.priority.ordinal();
        int currentPriority = current.readyAt + MAX_PRIORITY_AGE <= now ? -1 : current.priority.ordinal();
        return candidatePriority < currentPriority
                || (candidatePriority == currentPriority && candidate.queuedAt < current.queuedAt);
    }

    private <T> void run(Job<T> job) {
        long started = System.nanoTime();
        if (++job.attempt == 1) {
            job.queueWaitMs = elapsedMs(started, job.queuedAt);
            queueWait.record(job.queueWaitMs);
        }
        T result;
        try {
            initialize();
            result = transaction(job.work);
        } catch (SQLException | RuntimeException | Error failure) {
            int code = errorCode(failure);
            boolean contention = (code & 0xff) == 5;
            if (contention) {
                busy.increment();
            }
            boolean retryable = failure instanceof SQLException && contention && failure.getSuppressed().length == 0;
            if (retryable && job.attempt <= RETRY_MS.length) {
                long backoff = RETRY_MS[job.attempt - 1];
                long delay = backoff + ThreadLocalRandom.current().nextLong(backoff / 4 + 1);
                job.readyAt = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(delay);
                retried.increment();
                long now = System.nanoTime();
                if (!busyReported || now - nextBusyWarning >= 0) {
                    busyReported = true;
                    nextBusyWarning = now + REPORT_INTERVAL;
                    LOG.warn("event=DB_WRITE_RETRY reason=SQLITE_BUSY feature={} operation={} attempt={} "
                                    + "DB_WRITE_RETRY={} DB_BUSY_COUNT={} DB_WRITE_QUEUE_DEPTH={}",
                            job.feature, job.operation, job.attempt, retried.sum(), busy.sum(), queueDepth());
                }
                return;
            }
            failed.increment();
            remove(job);
            logFailure(job, code, retryable, failure, elapsedMs(System.nanoTime(), started));
            job.result.completeExceptionally(failure);
            return;
        } finally {
            long now = System.nanoTime();
            long duration = elapsedMs(now, started);
            transactionMs.add(duration);
            transactionTime.record(duration);
            if (duration >= 2_000 && (!slowReported || now - nextSlowWarning >= 0)) {
                slowReported = true;
                nextSlowWarning = now + REPORT_INTERVAL;
                LOG.warn("event=DB_WRITE_SLOW feature={} operation={} transactionMs={} queueWaitMs={}",
                        job.feature, job.operation, duration, job.queueWaitMs);
            }
        }
        committed.increment();
        endToEndMs.add(elapsedMs(System.nanoTime(), job.queuedAt));
        remove(job);
        job.result.complete(result);
    }

    private <T> T transaction(Work<T> work) throws SQLException {
        T result = null;
        boolean commitConfirmed = false;
        try (var connection = connect(false); var transaction = connection.createStatement()) {
            transaction.execute("BEGIN IMMEDIATE");
            try {
                result = work.run(connection);
                transaction.execute("COMMIT");
                commitConfirmed = true;
            } catch (SQLException | RuntimeException | Error failure) {
                try {
                    transaction.execute("ROLLBACK");
                } catch (SQLException rollback) {
                    failure.addSuppressed(rollback);
                }
                throw failure;
            }
        } catch (SQLException failure) {
            if (!commitConfirmed) {
                throw failure;
            }
            LOG.error("event=DB_CONNECTION_CLOSE_FAILED errorCode={}", errorCode(failure));
        }
        return result;
    }

    private void remove(Job<?> job) {
        synchronized (queueLock) {
            var lane = lanes.get(job.feature);
            lane.removeFirst();
            if (lane.isEmpty()) {
                lanes.remove(job.feature);
            }
            depth--;
        }
    }

    static int errorCode(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLiteException sqlite) {
                return sqlite.getResultCode().code;
            }
            if (cause instanceof SQLException sql && sql.getErrorCode() != 0) {
                return sql.getErrorCode();
            }
        }
        return 0;
    }

    private void logFailure(Job<?> job, int code, boolean retryable, Throwable failure, long duration) {
        // JDBC messages can contain SQL and application data. Log the classified result rather than the message.
        long now = System.nanoTime();
        boolean duplicate = failure.getSuppressed().length == 0 && (code == 1555 || code == 2067)
                && (("short-url".equals(job.feature) && "insert".equals(job.operation))
                || ("media".equals(job.feature) && "saveIfAbsent".equals(job.operation)));
        String key = job.feature + ":" + code + ":" + duplicate;
        Long previous = lastFailure.get(key);
        if (previous == null || now - previous >= REPORT_INTERVAL) {
            lastFailure.put(key, now);
            var level = duplicate ? LOG.atDebug() : LOG.atError();
            level.log("event={} feature={} operation={} attempt={} queueWaitMs={} transactionMs={} "
                            + "errorCode={} retryable={} queueDepth={} DB_WRITE_FAILED={} rootCause={}",
                    duplicate ? "DB_DEDUPLICATED" : "DB_WRITE_FAILED",
                    job.feature, job.operation, job.attempt, job.queueWaitMs, duration,
                    code, retryable, queueDepth(), failed.sum(), failure.getClass().getSimpleName());
        }
    }

    private void report(boolean closing) {
        long now = System.nanoTime();
        int currentDepth = queueDepth();
        int pressure = currentDepth >= 9_000 ? 2 : currentDepth >= 7_000 ? 1 : 0;
        if (!closing && pressure > pressureLevel && now < nextReport) {
            LOG.warn("event=DB_WRITE_QUEUE_PRESSURE DB_WRITE_QUEUE_DEPTH={} capacity={}", currentDepth, CAPACITY);
        }
        pressureLevel = pressure;
        if (!closing && now < nextReport) {
            return;
        }
        nextReport = now + REPORT_INTERVAL;
        long age;
        synchronized (queueLock) {
            age = lanes.values().stream().mapToLong(lane -> elapsedMs(now, lane.getFirst().queuedAt)).max().orElse(0);
        }
        if (!closing && (pressure > 0 || age >= 5_000)) {
            LOG.warn("event=DB_WRITE_QUEUE_PRESSURE DB_WRITE_QUEUE_DEPTH={} DB_WRITE_QUEUE_AGE_MS={} capacity={}",
                    currentDepth, age, CAPACITY);
        }
        Path wal = path.resolveSibling(path.getFileName() + "-wal");
        long walBytes = 0;
        try {
            if (Files.exists(wal)) walBytes = Files.size(wal);
        } catch (IOException unavailable) {
            walBytes = -1;
        }
        LOG.debug("event=DB_WRITE_METRICS database={} DB_WRITE_QUEUED={} DB_WRITE_COMMITTED={} DB_WRITE_RETRY={} "
                        + "DB_WRITE_FAILED={} DB_WRITE_QUEUE_DEPTH={} DB_WRITE_QUEUE_AGE_MS={} DB_WRITE_QUEUE_REJECTED={} "
                        + "DB_WRITE_DROPPED={} DB_WRITE_LATENCY_TOTAL_MS={} DB_TRANSACTION_LATENCY_TOTAL_MS={} "
                        + "DB_BUSY_COUNT={} DB_WAL_SIZE={}",
                path.getFileName(), queued.sum(), committed.sum(), retried.sum(), failed.sum(), currentDepth, age,
                rejected.sum(), dropped.sum(), endToEndMs.sum(), transactionMs.sum(), busy.sum(), walBytes);
    }

    private int queueDepth() {
        synchronized (queueLock) {
            return depth;
        }
    }

    void recordInterruptedWait() { interrupted.increment(); }

    SqliteWriteJournal openJournal(String feature) {
        var journal = new SqliteWriteJournal(path, feature);
        journals.put(feature, journal);
        return journal;
    }

    SqliteDatabase.Metrics metrics() {
        return new SqliteDatabase.Metrics(path.getFileName().toString(), initialized, queueDepth(), committed.sum(),
                failed.sum(), busy.sum(), interrupted.sum(), queueWait.sample(), transactionTime.sample(),
                fileSize(path), fileSize(path.resolveSibling(path.getFileName() + "-wal")),
                journals.values().stream().map(SqliteWriteJournal::metrics).toList());
    }

    private static long fileSize(Path file) {
        try {
            return java.nio.file.Files.size(file);
        } catch (java.nio.file.NoSuchFileException absent) {
            return 0;
        } catch (java.io.IOException unavailable) {
            return -1;
        }
    }

    void stopAdmission() {
        synchronized (queueLock) {
            accepting = false;
            queueLock.notifyAll();
        }
    }

    void drain(long deadline) {
        synchronized (queueLock) {
            while (worker != null) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    break;
                }
                try {
                    TimeUnit.NANOSECONDS.timedWait(queueLock, remaining);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        report(true);
        if (queueDepth() != 0) {
            LOG.error("event=DB_WRITE_SHUTDOWN_TIMEOUT database={} inMemoryPending={}", path.getFileName(), queueDepth());
        }
    }

    private static long elapsedMs(long end, long start) {
        return TimeUnit.NANOSECONDS.toMillis(end - start);
    }

    private static final class Job<T> {
        private final String feature;
        private final String operation;
        private final Priority priority;
        private final Work<T> work;
        private final CompletableFuture<T> result = new CompletableFuture<>();
        private final long queuedAt = System.nanoTime();
        private long readyAt = queuedAt;
        private long queueWaitMs;
        private int attempt;

        private Job(String feature, String operation, Priority priority, Work<T> work) {
            this.feature = feature;
            this.operation = operation;
            this.priority = priority;
            this.work = work;
        }
    }
}
