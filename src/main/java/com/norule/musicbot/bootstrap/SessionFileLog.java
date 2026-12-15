package com.norule.musicbot.bootstrap;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.encoder.PatternLayoutEncoder;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.OutputStreamAppender;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDateTime;

/** One file appender per process, independent of DEBUG changes. */
final class SessionFileLog implements AutoCloseable {
    private final Logger root;
    private final SessionLogStream stream;
    private final OutputStreamAppender<ILoggingEvent> file = new OutputStreamAppender<>();

    SessionFileLog(LoggerContext context, Path directory, LocalDateTime startedAt) throws IOException {
        this(context, directory, startedAt, Clock.systemDefaultZone(), SessionLogStream.DEFAULTS);
    }

    SessionFileLog(LoggerContext context, Path directory, LocalDateTime startedAt, Clock clock,
                   SessionLogStream.Limits limits) throws IOException {
        root = context.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        var encoder = new PatternLayoutEncoder();
        encoder.setContext(context);
        encoder.setCharset(StandardCharsets.UTF_8);
        encoder.setPattern("%d{ISO8601} %-5level %safeMetadata([%thread] %logger) - %safeMessage%n%safeException");
        encoder.start();

        stream = new SessionLogStream(directory, startedAt, clock, limits);
        file.setContext(context);
        file.setName("NORULE_SESSION_FILE");
        file.setEncoder(encoder);
        file.setOutputStream(stream);
        file.start();
        if (!file.isStarted()) {
            stream.close();
            throw new IOException("Unable to open the session log");
        }
        root.addAppender(file);
    }

    Path path() { return stream.path(); }

    @Override
    public void close() {
        root.detachAppender(file);
        file.stop();
        stream.awaitMaintenance();
    }
}
