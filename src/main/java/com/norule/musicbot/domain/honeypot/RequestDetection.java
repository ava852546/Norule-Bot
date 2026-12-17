package com.norule.musicbot.domain.honeypot;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

public final class RequestDetection {
    public static final String TRAP = "/.norule-diagnostic/status";
    private static final int MAX_PATH = 2048;
    private static final int MAX_QUERY = 4096;
    private static final Set<String> OAUTH = Set.of("/auth/login", "/auth/callback", "/auth/logout");
    private static final Set<String> FREE_TEXT_ROUTES = Set.of("/api/short", "/api/minecraft/status");
    private static final Set<String> DASHBOARD_API = Set.of("/api/guilds", "/api/me", "/api/bot", "/api/web/i18n");
    private static final Set<String> PUBLIC_SIGNATURE_PATHS = Set.of(
            "/.env", "/.git/config", "/.git/head", "/wp-config.php", "/wp-login.php", "/wp-admin",
            "/wp-admin/install.php", "/xmlrpc.php", "/admin", "/phpmyadmin", TRAP);
    private static final Set<String> SAFE_METHODS = Set.of("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE",
            "OPTIONS", "TRACE", "CONNECT");
    private static final Pattern SENSITIVE = Pattern.compile(
            "(?:^|/)(?:\\.env(?:\\.[a-z0-9_.-]{1,128})?|\\.git|\\.svn|\\.hg|\\.aws|\\.ssh|\\.docker|\\.npmrc|"
                    + "wp-config\\.php(?:\\.[a-z]+)?|config\\.(?:yml|yaml|ini|php)|[^/]{1,64}\\.(?:bak|sql))(?:/|$)");
    private static final Pattern WORDPRESS = Pattern.compile(
            "(?:^|/)(?:wp-admin|wp-login\\.php|wp-includes|xmlrpc\\.php)(?:/|$)");
    private static final Pattern WEBSHELL = Pattern.compile("(?:^|/)(?:[a-z0-9_-]*shell|c99|r57|wso)\\.php(?:/|$)");
    private static final Pattern ADMIN = Pattern.compile("^/(?:admin|administrator|phpmyadmin|adminer\\.php|pma|manager/html)(?:/|$)");
    private static final Pattern PHP = Pattern.compile("\\.php(?:/|$)");
    private static final Pattern SQL = Pattern.compile("\\bunion\\s+(?:all\\s+)?select\\b|\\b(?:sleep|benchmark|pg_sleep)\\s*\\(");
    private static final Pattern SCRIPT = Pattern.compile("<\\s*script(?:\\s|>)|<\\s*(?:svg|img)\\b[^>]{0,256}\\bon\\w{1,32}\\s*=");
    private static final Pattern COMMAND = Pattern.compile("(?:^|[/;\\s])(?:bin/(?:ba)?sh|powershell\\.exe)(?:$|[;\\s])");
    private static final Pattern CONTROL = Pattern.compile("[\\x00-\\x1f\\x7f]");
    private static final Pattern GUILD_ROUTE = Pattern.compile("^/api/guild/[0-9]{1,20}/[^/]{1,40}(?:/.*)?$");
    private static final Pattern ENCODED_BYTE = Pattern.compile("%[a-fA-F0-9]{2}");

    public enum Rule {
        WORDPRESS("wordpress", 40, "/wp-admin"),
        SENSITIVE("sensitive-files", 100, "/[sensitive-file]"),
        PHP("php-scanning", 40, "/[php]"),
        TRAVERSAL("path-traversal", 100, "/[traversal]"),
        SQL("sql-injection", 80, "/[query-redacted]"),
        XSS("xss", 60, "/[query-redacted]"),
        RCE("rce", 100, "/[command-probe]"),
        WEBSHELL("webshell", 100, "/[webshell]"),
        ADMIN("admin-scanning", 30, "/[admin]"),
        API("api-scanning", 30, "/api/[unknown]"),
        OAUTH("oauth-abuse", 20, "/auth/[oauth]"),
        TRAP("honeypot-hit", 100, RequestDetection.TRAP),
        MALFORMED("malformed-request", 20, "/[malformed]");

        private final String id;
        private final int score;
        private final String safePath;

