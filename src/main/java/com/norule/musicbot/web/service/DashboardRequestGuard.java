package com.norule.musicbot.web.service;

import com.norule.musicbot.shorturl.InMemoryRateLimitStore;
import com.norule.musicbot.web.infra.WebControlServer;
import com.sun.net.httpserver.HttpExchange;
import net.dv8tion.jda.api.utils.data.DataObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;

public final class DashboardRequestGuard {
    private static final Logger LOGGER = LoggerFactory.getLogger(DashboardRequestGuard.class);
    private static final long MINUTE = 60_000;
    private final InMemoryRateLimitStore limits = new InMemoryRateLimitStore();
    private final WebControlServer owner;
    private final LongAdder throttled = new LongAdder();
    private final LongAdder concurrencyLimited = new LongAdder();
    private final LongAdder slow = new LongAdder();

    public DashboardRequestGuard(WebControlServer owner) {
        this.owner = owner;
    }

    enum Kind {
        READ("dashboard-read", 120, 0, 0, false),
        WRITE("dashboard-write", 30, 60, 0, true),
        STATISTICS("statistics", 20, 60, 6, false),
        DISCORD("discord", 30, 90, 8, false),
        EXPORT("export", 3, 3, 2, false),
        NOTIFICATION("notification", 3, 3, 4, true),
        PREVIEW("preview", 60, 120, 6, false),
        FORMULA("statistics", 20, 60, 6, true);

        final String scope;
        final int perUser;
        final int perGuild;
        final int parallel;
        final boolean writes;

        Kind(String scope, int perUser, int perGuild, int parallel, boolean writes) {
            this.scope = scope;
            this.perUser = perUser;
            this.perGuild = perGuild;
            this.parallel = parallel;
            this.writes = writes;
        }
    }

    static Kind classify(String method, String[] segments, Map<String, String> query) {
        String section = segments[1];
        String action = segments.length > 2 ? segments[2] : "";
        String detail = segments.length > 3 ? segments[3] : "";
        if ("GET".equalsIgnoreCase(method)) {
            return switch (section) {
                case "analytics" -> "csv".equals(query.get("format")) ? Kind.EXPORT : Kind.STATISTICS;
                case "settings" -> action.isEmpty() || "music".equals(action) ? Kind.STATISTICS : Kind.READ;
                case "channels", "roles" -> Kind.DISCORD;
                case "ticket" -> switch (action) {
                    case "transcript" -> Kind.EXPORT;
                    case "transcripts" -> Kind.STATISTICS;
                    default -> Kind.READ;
                };
                case "self-role" -> "panel-state".equals(action) ? Kind.READ : Kind.STATISTICS;
                case "leveling" -> switch (action) {
                    case "export" -> Kind.EXPORT;
                    case "members" -> Kind.DISCORD;
                    case "leaderboard", "stats", "audit-logs" -> Kind.STATISTICS;
                    default -> Kind.READ;
                };
                default -> Kind.READ;
            };
        }
        if ("POST".equalsIgnoreCase(method)) {
            if ("welcome".equals(section) && "preview".equals(action)
                    || "ticket".equals(section) && "panel".equals(action)
                    || "leveling".equals(section) && "notifications".equals(action) && "test".equals(detail)) {
                return Kind.NOTIFICATION;
            }
            if ("leveling".equals(section) && "preview".equals(detail)) {
                if ("notifications".equals(action)) return Kind.PREVIEW;
                if ("settings".equals(action)) return Kind.FORMULA;
            }
        }
        return Kind.WRITE;
    }

    @FunctionalInterface
    public interface Handler {
        void run() throws IOException;
    }

    public void guildList(HttpExchange exchange, String user, Handler handler) throws IOException {
        run(exchange, user, Kind.DISCORD, false, handler);
    }

    public void metadata(HttpExchange exchange, String user, Handler handler) throws IOException {
        run(exchange, user, Kind.READ, false, handler);
    }

    public void publicMetadata(HttpExchange exchange, Handler handler) throws IOException {
        long now = System.currentTimeMillis();
        try (var slot = limits.tryAcquire("active:public-metadata", 8, now)) {
            if (!slot.acquired()) {
                reject(exchange, Kind.READ, "public-metadata", 1, true);
            } else if (consume(exchange, Kind.READ, "", "public-metadata", 2_400, now)) {
                handler.run();
            }
        }
    }

