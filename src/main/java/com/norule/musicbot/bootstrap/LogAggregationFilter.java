package com.norule.musicbot.bootstrap;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.turbo.TurboFilter;
import ch.qos.logback.core.spi.FilterReply;
import com.norule.musicbot.service.monitoring.RepeatedLogEvents;
import org.slf4j.Marker;
import org.slf4j.helpers.MessageFormatter;

import java.time.Clock;
import java.util.UUID;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** Decide once before Logback fans the event out to both destinations. No monitoring reads this filter. */
final class LogAggregationFilter extends TurboFilter {
    private static final String SUMMARY = "event=LOG_REPEAT_SUMMARY originalEvent={} {} count={} affectedGuilds={} "
            + "guildCountCapped={} correlationId={} windowSeconds={}";
    private static final Pattern IDS = Pattern.compile(
            "\\b(guildId|correlationId|requestId|batchId|videoId|trackId|eventId|playlistId|userId|index|timestamp"
                    + "|channelId|messageId|attempt|queueDepth|requestCount|\\w+Ms)=([^\\s,]+)");
    private static final Pattern DIMENSIONS = Pattern.compile(
            "\\b(event|backend|actualBackend|configuredBackend|source|stage|category|failureCategory|result|reason"
                    + "|feature|operation|httpStatus|status|errorType|failureType|rootCause)=([\\w.-]{1,80})");
    private final RepeatedLogEvents<Key> events;
    private final Logger bot;
    private final ScheduledFuture<?> expiration;

    private record Key(Logger logger, Level level, String event, String dimensions, UUID message, UUID trace) { }

    LogAggregationFilter(LoggerContext context) {
        setContext(context);
        bot = context.getLogger("com.norule.musicbot");
        events = new RepeatedLogEvents<>(Clock.systemUTC(), RepeatedLogEvents.GENERAL_CAPACITY,
                RepeatedLogEvents.WINDOW, LogAggregationFilter::summarize);
        start();
        context.addTurboFilter(this);
        expiration = context.getScheduledExecutorService().scheduleWithFixedDelay(
                () -> events.flush(false), 1, 1, TimeUnit.SECONDS);
    }

    @Override
    public FilterReply decide(Marker marker, Logger logger, Level level, String format, Object[] args, Throwable cause) {
        if (level == Level.TRACE) return FilterReply.DENY;
        if (level == Level.DEBUG && (bot.getEffectiveLevel() != Level.DEBUG
                || (logger != bot && !logger.getName().startsWith("com.norule.musicbot.")))) return FilterReply.DENY;
        if (format == null || SUMMARY.equals(format) || !level.isGreaterOrEqual(logger.getEffectiveLevel())
                || format.contains("event=MUSIC_PLAYBACK_ERROR")) return FilterReply.NEUTRAL;
        if (cause == null && args != null && args.length > 0 && args[args.length - 1] instanceof Throwable thrown) {
            cause = thrown;
        }
        if (cause == null && !frequent(format, level)) return FilterReply.NEUTRAL;
        var message = MessageFormatter.arrayFormat(format, args, cause).getMessage();
        if (cause == null && message.startsWith("event=DISCORD_REST_COMPLETED")
                && !message.contains("httpStatus=2")) return FilterReply.NEUTRAL;
        var safeMessage = RedactedLogMessage.redact(getContext(), message);
        var fields = DIMENSIONS.matcher(safeMessage);
        String event = logger.getName().substring(logger.getName().lastIndexOf('.') + 1);
        var dimensions = new StringBuilder();
        if (cause != null) dimensions.append("exception=").append(cause.getClass().getSimpleName()).append(' ');
        while (fields.find()) {
            if (fields.group(1).equals("event")) event = fields.group(2);
            else if (dimensions.length() < 384) dimensions.append(fields.group()).append(' ');
        }
        long guild = 0;
        String correlation = null;
        var ids = IDS.matcher(safeMessage);
        while (ids.find()) {
            String value = ids.group(2);
            switch (ids.group(1)) {
                case "guildId" -> {
                    try {
                        guild = Long.parseLong(value);
                    } catch (NumberFormatException unavailable) {
                        // Some library events have no Discord guild.
                    }
                }
                case "correlationId" -> correlation = value;
                case "requestId" -> { if (correlation == null) correlation = value; }
                default -> { /* Other variable fields are excluded from the fingerprint only. */ }
            }
        }
        if (correlation != null && !correlation.matches("[\\w.-]{1,96}")) correlation = null;
        var key = new Key(logger, level, event, dimensions.toString().stripTrailing(),
                RepeatedLogEvents.fingerprint(IDS.matcher(message).replaceAll("$1=*")), RepeatedLogEvents.exceptionFingerprint(cause));
        return events.duplicate(key, guild, correlation) ? FilterReply.DENY : FilterReply.NEUTRAL;
    }

    private static boolean frequent(String format, Level level) {
        if (format.contains("event=MUSIC_PLAYBACK_RESULT") || format.startsWith("event=YOUTUBE_PLAYBACK_FAILED")
                || format.startsWith("[NoRule] YouTube candidate discovery failed")
                || format.startsWith("[NoRule] Companion audio stream failed:")
                || format.startsWith("[NoRule] Load failed:") || format.startsWith("[NoRule] Load rejected:")
                || format.startsWith("[NoRule] Bilibili request rejected:")
                || format.startsWith("[NoRule] YouTube clients:")) return true;
        if (level != Level.DEBUG) return false;
        return format.startsWith("[NoRule] panel.") || format.startsWith("[NoRule] Music panel refresh")
                || format.startsWith("event=MUSIC_PANEL_REFRESH_METRIC") || format.startsWith("event=DISCORD_REST_COMPLETED")
                || format.startsWith("[PlaylistBatch] event=ENTRY_") || format.startsWith("event=MUSIC_REQUEST")
                || format.startsWith("event=COMPANION_PLAYER") || format.startsWith("[NoRule] Companion ")
                || format.startsWith("event=DB_WRITE_COMPLETED") || format.startsWith("event=DB_WRITE_COMMITTED")
                || format.startsWith("LEVEL_OUTBOX_LATENCY") || format.startsWith("YouTube playback diagnostic:")
                || format.startsWith("[NoRule] YouTube client failure:");
    }

    private static void summarize(RepeatedLogEvents.Summary<Key> summary) {
        var key = summary.key();
        key.logger().atLevel(org.slf4j.event.Level.valueOf(key.level().toString())).log(SUMMARY,
                key.event(), key.dimensions(), summary.count(), summary.affectedGuilds(), summary.guildCountCapped(),
                summary.correlationId(), summary.windowSeconds());
    }

    @Override
    public void stop() {
        expiration.cancel(false);
        ((LoggerContext) getContext()).getTurboFilterList().remove(this);
        events.flush(true);
        super.stop();
    }
}
