package com.norule.musicbot.web.controller;

import com.norule.musicbot.domain.honeypot.IpNetwork;
import com.norule.musicbot.domain.honeypot.RequestDetection.Rule;
import com.norule.musicbot.web.infra.WebControlServer;
import com.norule.musicbot.web.ops.WebHoneypotOps;
import com.norule.musicbot.web.security.CsrfProtectionService;
import com.norule.musicbot.web.security.HttpRequestBodyReader;
import com.norule.musicbot.web.service.WebHoneypotAdminService;
import com.sun.net.httpserver.HttpExchange;
import net.dv8tion.jda.api.exceptions.ParsingException;
import net.dv8tion.jda.api.utils.data.DataObject;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Instant;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

public final class WebHoneypotController {
    public static final String PATH = "/api/security/honeypot";
    private static final Set<String> COMMANDS = Set.of("reload", "settings", "whitelist-add", "whitelist-remove",
            "block", "unblock", "sync", "test-cloudflare", "test-notification");

    private final WebControlServer web;
    private final WebHoneypotOps ops;
    private final WebHoneypotAdminService admin;
    private final CsrfProtectionService csrf = new CsrfProtectionService();

    public WebHoneypotController(WebControlServer web, WebHoneypotOps ops) {
        this.web = web;
        this.ops = ops;
        this.admin = new WebHoneypotAdminService(ops);
    }

    public void handle(HttpExchange exchange) throws IOException {
        exchange.getResponseHeaders().set("Cache-Control", "private, no-store");
        exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        if (!PATH.equals(exchange.getRequestURI().getPath()) || !ops.dashboardEnabled()) {
            error(exchange, 404, "NOT_FOUND");
            return;
        }
        var session = web.sessionManager().requireSession(exchange);
        if (session == null) {
            error(exchange, 401, "UNAUTHORIZED");
            return;
        }
        if (!ops.owner(session.userId)) {
            error(exchange, 403, "FORBIDDEN");
            return;
        }
        exchange.getResponseHeaders().set("X-Dashboard-User", session.userId);
        if (!csrf.validate(exchange, session)) {
            error(exchange, 403, "INVALID_CSRF_TOKEN");
            return;
        }
        String method = exchange.getRequestMethod();
        if (!"GET".equals(method) && !"POST".equals(method)) {
            exchange.getResponseHeaders().set("Allow", "GET, POST");
            error(exchange, 405, "METHOD_NOT_ALLOWED");
            return;
        }
        web.dashboardGuard().metadata(exchange, session.userId, () -> {
            try {
                if ("POST".equals(method)) post(exchange, session.userId);
                else get(exchange);
            } catch (HttpRequestBodyReader.RequestBodyTooLargeException tooLarge) {
                error(exchange, 413, "BODY_TOO_LARGE");
            } catch (ParsingException | IllegalArgumentException invalid) {
                error(exchange, 400, "INVALID_REQUEST");
            } catch (SQLException unavailable) {
                error(exchange, 503, "STORAGE_UNAVAILABLE");
            }
        });
    }

    private void post(HttpExchange exchange, String actor) throws IOException {
        String type = exchange.getRequestHeaders().getFirst("Content-Type");
        if (type == null || !"application/json".equals(type.split(";", 2)[0].trim().toLowerCase(Locale.ROOT))) {
            error(exchange, 415, "INVALID_REQUEST");
            return;
        }
        var data = DataObject.fromJson(HttpRequestBodyReader.readBodyLimited(exchange, 8192));
        String operation = data.getString("operation", "");
        if (!COMMANDS.contains(operation)) throw new IllegalArgumentException("INVALID_OPERATION");
        String job = ops.submit(actor, operation, data.toMap());
        if (job.isEmpty()) {
            exchange.getResponseHeaders().set("Retry-After", "2");
            error(exchange, 429, "BUSY");
        } else {
            web.sendJson(exchange, 202, DataObject.empty().put("job", job));
        }
    }

