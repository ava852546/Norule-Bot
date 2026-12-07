package com.norule.musicbot.discord.bot.gateway;

import net.dv8tion.jda.api.requests.RestAction;
import net.dv8tion.jda.api.utils.data.DataObject;
import okhttp3.Interceptor;
import okhttp3.Response;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.LinkedHashMap;
import java.util.ArrayDeque;
import java.lang.ref.WeakReference;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import java.util.function.Consumer;
import java.util.function.BiConsumer;
import java.util.regex.Pattern;

/** Observes every HTTP attempt, including 429s consumed internally by JDA's rate limiter. */
public final class DiscordRateLimitInterceptor implements Interceptor {
    private static final Logger LOGGER = LoggerFactory.getLogger(DiscordRateLimitInterceptor.class);
    // Only explicitly instrumented endpoints are attributed. Never infer a feature from a channel binding.
    private static final Map<String, Source> SOURCES = new LinkedHashMap<>();
    private static final ArrayDeque<TrackedAction> ACTIONS = new ArrayDeque<>();
    private final DiscordBackgroundRestQueue background;
    private static final Pattern MESSAGE_PATH = Pattern.compile("/channels/([0-9]+)/messages/([0-9]+)");
    private final Consumer<RateLimit> rateLimitObserver;
    private final BiConsumer<String, String> routeObserver;
    private static final AtomicLong ATTEMPTS = new AtomicLong();
    private final AtomicLong rateLimitedAttempts = new AtomicLong();
    private final java.util.concurrent.atomic.LongAdder httpAttempts = new java.util.concurrent.atomic.LongAdder();
    private final Map<String, Long> nextWarnings = new LinkedHashMap<>();
    private final Map<String, Integer> suppressed = new LinkedHashMap<>();

    /** JDA 6.7 keeps the same body on retries. Carry provenance locally, without HTTP headers. */
    public static net.dv8tion.jda.api.requests.restaction.MessageEditAction panelEdit(
            net.dv8tion.jda.api.entities.channel.middleman.GuildMessageChannel channel, long messageId,
            boolean background, Supplier<String> diagnostics) {
        Source source = new Source("MUSIC_PANEL_REFRESH", background, false, System.nanoTime(), diagnostics);
        return new TrackedPanelEdit(channel, messageId, source);
    }

    private static final class TrackedPanelEdit extends net.dv8tion.jda.internal.requests.restaction.MessageEditActionImpl {
        private final Source source;

        TrackedPanelEdit(net.dv8tion.jda.api.entities.channel.middleman.GuildMessageChannel channel, long messageId, Source source) {
            super(channel, Long.toUnsignedString(messageId));
            this.source = source;
        }

        @Override
        protected okhttp3.RequestBody finalizeData() {
            return new TrackedBody(super.finalizeData(), source);
        }
    }

    // This wrapper delegates the bytes unchanged. It is never serialized as diagnostic metadata.
    static final class TrackedBody extends okhttp3.RequestBody {
        private final okhttp3.RequestBody delegate;
        private final Source source;

        TrackedBody(okhttp3.RequestBody delegate, Source source) {
            this.delegate = delegate;
            this.source = source;
        }

        @Override public okhttp3.MediaType contentType() { return delegate.contentType(); }
        @Override public long contentLength() throws IOException { return delegate.contentLength(); }
        @Override public void writeTo(okio.BufferedSink sink) throws IOException { delegate.writeTo(sink); }
    }

    public DiscordRateLimitInterceptor(DiscordBackgroundRestQueue background) {
        this(background, (method, path) -> {});
    }

    public DiscordRateLimitInterceptor(DiscordBackgroundRestQueue background,
                                       BiConsumer<String, String> routeObserver) {
        this(background, ignored -> {}, routeObserver);
    }

    public DiscordRateLimitInterceptor(DiscordBackgroundRestQueue background, Consumer<RateLimit> rateLimitObserver) {
        this(background, rateLimitObserver, (method, path) -> {});
    }

    private DiscordRateLimitInterceptor(DiscordBackgroundRestQueue background, Consumer<RateLimit> rateLimitObserver,
                                        BiConsumer<String, String> routeObserver) {
        this.background = background;
        this.rateLimitObserver = rateLimitObserver;
        this.routeObserver = routeObserver;
    }