        Rule(String id, int score, String safePath) {
            this.id = id;
            this.score = score;
            this.safePath = safePath;
        }

        public String id() { return id; }
        public int score() { return score; }
        public String safePath() { return safePath; }

        public static Rule byId(String id) {
            return Arrays.stream(values()).filter(rule -> rule.id.equals(id)).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("INVALID_RULE"));
        }
    }

    public record Result(String method, Rule rule, String pathKey, boolean trap, boolean oauth, boolean apiCandidate) {
        public String sanitizedPath(Rule matched) {
            return PUBLIC_SIGNATURE_PATHS.contains(pathKey) ? pathKey : matched.safePath();
        }
    }

    public Result inspect(String method, String rawPath, String rawQuery, Set<Rule> enabled) {
        String safeMethod = method != null && SAFE_METHODS.contains(method) ? method : "OTHER";
        if (rawPath == null || rawPath.length() > MAX_PATH) {
            return new Result(safeMethod, enabled.contains(Rule.MALFORMED) ? Rule.MALFORMED : null,
                    Rule.MALFORMED.safePath(), false, false, false);
        }
        try {
            String path = decode(rawPath, false).replace('\\', '/');
            boolean trap = path.equals(TRAP);
            boolean oauth = OAUTH.contains(path);
            Rule rule = select(path, rawQuery, enabled, trap, oauth);
            boolean api = unknownApi(path);
            return new Result(safeMethod, rule, path, trap && enabled.contains(Rule.TRAP), oauth, api);
        } catch (IllegalArgumentException malformed) {
            return new Result(safeMethod, enabled.contains(Rule.MALFORMED) ? Rule.MALFORMED : null,
                    Rule.MALFORMED.safePath(), false, false, false);
        }
    }

    private static Rule select(String path, String query, Set<Rule> enabled, boolean trap, boolean oauth) {
        if (trap) {
            return enabled.contains(Rule.TRAP) ? Rule.TRAP : null;
        }
        if (oauth || FREE_TEXT_ROUTES.contains(path)) {
            return null;
        }
        if (path.startsWith("/web/") && !Arrays.asList(path.split("/", -1)).contains("..")) {
            return null;
        }
        List<Rule> matches = new java.util.ArrayList<>();
        if (CONTROL.matcher(path).find()) {
            matches.add(Rule.MALFORMED);
        }
        if (Arrays.asList(path.split("/", -1)).contains("..")) {
            matches.add(Rule.TRAVERSAL);
        }
        if (SENSITIVE.matcher(path).find()) matches.add(Rule.SENSITIVE);
        if (WORDPRESS.matcher(path).find()) matches.add(Rule.WORDPRESS);
        if (WEBSHELL.matcher(path).find()) matches.add(Rule.WEBSHELL);
        if (PHP.matcher(path).find()) matches.add(Rule.PHP);
        if (ADMIN.matcher(path).find()) matches.add(Rule.ADMIN);
        if (COMMAND.matcher(path).find()) matches.add(Rule.RCE);
        // Only inspect query syntax on unfamiliar paths. Normal application parameters may contain arbitrary text.
        if (query != null && query.length() <= MAX_QUERY && unknownApi(path)) {
            String decoded = decode(query, true);
            if (SQL.matcher(decoded).find()) matches.add(Rule.SQL);
            if (SCRIPT.matcher(decoded).find()) matches.add(Rule.XSS);
            if (COMMAND.matcher(decoded).find()) matches.add(Rule.RCE);
        }
        return matches.stream().filter(enabled::contains).max(Comparator.comparingInt(Rule::score)).orElse(null);
    }

    private static boolean unknownApi(String path) {
        return path.startsWith("/api/") && !FREE_TEXT_ROUTES.contains(path) && !DASHBOARD_API.contains(path)
                && !path.equals("/api/security/honeypot") && !GUILD_ROUTE.matcher(path).matches();
    }

    private static String decode(String input, boolean query) {
        String value = input;
        if (query || value.contains("%")) {
            value = URLDecoder.decode(query ? value : value.replace("+", "%2B"), StandardCharsets.UTF_8);
            if (ENCODED_BYTE.matcher(value).find()) {
                // A plus decoded in the first pass was a literal plus.
                value = URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8);
            }
        }
        return value.toLowerCase(Locale.ROOT);
    }
}
