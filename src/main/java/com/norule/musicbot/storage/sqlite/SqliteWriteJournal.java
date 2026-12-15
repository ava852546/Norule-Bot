package com.norule.musicbot.storage.sqlite;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.NavigableMap;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

/**
 * Stores ordered, immutable batches alongside the database. Appending and applying use different
 * locks so a database failure cannot prevent new batches from being persisted.
 */
public final class SqliteWriteJournal {
    private static final Logger LOG = LoggerFactory.getLogger(SqliteWriteJournal.class);
    private static final int MAX_PAYLOAD = 1024 * 1024;
    private static final int MAX_FILES = 16_384;
    private static final long MAX_BYTES = 256L * 1024 * 1024;
    private static final int VERSION = 1;
    private static final int HASH_BYTES = 32;
    private static final int HEADER = Integer.BYTES + Long.BYTES + HASH_BYTES;
    private static final String SUFFIX = ".pending";

    private final Path directory;
    private final String feature;
    private final Object filesLock = new Object();
    private final NavigableMap<Long, FileEntry> pending = new TreeMap<>();
    private long nextSequence;
    private long occupiedBytes;
    private int retainedFiles;
    private boolean directorySyncReported;
    private long nextFailureLog;
    private long nextReplay;
    private final long startupSequence;
    private long processed;
    private long replayed;
    private volatile Metrics metrics;
    private final java.util.concurrent.atomic.LongAdder deduplicated = new java.util.concurrent.atomic.LongAdder();
    private Long oldestObserved;
    private long oldestObservedAt;
    private long nextBacklogWarning;

    public SqliteWriteJournal(Path database, String feature) {
        this.directory = database.resolveSibling(database.getFileName() + "." + feature + "-journal");
        this.feature = feature;
        try {
            Files.createDirectories(directory);
            try (var files = Files.newDirectoryStream(directory)) {
                for (Path path : files) {
                    String name = path.getFileName().toString();
                    if (name.endsWith(".tmp") && sequence(name) > 0) {
                        Files.delete(path); // The append was never published.
                    } else if ((name.endsWith(SUFFIX) || name.endsWith(".failed")) && sequence(name) > 0) {
                        long sequence = sequence(name);
                        long size = Files.size(path);
                        nextSequence = Math.max(nextSequence, sequence);
                        occupiedBytes += size;
                        retainedFiles++;
                        if (name.endsWith(SUFFIX)) {
                            pending.put(sequence, new FileEntry(path, size));
                        }
                    }
                }
            }
        } catch (IOException failure) {
            throw new IllegalStateException("Could not open SQLite write journal for " + feature, failure);
        }
        startupSequence = nextSequence;
        publishMetrics();
        report("DB_RECOVERY_FOUND", pending.size());
    }

