package com.norule.musicbot.bootstrap;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.*;
import java.util.zip.GZIPInputStream;

import static org.junit.jupiter.api.Assertions.*;

class SessionLogStreamTest {
    @TempDir Path directory;
    private final TestClock clock = new TestClock();
    private final LocalDateTime start = LocalDateTime.now(clock);

    @Test
    void sizeAndMidnightRollWholeUtf8EventsWithoutOverwriting() throws Exception {
        var stream = open(8, 1024);
        Path first = stream.path();
        Path second;
        try (stream) {
            stream.write("音樂".getBytes(StandardCharsets.UTF_8));
            stream.write("two".getBytes(StandardCharsets.UTF_8));
            second = stream.path();
            assertNotEquals(first, second);
            clock.time = clock.time.plusSeconds(10);
            stream.write("end".getBytes(StandardCharsets.UTF_8));
            assertNotEquals(second, stream.path());
        }
        stream.awaitMaintenance();
        assertEquals("音樂", readArchive(first));
        assertEquals("two", readArchive(second));
        assertEquals("end", Files.readString(stream.path()));
        try (var files = Files.list(directory)) {
            assertEquals(3, files.count());
        }
    }

    @Test
    void retentionRecognizesOnlyValidSessionsAndProtectsOpenFiles() throws Exception {
        var expired = history("console-2026-09-01_12-00-00.log", 31);
        var oldest = history("console-2026-11-25_12-00-00.1.log.gz", 20);
        var newest = history("console-2026-12-10_12-00-00.log.gz", 5);
        var unknown = history("console-2026-02-30_12-00-00.log", 60);
        var other = history("other.log", 60);
        var nested = Files.createDirectory(directory.resolve("console-2026-09-10_12-00-00.log"));
        var running = open(1024, 1024);
        try (running) {
            running.write("still open".getBytes(StandardCharsets.UTF_8));
            Files.setLastModifiedTime(running.path(), FileTime.from(clock.instant().minus(Duration.ofDays(40))));
            var second = open(1024, 4);
            second.close();
            second.awaitMaintenance();
            assertTrue(Files.exists(running.path()));
            assertTrue(Files.exists(second.path()));
        }
        running.awaitMaintenance();
        assertFalse(Files.exists(expired));
        assertFalse(Files.exists(oldest));
        assertTrue(Files.exists(newest));
        assertTrue(Files.exists(unknown));
        assertTrue(Files.exists(other));
        assertTrue(Files.isDirectory(nested));
    }

    @Test
    void archiveCollisionKeepsOriginalAndNextSegmentWritable() throws Exception {
        var stream = open(4, 1024);
        var original = stream.path();
        var existing = Files.writeString(Path.of(original + ".gz"), "archive");
        try (stream) {
            stream.write("four".getBytes(StandardCharsets.UTF_8));
            stream.write("next".getBytes(StandardCharsets.UTF_8));
        }
        stream.awaitMaintenance();
        assertEquals("archive", Files.readString(existing));
        assertEquals("four", Files.readString(original));
        assertEquals("next", Files.readString(stream.path()));
    }

    private Path history(String name, long days) throws IOException {
        var file = Files.writeString(directory.resolve(name), "data");
        return Files.setLastModifiedTime(file, FileTime.from(clock.instant().minus(Duration.ofDays(days))));
    }

    private SessionLogStream open(long size, long cap) throws IOException {
        return new SessionLogStream(directory, start, clock, new SessionLogStream.Limits(size, cap, Duration.ofDays(30)));
    }

    private static String readArchive(Path path) throws IOException {
        assertFalse(Files.exists(path));
        try (var input = new GZIPInputStream(Files.newInputStream(Path.of(path + ".gz")))) {
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static final class TestClock extends Clock {
        private volatile Instant time = Instant.parse("2026-12-15T23:59:55Z");
        @Override public Instant instant() { return time; }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(time, zone); }
    }
}
