package com.norule.musicbot.bootstrap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.zip.GZIPOutputStream;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.*;

/** Logback serializes encoded events. Only closed segments go to the maintenance worker. */
final class SessionLogStream extends OutputStream {
    private static final Logger LOG = LoggerFactory.getLogger(SessionLogStream.class);
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd_HH-mm-ss", Locale.ROOT)
            .withResolverStyle(ResolverStyle.STRICT);
    private static final Pattern NAME = Pattern.compile(
            "console-(\\d{4}-\\d{2}-\\d{2}_\\d{2}-\\d{2}-\\d{2})(?:\\.\\d+)?\\.log(?:\\.gz)?");
    private static final long LOCK_POSITION = Long.MAX_VALUE - 1; // Do not block readers on Windows.
    static final Limits DEFAULTS = new Limits(50L << 20, 512L << 20, Duration.ofDays(30));

    record Limits(long segmentBytes, long historyBytes, Duration retention) { }
    private record Segment(Path path, FileChannel channel, LocalDate day) { }
    private record History(Path path, FileTime modified, long size, Object fileKey) { }

    private final Path directory;
    private final Clock clock;
    private final Limits limits;
    private final java.util.Set<Path> compressing = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(4), task -> Thread.ofPlatform().daemon().name("ConsoleLogMaintenance").unstarted(task));
    private volatile Segment active;
    private long retryAt;

    SessionLogStream(Path directory, LocalDateTime startedAt, Clock clock, Limits limits) throws IOException {
        Files.createDirectories(directory);
        if (Files.isSymbolicLink(directory)) throw new IOException("Session log directory is a symbolic link");
        this.directory = directory.toRealPath();
        this.clock = clock;
        this.limits = limits;
        active = reserve(startedAt);
        worker.allowCoreThreadTimeOut(true);
        worker.execute(this::clean);
    }

    Path path() { return active.path(); }

    private Segment reserve(LocalDateTime timestamp) throws IOException {
        if (!directory.equals(directory.toRealPath())) throw new IOException("Session log directory changed");
        for (int attempt = 0; attempt < 86_400; attempt++, timestamp = timestamp.plusSeconds(1)) {
            Path candidate = directory.resolve("console-" + TIME.format(timestamp) + ".log");
            if (Files.exists(archive(candidate), NOFOLLOW_LINKS)) continue;
            try {
                var channel = FileChannel.open(candidate, CREATE_NEW, WRITE, NOFOLLOW_LINKS);
                try {
                    if (channel.tryLock(LOCK_POSITION, 1, false) == null) throw new IOException("Log file locked");
                    return new Segment(candidate, channel, LocalDate.now(clock));
                } catch (IOException | RuntimeException failure) {
                    channel.close();
                    throw failure;
                }
            } catch (FileAlreadyExistsException collision) {
                // Preserve earlier sessions, including concurrent starts in the same second.
            }
        }
        throw new IOException("No available console log filename");
    }

    @Override
    public void write(int value) throws IOException {
        write(new byte[] {(byte) value}, 0, 1);
    }

    @Override
    public void write(byte[] data, int offset, int length) throws IOException {
        long size = active.channel().position();
        if (size > 0 && (size + length > limits.segmentBytes() || !active.day().equals(LocalDate.now(clock)))
                && clock.millis() >= retryAt) {
            try {
                var previous = active;
                var next = reserve(LocalDateTime.now(clock));
                compressing.add(previous.path());
                active = next;
                try {
                    previous.channel().close();
                    worker.execute(() -> compress(previous.path()));
                } catch (IOException | RuntimeException failure) {
                    compressing.remove(previous.path());
                    throw failure;
                }
            } catch (IOException | RuntimeException failure) {
                retryAt = clock.millis() + 60_000;
                LOG.warn("event=SESSION_LOG_ROTATION_FAILED reason={}", failure.getClass().getSimpleName());
            }
        }
        var bytes = ByteBuffer.wrap(data, offset, length);
        while (bytes.hasRemaining()) active.channel().write(bytes);
    }

    private static Path archive(Path source) {
        return source.resolveSibling(source.getFileName() + ".gz");
    }

    private void compress(Path source) {
        try {
            if (!directory.equals(directory.toRealPath())) return;
            var original = attributes(source);
            if (!original.isRegularFile()) return;
            Path temporary = Files.createTempFile(directory, ".console-", ".tmp");
            try {
                try (var input = Files.newInputStream(source, NOFOLLOW_LINKS);
                     var output = new GZIPOutputStream(Files.newOutputStream(temporary, WRITE, NOFOLLOW_LINKS))) {
                    input.transferTo(output);
                }
                Files.setLastModifiedTime(temporary, original.lastModifiedTime());
                Files.move(temporary, archive(source)); // Never replace an existing archive.
                remove(new History(source, original.lastModifiedTime(), original.size(), original.fileKey()));
            } finally {
                Files.deleteIfExists(temporary);
            }
        } catch (IOException | RuntimeException failure) {
            LOG.warn("event=SESSION_LOG_COMPRESSION_FAILED reason={}", failure.getClass().getSimpleName());
        } finally {
            compressing.remove(source);
        }
        clean();
    }

    private static BasicFileAttributes attributes(Path path) throws IOException {
        return Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW_LINKS);
    }

    private static boolean recognized(Path path) {
        var match = NAME.matcher(path.getFileName().toString());
        if (!match.matches()) return false;
        try {
            LocalDateTime.parse(match.group(1), TIME);
            return true;
        } catch (DateTimeParseException invalidDate) {
            return false;
        }
    }

    private void clean() {
        try {
            if (!directory.equals(directory.toRealPath())) return;
            var history = new ArrayList<History>();
            try (var entries = Files.newDirectoryStream(directory, "console-*.log*")) {
                for (Path path : entries) {
                    if (path.equals(active.path()) || compressing.contains(path) || !recognized(path)) continue;
                    BasicFileAttributes attrs;
                    try {
                        attrs = attributes(path);
                    } catch (NoSuchFileException removed) {
                        // Another session cleaned this entry after the directory was enumerated.
                        continue;
                    } catch (AccessDeniedException denied) {
                        // Windows can deny access while another session finishes deleting a file.
                        LOG.warn("event=SESSION_LOG_ENTRY_SKIPPED reason={}", denied.getClass().getSimpleName());
                        continue;
                    }
                    if (!attrs.isRegularFile() || inUse(path)) continue;
                    history.add(new History(path, attrs.lastModifiedTime(), attrs.size(), attrs.fileKey()));
                }
            }
            var cutoff = clock.instant().minus(limits.retention());
            // Budget newest first so a concurrent deletion of an older file cannot evict a newer one.
            history.sort(Comparator.comparing(History::modified).thenComparing(History::path).reversed());
            long total = 0;
            for (var entry : history) {
                total += entry.size();
                if (entry.modified().toInstant().isBefore(cutoff) || total > limits.historyBytes()) {
                    remove(entry);
                }
            }
        } catch (IOException | RuntimeException failure) {
            LOG.warn("event=SESSION_LOG_CLEANUP_FAILED reason={}", failure.getClass().getSimpleName());
        }
    }

    private static boolean inUse(Path path) {
        if (path.getFileName().toString().endsWith(".gz")) return false;
        try (var channel = FileChannel.open(path, WRITE, NOFOLLOW_LINKS);
             var lock = channel.tryLock(LOCK_POSITION, 1, false)) {
            return lock == null;
        } catch (IOException | OverlappingFileLockException unavailable) {
            return true;
        }
    }

    private void remove(History entry) {
        Path path = entry.path();
        try {
            if (path.equals(active.path()) || !directory.equals(directory.toRealPath())) return;
            try (var channel = FileChannel.open(path, WRITE, NOFOLLOW_LINKS);
                 var lock = channel.tryLock(LOCK_POSITION, 1, false)) {
                if (lock == null) return;
                var current = attributes(path);
                if (!current.isRegularFile() || !java.util.Objects.equals(entry.fileKey(), current.fileKey())
                        || entry.size() != current.size() || !entry.modified().equals(current.lastModifiedTime())) return;
                Files.delete(path);
            }
        } catch (OverlappingFileLockException | NoSuchFileException unavailable) {
            // Another session locked or removed the file after it was scanned.
        } catch (IOException | SecurityException failure) {
            LOG.warn("event=SESSION_LOG_DELETE_FAILED reason={}", failure.getClass().getSimpleName());
        }
    }

    @Override
    public void close() throws IOException {
        worker.shutdown();
        active.channel().close();
    }

    void awaitMaintenance() {
        try {
            if (!worker.awaitTermination(10, TimeUnit.SECONDS)) LOG.warn("event=SESSION_LOG_MAINTENANCE_TIMEOUT");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
