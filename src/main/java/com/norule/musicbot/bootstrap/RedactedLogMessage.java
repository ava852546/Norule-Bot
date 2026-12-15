package com.norule.musicbot.bootstrap;

import ch.qos.logback.classic.pattern.ClassicConverter;
import ch.qos.logback.classic.pattern.ThrowableProxyConverter;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.Context;
import com.norule.musicbot.config.BotConfig;

import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** Redacts rendered messages and throwable chains from both application and library loggers. */
public final class RedactedLogMessage extends ClassicConverter {
    private static final String CREDENTIALS = RedactedLogMessage.class.getName();
    private static final Pattern URL = Pattern.compile("(?i)(?:https?://|wss?://|jdbc:)[^\\s<>\"']+");
    private static final Pattern HEADER = Pattern.compile(
            "(?im)(?<![\\w-])(?:cookie|set-cookie|authorization|proxy-authorization)[\"']?\\h*[:=]\\h*[^\\r\\n]*");
    private static final Pattern SECRET = Pattern.compile(
            "(?i)(?<![\\w-])(?:[\\w-]*(?:token|secret|password|api[ _-]?key|session[ _-]?(?:id|cookie)|sp[ _-]?dc)"
                    + "|(?:po|access|refresh)[ _-]?token|visitor[ _-]?id|JSESSIONID|session|pwd)[\"']?\\h*[:=]\\h*"
                    + "(?:\"(?:[^\"\\\\\\r\\n]++|\\\\.)*+\"?|'[^'\\r\\n]*'?|[^\\s,;}\\]]+)");
    private static final Pattern AUTH = Pattern.compile("(?i)\\b(?:(?:Bearer|Basic)\\h+[\\w+./~=-]+|Bot\\h+[\\w+./~=-]{16,})");
    private static final Pattern DISCORD_TOKEN = Pattern.compile("(?:mfa\\.[\\w-]{20,}|[\\w-]{20,32}\\.[\\w-]{6}\\.[\\w-]{20,})");

    // Some third-party exceptions echo an unlabelled value. Startup clients can outlive a reload.
    private record Credentials(List<String> startup, List<String> current, List<String> protectedValues) {
        @Override public String toString() { return "<redacted>"; }
    }

    static void protect(Context context, BotConfig config) {
        var music = config.getMusic();
        var secrets = config.getShortUrl().getImage().getAbuseProtection().getSecrets();
        var environment = Stream.of("YOUTUBE_COMPANION_SECRET", "SPOTIFY_CLIENT_SECRET", "SPOTIFY_SP_DC",
                "YOUTUBE_OAUTH_REFRESH_TOKEN", "YOUTUBE_REFRESH_TOKEN", "YOUTUBE_PO_TOKEN", "YOUTUBE_POTOKEN",
                "YOUTUBE_CIPHER_PASSWORD", "YOUTUBE_REMOTE_CIPHER_PASSWORD", "LAVALINK_PASSWORD", "TURNSTILE_SECRET",
                "SHORT_URL_QUOTA_HMAC_SECRET", "SHORT_URL_DEVICE_HMAC_SECRET").map(System::getenv);
        var configured = Stream.of(config.getToken(), music.getSpotify().getClientSecret(), music.getSpotify().getSpDc(),
                music.getYoutube().getCompanion().getSecret(), music.getYoutube().getStrictPrecheck().getLavalinkPassword(),
                music.getOauth().getRefreshToken(), music.getCipher().getPassword(), music.getBilibili().getCookie(),
                config.getWeb().getDiscordClientSecret(), config.getDictionary().getMerriamWebster().getApiKey(),
                config.getStats().getMysql().getPassword(), config.getShortUrl().getMysql().getPassword(),
                secrets.getQuotaHmacSecret(), secrets.getDeviceHmacSecret());
        var current = Stream.concat(configured, environment).filter(Objects::nonNull).filter(value -> !value.isBlank())
                .distinct().sorted(Comparator.comparingInt(String::length).reversed()).toList();
        var prior = (Credentials) context.getObject(CREDENTIALS);
        var startup = prior == null ? current : prior.startup();
        var previous = prior == null ? Stream.<String>empty() : prior.current().stream();
        var combined = Stream.concat(previous, Stream.concat(startup.stream(), current.stream())).distinct()
                .sorted(Comparator.comparingInt(String::length).reversed()).toList();
        context.putObject(CREDENTIALS, new Credentials(startup, current, combined));
    }

    @Override
    public String convert(ILoggingEvent event) {
        return redact(getContext(), event.getFormattedMessage());
    }

    static String redact(Context context, String text) {
        if (text == null || text.isEmpty()) return text;
        String safe = URL.matcher(text).replaceAll(result -> {
            String url = result.group().toLowerCase(Locale.ROOT);
            if (url.startsWith("jdbc:") || url.indexOf('?') >= 0 || url.indexOf('#') >= 0
                    || url.indexOf('@') >= 0 || url.contains("/videoplayback") || url.contains(".googlevideo.com/")
                    || url.contains("/webhooks/") || url.contains("/interactions/") || url.contains("/token/")
                    || url.contains(".bilivideo.com/") || url.contains(".bilivideo.cn/")) return "<redacted-url>";
            return java.util.regex.Matcher.quoteReplacement(result.group());
        });
        safe = HEADER.matcher(safe).replaceAll("<redacted-header>");
        safe = SECRET.matcher(safe).replaceAll("<redacted-credential>");
        safe = AUTH.matcher(safe).replaceAll("<redacted-authorization>");
        safe = DISCORD_TOKEN.matcher(safe).replaceAll("<redacted-token>");
        if (context != null && context.getObject(CREDENTIALS) instanceof Credentials credentials) {
            for (String value : credentials.protectedValues()) safe = safe.replace(value, "<redacted>");
        }
        return safe;
    }

    public static final class Metadata extends ch.qos.logback.core.pattern.CompositeConverter<ILoggingEvent> {
        @Override
        protected String transform(ILoggingEvent event, String text) {
            return redact(getContext(), text);
        }
    }

    public static final class ThrowableChain extends ThrowableProxyConverter {
        @Override
        public String convert(ILoggingEvent event) {
            return redact(getContext(), super.convert(event));
        }
    }
}