    private void get(HttpExchange exchange) throws IOException, SQLException {
        Map<String, String> params = query(exchange.getRequestURI().getRawQuery());
        String view = params.getOrDefault("view", "summary");
        if ("access".equals(view)) {
            web.sendJson(exchange, 200, DataObject.empty().put("allowed", true));
            return;
        }
        if ("job".equals(view)) {
            var job = ops.job(params.getOrDefault("id", ""));
            if (job == null) error(exchange, 404, "NOT_FOUND");
            else web.sendJson(exchange, 200, DataObject.empty().put("status", job.status()).put("code", job.code()));
            return;
        }
        int offset = integer(params, "offset", 0, 0, 100_000);
        int limit = integer(params, "limit", 25, 1, 100);
        String ip = params.getOrDefault("ip", "").trim();
        if (!ip.isEmpty()) ip = IpNetwork.literal(ip).getHostAddress();
        String rule = params.getOrDefault("rule", "");
        if (!rule.isEmpty()) Rule.byId(rule);
        long now = Instant.now().getEpochSecond();
        long from = seconds(params, "from", 0, now);
        long to = seconds(params, "to", now, now);
        if (from > to) throw new IllegalArgumentException("INVALID_RANGE");
        switch (view) {
            case "summary" -> web.sendJson(exchange, 200, admin.summary(now));
            case "events" -> web.sendJson(exchange, 200, page(ops.repository().events(from, to, ip, rule, limit + 1, offset),
                    limit, WebHoneypotAdminService::event));
            case "blocks" -> web.sendJson(exchange, 200, page(ops.repository().history(limit + 1, offset), limit,
                    WebHoneypotAdminService::block));
            case "events-csv" -> csv(exchange, "honeypot-events.csv", admin.eventCsv(from, to, ip, rule));
            case "blocks-csv" -> csv(exchange, "honeypot-blocks.csv", admin.blockCsv());
            default -> error(exchange, 404, "NOT_FOUND");
        }
    }

    private static <T> DataObject page(java.util.List<T> rows, int limit, Function<T, DataObject> serialize) {
        return DataObject.empty().put("items", rows.stream().limit(limit).map(serialize).map(DataObject::toMap).toList())
                .put("hasMore", rows.size() > limit);
    }

    private void error(HttpExchange exchange, int status, String code) throws IOException {
        web.sendJson(exchange, status, DataObject.empty().put("error", code).put("errorCode", code));
    }

    private static void csv(HttpExchange exchange, String filename, String content) throws IOException {
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/csv; charset=UTF-8");
        exchange.getResponseHeaders().set("Content-Disposition", "attachment; filename=" + filename);
        exchange.sendResponseHeaders(200, bytes.length);
        try (var stream = exchange.getResponseBody()) {
            stream.write(bytes);
        } finally {
            exchange.close();
        }
    }

    private static Map<String, String> query(String raw) {
        var params = new HashMap<String, String>();
        if (raw == null || raw.isEmpty()) return params;
        if (raw.length() > 1024) throw new IllegalArgumentException("QUERY_LIMIT");
        for (String pair : raw.split("&", 12)) {
            String[] parts = pair.split("=", 2);
            if (parts.length == 2) params.put(parts[0], URLDecoder.decode(parts[1], StandardCharsets.UTF_8));
        }
        return params;
    }

    private static long seconds(Map<String, String> params, String key, long fallback, long now) {
        long value = Long.parseLong(params.getOrDefault(key, String.valueOf(fallback)));
        if (value < 0 || value > now + 86_400) throw new IllegalArgumentException("INVALID_TIME");
        return value;
    }

    private static int integer(Map<String, String> params, String key, int fallback, int min, int max) {
        int value = Integer.parseInt(params.getOrDefault(key, Integer.toString(fallback)));
        if (value < min || value > max) throw new IllegalArgumentException("INVALID_PAGE");
        return value;
    }
}
