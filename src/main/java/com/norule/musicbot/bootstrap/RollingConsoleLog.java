package com.norule.musicbot.bootstrap;

import ch.qos.logback.classic.AsyncAppender;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.encoder.PatternLayoutEncoder;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.rolling.RollingFileAppender;
import ch.qos.logback.core.rolling.SizeAndTimeBasedRollingPolicy;
import ch.qos.logback.core.util.FileSize;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

/** File sink for the existing console capture, including direct stdout/stderr and library logs. */
final class RollingConsoleLog implements AutoCloseable {
    private final Logger logger;
    private final RollingFileAppender<ILoggingEvent> file;
    private final AsyncAppender async;

    RollingConsoleLog(Path directory, int days, FileSize maxArchiveBytes, FileSize maxFileBytes) {
        LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
        logger = context.getLogger("norule.console.capture");
        logger.setAdditive(false);
        logger.setLevel(Level.INFO);

        var encoder = new PatternLayoutEncoder();
        encoder.setContext(context);
        encoder.setCharset(StandardCharsets.UTF_8);
        encoder.setPattern("%d{ISO8601,UTC} %msg%n");
        encoder.start();

        file = new RollingFileAppender<>();
        file.setContext(context);
        file.setName("NORULE_CONSOLE_FILE");
        file.setFile(directory.resolve("norule.log").toString());
        file.setEncoder(encoder);
        var policy = new SizeAndTimeBasedRollingPolicy<ILoggingEvent>();
        policy.setContext(context);
        policy.setParent(file);
        policy.setFileNamePattern(directory.resolve("archive/norule.%d{yyyy-MM-dd,UTC}.%i.log.gz").toString());
        policy.setMaxHistory(days);
        policy.setMaxFileSize(maxFileBytes);
        policy.setTotalSizeCap(maxArchiveBytes);
        policy.setCleanHistoryOnStart(true);
        policy.start();
        file.setRollingPolicy(policy);
        file.start();

        async = new AsyncAppender();
        async.setName("NORULE_CONSOLE_ASYNC");
        async.setContext(context);
        async.setQueueSize(2048);
        async.setDiscardingThreshold(0);
        async.setNeverBlock(true);
        async.setMaxFlushTime(5000);
        async.addAppender(file);
        if (!file.isStarted()) {
            close();
            throw new IllegalStateException("Rolling console file unavailable");
        }
        async.start();
        logger.addAppender(async);
    }

    void write(String redactedLine) { logger.info(redactedLine); }

    @Override
    public void close() {
        logger.detachAppender(async);
        async.stop();
        file.stop();
    }
}