    public void append(byte[] payload) throws IOException {
        if (payload.length == 0 || payload.length > MAX_PAYLOAD) {
            throw new IOException("Invalid SQLite journal batch size");
        }
        int length = HEADER + payload.length;
        synchronized (filesLock) {
            if (retainedFiles >= MAX_FILES || occupiedBytes + length > MAX_BYTES) {
                throw new IOException("SQLite write journal is full");
            }
            long sequence = ++nextSequence;
            Path temporary = directory.resolve(sequence + ".tmp");
            Path target = directory.resolve(sequence + SUFFIX);
            ByteBuffer frame = ByteBuffer.allocate(length);
            frame.putInt(VERSION).putLong(System.currentTimeMillis()).put(digest(payload)).put(payload).flip();
            try {
                try (var channel = FileChannel.open(temporary, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                    while (frame.hasRemaining()) {
                        channel.write(frame);
                    }
                    channel.force(true);
                }
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(temporary);
            }
            pending.put(sequence, new FileEntry(target, length));
            publishMetrics();
            occupiedBytes += length;
            retainedFiles++;
            syncDirectory();
        }
    }

    /** The consumer must apply the batch idempotently and return only after the database commit. */
    public synchronized int replay(int limit, BatchWriter writer) {
        checkBacklog();
        if (nextReplay != 0 && System.nanoTime() - nextReplay < 0) {
            return 0;
        }
        int completed = 0;
        for (int examined = 0; examined < limit; examined++) {
            java.util.Map.Entry<Long, FileEntry> next;
            synchronized (filesLock) {
                next = pending.firstEntry();
            }
            if (next == null) {
                break;
            }
            var entry = next.getValue();
            try {
                byte[] payload = read(entry);
                writer.commit(payload);
                synchronized (filesLock) {
                    Files.delete(entry.path());
                    pending.remove(next.getKey());
                    if (next.getKey() <= startupSequence) replayed++;
                    else processed++;
                    publishMetrics();
                    occupiedBytes -= entry.size();
                    retainedFiles--;
                    syncDirectory();
                }
                completed++;
            } catch (InvalidBatch invalid) {
                try {
                    synchronized (filesLock) {
                        Files.move(entry.path(), directory.resolve(next.getKey() + ".failed"), StandardCopyOption.ATOMIC_MOVE);
                        pending.remove(next.getKey());
                        publishMetrics();
                        syncDirectory();
                    }
                    LOG.error("event=DB_JOURNAL_QUARANTINED feature={} batchId={}", feature, next.getKey());
                } catch (IOException failure) {
                    logReplayFailure(next.getKey(), failure);
                    break;
                }
            } catch (IOException | RuntimeException failure) {
                logReplayFailure(next.getKey(), failure);
                break;
            }
        }
        return completed;
    }

    public int pending() {
        synchronized (filesLock) {
            return pending.size();
        }
    }

    public synchronized void report(String event) {
        checkBacklog();
        report(event, pending());
    }

    public void recordDeduplicated(int events) {
        deduplicated.add(events);
    }

    // Publish under filesLock. Monitoring must not wait for a commit or disk sync.
    private void publishMetrics() {
        metrics = new Metrics(feature, pending.size(), processed, replayed, deduplicated.sum());
    }

    public Metrics metrics() { return metrics; }

    public record Metrics(String feature, int DB_JOURNAL_PENDING, long DB_JOURNAL_PROCESSED,
                          long DB_RECOVERY_REPLAYED, long DB_DEDUPLICATED) { }

    private void report(String event, int count) {
        if (count > 0 || processed > 0 || replayed > 0) {
            LOG.debug("event={} feature={} DB_JOURNAL_PENDING={} DB_JOURNAL_PROCESSED={} DB_RECOVERY_REPLAYED={} DB_DEDUPLICATED={}",
                    event, feature, count, processed, replayed, deduplicated.sum());
        }
    }

    private void checkBacklog() {
        Long oldest;
        int count;
        synchronized (filesLock) {
            count = pending.size();
            oldest = count == 0 ? null : pending.firstKey();
        }
        long now = System.nanoTime();
        if (!java.util.Objects.equals(oldestObserved, oldest)) {
            oldestObserved = oldest;
            oldestObservedAt = now;
            nextBacklogWarning = now + TimeUnit.MINUTES.toNanos(2);
        } else if (oldest != null && now - nextBacklogWarning >= 0) {
            nextBacklogWarning = now + TimeUnit.MINUTES.toNanos(1);
            LOG.warn("event=DB_JOURNAL_PENDING feature={} pending={} oldestBatchId={} observedAgeMs={}",
                    feature, count, oldest, TimeUnit.NANOSECONDS.toMillis(now - oldestObservedAt));
        }
    }

    private void logReplayFailure(long sequence, Exception failure) {
        long now = System.nanoTime();
        int code = SqliteWriteCoordinator.errorCode(failure);
        int primary = code & 0xff;
        long delaySeconds = switch (primary) {
            case 5 -> 1;
            case 6, 8, 10, 11, 13, 19, 26 -> 60;
            default -> 5;
        };
        nextReplay = now + TimeUnit.SECONDS.toNanos(delaySeconds);
        if (nextFailureLog == 0 || now - nextFailureLog >= 0) {
            nextFailureLog = now + TimeUnit.MINUTES.toNanos(1);
            LOG.error("event=DB_JOURNAL_REPLAY_FAILED feature={} batchId={} DB_JOURNAL_PENDING={} errorCode={} "
                            + "retryAfterSeconds={} rootCause={}",
                    feature, sequence, pending(), code, delaySeconds, failure.getClass().getSimpleName());
        }
    }

    private byte[] read(FileEntry entry) throws IOException {
        if (entry.size() <= HEADER || entry.size() > MAX_PAYLOAD + HEADER) {
            throw new InvalidBatch();
        }
        byte[] bytes = Files.readAllBytes(entry.path());
        if (bytes.length != entry.size()) {
            throw new InvalidBatch();
        }
        var frame = ByteBuffer.wrap(bytes);
        if (frame.getInt() != VERSION) {
            throw new InvalidBatch();
        }
        frame.getLong(); // Creation time is retained in the on-disk frame for diagnostics.
        byte[] recorded = new byte[HASH_BYTES];
        frame.get(recorded);
        byte[] payload = Arrays.copyOfRange(bytes, HEADER, bytes.length);
        if (!MessageDigest.isEqual(recorded, digest(payload))) {
            throw new InvalidBatch();
        }
        return payload;
    }

    private void syncDirectory() {
        try (var channel = FileChannel.open(directory, StandardOpenOption.READ)) {
            channel.force(true);
        } catch (IOException | UnsupportedOperationException failure) {
            if (!directorySyncReported) {
                directorySyncReported = true;
                LOG.warn("event=DB_JOURNAL_DIRECTORY_SYNC_UNAVAILABLE feature={} rootCause={}",
                        feature, failure.getClass().getSimpleName());
            }
        }
    }

    private static long sequence(String name) {
        try {
            return Long.parseLong(name.substring(0, name.indexOf('.')));
        } catch (IllegalArgumentException | IndexOutOfBoundsException ignored) {
            return -1;
        }
    }

    private static byte[] digest(byte[] payload) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(payload);
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException("SHA-256 unavailable", failure);
        }
    }

    @FunctionalInterface
    public interface BatchWriter {
        void commit(byte[] payload) throws IOException;
    }

    public static final class InvalidBatch extends IOException {}

    private record FileEntry(Path path, long size) {}
}