    void run(HttpExchange exchange, String user, Kind kind, boolean leveling, Handler handler) throws IOException {
        exchange.getResponseHeaders().set("Cache-Control", "private, no-store");
        exchange.getResponseHeaders().set("X-Dashboard-User", user);
        long now = System.currentTimeMillis();
        String base = kind.writes ? Kind.WRITE.scope : Kind.READ.scope;
        try (var global = limits.tryAcquire("active:global", 32, now);
             var account = limits.tryAcquire("active:user:" + user + ":" + base, 4, now);
             var capacity = kind.parallel == 0 ? null : limits.tryAcquire("active:" + kind.scope, kind.parallel, now)) {
            if (!global.acquired() || !account.acquired() || capacity != null && !capacity.acquired()) {
                String scope = !global.acquired() ? "global" : !account.acquired() ? base : kind.scope;
                reject(exchange, kind, scope, 1, true);
                return;
            }
            if (!consume(exchange, kind, user, base, kind.writes ? 30 : 120, now)
                    || leveling && !kind.writes && !consume(exchange, kind, user, "leveling-read", 90, now)
                    || !base.equals(kind.scope) && !consume(exchange, kind, user, kind.scope, kind.perUser, now)
                    || !consume(exchange, kind, "", "global", 1_200, now)) {
                return;
            }
            long start = System.nanoTime();
            try {
                handler.run();
            } finally {
                long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
                if (millis >= 1_000) {
                    slow.increment();
                    long total = slow.sum();
                    if (total == 1 || total % 32 == 0) {
                        LOGGER.warn("event=DASHBOARD_REQUEST_SLOW apiType={} elapsedMillis={} total={}", kind.scope, millis, total);
                    }
                }
            }
        }
    }

    void runGuild(HttpExchange exchange, long guildId, Kind kind, Handler handler) throws IOException {
        long now = System.currentTimeMillis();
        String guild = Long.toString(guildId);
        String scope = "guild-" + kind.scope;
        if (!kind.writes) {
            if (kind.perGuild == 0 || consume(exchange, kind, guild, scope, kind.perGuild, now)) handler.run();
            return;
        }
        try (var exclusive = limits.tryAcquire("active:guild-write:" + guild, 1, now)) {
            if (!exclusive.acquired()) {
                reject(exchange, kind, "guild-dashboard-write", 1, true);
                return;
            }
            if (!consume(exchange, kind, guild, "guild-dashboard-write", 60, now)
                    || kind != Kind.WRITE && !consume(exchange, kind, guild, scope, kind.perGuild, now)) return;
            owner.dashboardReads().beginGuildWrite(guildId);
            try {
                handler.run();
            } finally {
                owner.dashboardReads().endGuildWrite(guildId);
            }
        }
    }

    private boolean consume(HttpExchange exchange, Kind kind, String key, String scope, int count, long now)
            throws IOException {
        var result = limits.tryConsume(scope + ":" + key, count, MINUTE, now);
        if (!result.allowed()) reject(exchange, kind, scope, result.retryAfterSeconds(), false);
        return result.allowed();
    }

    public void discordRateLimited(HttpExchange exchange, long seconds) throws IOException {
        reject(exchange, Kind.DISCORD, Kind.DISCORD.scope, seconds, false);
    }

    private void reject(HttpExchange exchange, Kind kind, String scope, long seconds, boolean concurrency)
            throws IOException {
        var count = concurrency ? concurrencyLimited : throttled;
        count.increment();
        long total = count.sum();
        // Log the first event and sample sustained bursts. The counters include every rejection.
        if (total == 1 || total % 32 == 0) {
            LOGGER.warn("event={} apiType={} scope={} retryAfterSeconds={} total={}",
                    concurrency ? "DASHBOARD_CONCURRENCY_LIMITED" : "DASHBOARD_RATE_LIMITED",
                    kind.scope, scope, seconds, total);
        }
        exchange.getResponseHeaders().set("Retry-After", Long.toString(seconds));
        owner.sendJson(exchange, 429, DataObject.empty().put("errorCode", "RATE_LIMITED")
                .put("retryAfterSeconds", seconds).put("rateLimitScope", scope));
    }
}