    /** Request identity comes only from an explicitly instrumented body. */
    public record RateLimit(String method, String route, String majorResourceId, String bucketHash,
                            String channelId, String messageId, long retryAfterMs, long resetAfterMs,
                            String scope, boolean global, long httpAttemptId, String requestId,
                            String feature, boolean confirmed, long observedAtNanos) {}

    public static void identifyPanelEdit(RestAction<?> action, String requestId) {
        if (action instanceof TrackedPanelEdit edit) edit.source.requestId = requestId;
    }

    public static <T extends RestAction<?>> T track(T action, String feature, boolean background, boolean startup,
                                                  String method, String path) {
        return track(action, feature, background, startup, method, path, () -> "");
    }

    public static <T extends RestAction<?>> T track(T action, String feature, boolean background, boolean startup,
                                                  String method, String path, Supplier<String> diagnostics) {
        synchronized (SOURCES) {
            long now = System.nanoTime();
            Source registered = action instanceof TrackedPanelEdit edit ? edit.source
                    : new Source(feature, background, startup, now, diagnostics);
            ACTIONS.removeIf(tracked -> tracked.action.get() == null
                    || now - tracked.source.createdAt > TimeUnit.MINUTES.toNanos(10));
            if (ACTIONS.size() >= 4096) ACTIONS.removeFirst();
            ACTIONS.addLast(new TrackedAction(new WeakReference<>(action),
                    registered));
            SOURCES.values().removeIf(source -> now - source.createdAt > TimeUnit.MINUTES.toNanos(10));
            if (SOURCES.size() >= 4096) {
                SOURCES.remove(SOURCES.keySet().iterator().next());
            }
            String key = method + " " + path;
            Source existing = SOURCES.get(key);
            // Concurrent operations on the same route cannot be distinguished at the HTTP boundary.
            SOURCES.put(key, existing == null ? registered
                    : new Source("AMBIGUOUS", background, startup, now, () -> ""));
        }
        return action;
    }

    /** JDA emits this for completed actions, not necessarily for its internally retried 429 attempts. */
    public void observeCompletion(RestAction<?> action, int status) {
        String feature = completedFeature(action);
        LOGGER.debug("event=DISCORD_REST_COMPLETED feature={} attribution=ACTION_IDENTITY httpStatus={}", feature, status);
    }

    static String completedFeature(RestAction<?> action) {
        synchronized (SOURCES) {
            var iterator = ACTIONS.iterator();
            while (iterator.hasNext()) {
                TrackedAction tracked = iterator.next();
                if (tracked.action.get() == action) {
                    iterator.remove();
                    return tracked.source.feature;
                }
            }
        }
        // This is an action contract, not a guess based on a callback URL containing a token.
        return action instanceof net.dv8tion.jda.api.requests.restaction.interactions.InteractionCallbackAction<?>
                ? "INTERACTION_REPLY" : "UNKNOWN";
    }

    public long rateLimitedAttempts() { return rateLimitedAttempts.get(); }
    public long httpAttempts() { return httpAttempts.sum(); }

