package com.norule.musicbot.bootstrap;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.encoder.PatternLayoutEncoder;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.FileAppender;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/** Writes the original Logback events to a separate file for each process start. */
final class SessionFileLog implements AutoCloseable {
    private static final DateTimeFormatter FILE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss", Locale.ROOT);
    private final Logger root;
    private final Path path;
    private final FileAppender<ILoggingEvent> file;

    SessionFileLog(LoggerContext context, Path directory, LocalDateTime startedAt) throws IOException {
        root = context.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        path = reservePath(directory, startedAt);

        var encoder = new PatternLayoutEncoder();
        encoder.setContext(context);
        encoder.setCharset(StandardCharsets.UTF_8);
        encoder.setPattern("%d{ISO8601} %-5level [%thread] %logger - %safeMessage%n%safeException");
        encoder.start();

        file = new FileAppender<>();
        file.setContext(context);
        file.setName("NORULE_SESSION_FILE");
        file.setFile(path.toString());
        file.setAppend(true);
        file.setImmediateFlush(true);
        file.setEncoder(encoder);
        file.start();
        if (!file.isStarted()) {
            throw new IOException("Unable to open the session log");
        }
        root.addAppender(file);
    }

    private static Path reservePath(Path directory, LocalDateTime startedAt) throws IOException {
        Files.createDirectories(directory);
        LocalDateTime timestamp = startedAt;
        while (true) {
            Path candidate = directory.resolve("console-" + FILE_TIME.format(timestamp) + ".log");
            try {
                return Files.createFile(candidate);
            } catch (FileAlreadyExistsException collision) {
                // Preserve the exact filename format for concurrent starts within the same second.
                timestamp = timestamp.plusSeconds(1);
            }
        }
    }

    Path path() { return path; }

    @Override
    public void close() {
        root.detachAppender(file);
        file.stop();
    }
}
