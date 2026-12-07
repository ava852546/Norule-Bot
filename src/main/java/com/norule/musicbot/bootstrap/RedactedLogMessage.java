package com.norule.musicbot.bootstrap;

import ch.qos.logback.classic.pattern.ClassicConverter;
import ch.qos.logback.classic.pattern.ThrowableProxyConverter;
import ch.qos.logback.classic.spi.ILoggingEvent;

import java.util.regex.Pattern;

/** Redacts rendered messages and throwable chains from both application and library loggers. */
public final class RedactedLogMessage extends ClassicConverter {
    private static final Pattern URL = Pattern.compile("(?i)(?:https?://|jdbc:)[^\\s<>\"']+");
    private static final Pattern HEADER = Pattern.compile(
            "(?im)(?<![\\w-])(?:cookie|set-cookie|authorization|proxy-authorization)\\\"?\\s*[:=]\\s*[^\\r\\n]*");
    private static final Pattern SECRET = Pattern.compile(
            "(?i)(?<![\\w-])(?:[\\w-]*(?:token|secret|password)|sp_dc|po[ _-]?token|visitor[ _-]?id)\\\"?\\s*[:=]\\s*"
                    + "(?:\"(?:[^\"\\\\]|\\\\.)*\"|'[^']*'|[^\\s,;}\\]]+)");
    private static final Pattern AUTH = Pattern.compile("(?i)\\b(?:Bearer|Basic|Bot)\\s+[a-z0-9_+./~=-]{16,}");
    private static final Pattern DISCORD_TOKEN = Pattern.compile("[a-zA-Z0-9_-]{20,32}\\.[a-zA-Z0-9_-]{6}\\.[a-zA-Z0-9_-]{20,}");

    @Override
    public String convert(ILoggingEvent event) {
        return redact(event.getFormattedMessage());
    }

    static String redact(String text) {
        if (text == null || text.isEmpty()) return text;
        String safe = URL.matcher(text).replaceAll(result -> {
            String url = result.group();
            if (url.regionMatches(true, 0, "jdbc:", 0, 5) || url.indexOf('?') >= 0 || url.indexOf('#') >= 0
                    || url.indexOf('@') >= 0 || url.contains("/videoplayback") || url.contains(".googlevideo.com/")
                    || url.contains(".bilivideo.com/") || url.contains(".bilivideo.cn/")) return "<redacted-url>";
            return java.util.regex.Matcher.quoteReplacement(url);
        });
        safe = HEADER.matcher(safe).replaceAll("<redacted-header>");
        safe = SECRET.matcher(safe).replaceAll("<redacted-credential>");
        safe = AUTH.matcher(safe).replaceAll("<redacted-authorization>");
        return DISCORD_TOKEN.matcher(safe).replaceAll("<redacted-token>");
    }

    public static final class ThrowableChain extends ThrowableProxyConverter {
        @Override
        public String convert(ILoggingEvent event) {
            return redact(super.convert(event));
        }
    }
}