    @Override
    public Response intercept(Chain chain) throws IOException {
        httpAttempts.increment();
        var request = chain.request();
        String path = request.url().encodedPath().replaceFirst("^/api(?:/v[0-9]+)?", "");
        String key = request.method() + " " + path;
        Source source;
        boolean confirmed = request.body() instanceof TrackedBody;
        int attempt;
        long attemptId = ATTEMPTS.incrementAndGet();
        synchronized (SOURCES) {
            source = confirmed ? ((TrackedBody) request.body()).source : SOURCES.get(key);
            attempt = source == null ? 0 : confirmed ? ++source.attempts : ++source.routeAttempts;
        }
        long startedAt = System.nanoTime();
        var interaction = InteractionTiming.httpStarted(path);
        Response response;
        try {
            response = chain.proceed(request);
        } finally {
            if (interaction != null) interaction.httpCompleted();
        }
        long httpMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);
        if (source != null && "MUSIC_PANEL_REFRESH".equals(source.feature)) {
            LOGGER.debug("[NoRule] panel.http attempt={} queueWaitMs={} httpMs={} status={}", attemptId,
                    TimeUnit.NANOSECONDS.toMillis(startedAt - source.createdAt), httpMillis, response.code());
        }
        if (response.code() == 429) {
            long observedAt = System.nanoTime();
            rateLimitedAttempts.incrementAndGet();
            DataObject payload = body(response);
            long retryMs = retryAfterMillis(response, payload);
            String scope = response.header("X-RateLimit-Scope", "unknown");
            // Admission only: JDA owns global/shared/user bucket handling and all HTTP retries.
            boolean global = "true".equalsIgnoreCase(response.header("X-RateLimit-Global"))
                    || "global".equalsIgnoreCase(scope)
                    || payload.getBoolean("global", false);
            // Route/resource limits must not freeze unrelated guilds. JDA still retries that bucket.
            if (global) background.pause(retryMs);
            try {
                var ids = MESSAGE_PATH.matcher(path);
                String channelId = ids.matches() ? ids.group(1) : null;
                String messageId = channelId == null ? null : ids.group(2);
                rateLimitObserver.accept(new RateLimit(request.method(), routeTemplate(path), channelId,
                        response.header("X-RateLimit-Bucket"), channelId, messageId, retryMs,
                        secondsToMillis(response.header("X-RateLimit-Reset-After")), scope, global, attemptId,
                        confirmed ? source.requestId : null, confirmed ? source.feature : "UNKNOWN", confirmed, observedAt));
                routeObserver.accept(request.method(), path);
            } catch (RuntimeException unavailable) {
                // Diagnostic observers must never alter JDA response handling or retry behavior.
                LOGGER.debug("Rate-limit diagnostic observer unavailable");
            }
            log(response, path, source, attempt, attemptId, retryMs, confirmed);
        } else {
            synchronized (SOURCES) {
                if (source != null) {
                    SOURCES.remove(key, source);
                }
            }
        }
        return response;
    }

    private synchronized void log(Response response, String path, Source source, int attempt, long attemptId, long retryMs,
                                  boolean confirmed) {
        long now = System.nanoTime();
        String resource = path.startsWith("/interactions/") ? routeTemplate(path) : path;
        String warningKey = response.request().method() + " " + resource + " " + (source == null ? "UNKNOWN" : source.feature)
                + " " + confirmed;
        if (now < nextWarnings.getOrDefault(warningKey, now)) {
            suppressed.merge(warningKey, 1, Integer::sum);
            return;
        }
        if (nextWarnings.size() >= 256) {
            String oldest = nextWarnings.keySet().iterator().next();
            nextWarnings.remove(oldest);
            suppressed.remove(oldest);
        }
        String scope = response.header("X-RateLimit-Scope", "unknown");
        boolean global = "true".equalsIgnoreCase(response.header("X-RateLimit-Global"))
                || "global".equalsIgnoreCase(scope) || body(response).getBoolean("global", false);
        // A route registration cannot prove which RestAction produced this HTTP attempt.
        // In particular, an uninstrumented edit of the same message may share this path.
        String[] ids = path.matches("/channels/[0-9]+/messages/[0-9]+") ? path.split("/") : null;
        LOGGER.warn("[RateLimit] httpStatus=429 method={} route={} feature={} attribution={} "
                        + "candidateFeature={} candidatePriority={} candidateStartup={} {}={} httpAttemptId={} "
                        + "scope={} global={} retryAfterMs={} retryHeaderMs={} resetAfterMs={} bodyRetryMs={} "
                        + "bucketHash={} channelId={} messageId={} {} "
                        + "{} pendingBackground={} inFlightBackground={} suppressedSinceLast={}",
                response.request().method(), routeTemplate(path), confirmed ? source.feature : "UNKNOWN",
                confirmed ? "REQUEST_BODY_IDENTITY" : "ROUTE_CANDIDATE",
                source == null || confirmed ? "NONE" : source.feature,
                source == null || "AMBIGUOUS".equals(source.feature) ? "unknown"
                        : source.background ? "BACKGROUND" : source.startup ? "CONTROL" : "USER",
                source == null || "AMBIGUOUS".equals(source.feature) ? "unknown" : source.startup,
                confirmed ? "requestAttempt" : "observedRouteAttempt", attempt, attemptId,
                scope.replace('\r', ' ').replace('\n', ' '), global, retryMs,
                secondsToMillis(response.header("Retry-After")), secondsToMillis(response.header("X-RateLimit-Reset-After")),
                secondsToMillis(String.valueOf(body(response).getDouble("retry_after", -1))),
                response.header("X-RateLimit-Bucket") == null ? "UNKNOWN"
                        : Integer.toHexString(response.header("X-RateLimit-Bucket").hashCode()),
                ids == null ? "UNKNOWN" : ids[2], ids == null ? "UNKNOWN" : ids[4],
                confirmed ? "" : "guildId=UNKNOWN refreshReason=UNKNOWN priority=UNKNOWN pendingRefresh=UNKNOWN inFlight=UNKNOWN coalescedCount=UNKNOWN",
                diagnostics(source, confirmed),
                background.pendingCount(), background.inFlightCount(), suppressed.getOrDefault(warningKey, 0));
        suppressed.remove(warningKey);
        nextWarnings.put(warningKey, now + TimeUnit.SECONDS.toNanos(10));
    }

    private static String diagnostics(Source source, boolean confirmed) {
        try {
            String context = source == null ? "" : source.diagnostics.get();
            if (confirmed) return context;
            // A registered body source can also be a route candidate for someone else's edit.
            for (String field : new String[]{"guildId", "refreshReason", "priority", "pendingRefresh", "inFlight",
                    "coalescedCount", "sentCount", "preparedCount", "unchangedCount", "route429Count",
                    "scheduleWaitMs", "admissionWaitMs", "restMs", "totalMs", "requestId"}) {
                context = context.replace(field + "=", "candidate" + Character.toUpperCase(field.charAt(0)) + field.substring(1) + "=");
            }
            return context;
        } catch (RuntimeException unavailable) {
            // Diagnostic suppliers must never turn a valid HTTP response into a transport failure.
            return "diagnostics=UNAVAILABLE";
        }
    }

    private record TrackedAction(WeakReference<RestAction<?>> action, Source source) {}

    static String routeTemplate(String path) {
        // Never log webhook/interaction tokens, query strings, or literal user data in paths.
        StringBuilder route = new StringBuilder();
        for (String part : path.split("/")) {
            if (part.isEmpty()) continue;
            boolean known = switch (part) {
                case "channels", "guilds", "applications", "commands", "messages", "bulk-delete",
                     "interactions", "webhooks", "callback", "@original", "@me", "users", "members",
                     "roles", "permissions", "reactions", "pins", "threads" -> true;
                default -> false;
            };
            route.append('/').append(known ? part : "{id}");
        }
        return route.toString();
    }

    static long retryAfterMillis(Response response) {
        return retryAfterMillis(response, body(response));
    }

    private static long retryAfterMillis(Response response, DataObject payload) {
        long retry = -1;
        for (String header : new String[]{"Retry-After", "X-RateLimit-Reset-After"}) {
            retry = Math.max(retry, secondsToMillis(response.header(header)));
        }
        return Math.max(retry, secondsToMillis(String.valueOf(payload.getDouble("retry_after", -1))));
    }

    private static long secondsToMillis(String seconds) {
        if (seconds == null) return -1;
        try {
            long millis = new BigDecimal(seconds).movePointRight(3).setScale(0, RoundingMode.CEILING).longValueExact();
            return millis < 0 ? -1 : millis;
        } catch (NumberFormatException | ArithmeticException ignored) {
            return -1;
        }
    }

    private static DataObject body(Response response) {
        try {
            return DataObject.fromJson(response.peekBody(4096).string());
        } catch (IOException | RuntimeException ignored) {
            // Malformed metadata must not affect JDA's original response processing.
            return DataObject.empty();
        }
    }

    static final class Source {
        private final String feature;
        private final boolean background;
        private final boolean startup;
        private final long createdAt;
        private int attempts;
        private int routeAttempts;
        private final Supplier<String> diagnostics;
        private volatile String requestId;
        Source(String feature, boolean background, boolean startup, long createdAt, Supplier<String> diagnostics) {
            this.feature = feature;
            this.background = background;
            this.startup = startup;
            this.createdAt = createdAt;
            this.diagnostics = diagnostics;
        }
    }
}
