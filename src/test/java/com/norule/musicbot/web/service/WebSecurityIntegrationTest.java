package com.norule.musicbot.web.service;

import com.norule.musicbot.ShortUrlService;
import com.norule.musicbot.config.HoneypotConfigFile;
import com.norule.musicbot.discord.bot.service.honeypot.WebHoneypotDiscord;
import com.norule.musicbot.domain.honeypot.RequestDetection.Rule;
import com.norule.musicbot.shorturl.ShortUrlRepository;
import com.norule.musicbot.storage.sqlite.SqliteDatabase;
import com.norule.musicbot.storage.sqlite.WebHoneypotRepository;
import com.norule.musicbot.web.TestHttpExchange;
import com.norule.musicbot.web.controller.WebHoneypotController;
import com.norule.musicbot.web.infra.WebControlServer;
import com.norule.musicbot.web.infra.WebSettings;
import com.norule.musicbot.web.ops.WebHoneypotOps;
import com.norule.musicbot.web.session.WebSessionManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.ApplicationInfo;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.requests.RestAction;
import net.dv8tion.jda.api.utils.data.DataObject;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WebSecurityIntegrationTest {
    @Test
    void pendingLoginRequiresPostBodyProofAndCallbackRequiresBrowserCookie() throws Exception {
        WebControlServer owner = newOwner();
        try {
            WebSessionService sessions = new WebSessionService(owner.sessionManager());
            WebAuthService auth = new WebAuthService(owner, sessions);
            String request = sessions.issuePendingLogin("/dashboard", "source-device", System.currentTimeMillis() + 60_000);
            TestHttpExchange stolenLink = new TestHttpExchange("GET", "/auth/login?request=" + request, null);
            auth.handleAuthLogin(stolenLink);
            assertEquals(401, stolenLink.responseCode());
            TestHttpExchange wrongProof = new TestHttpExchange("POST", "/auth/login?request=" + request,
                    "browserProof=attacker".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            auth.handleAuthLogin(wrongProof);
            assertEquals(401, wrongProof.responseCode());
            TestHttpExchange login = new TestHttpExchange("POST", "/auth/login?request=" + request,
                    "browserProof=source-device".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            auth.handleAuthLogin(login);
            assertTrue(login.responseCode() >= 300 && login.responseCode() < 400);
            assertTrue(login.getResponseHeaders().getFirst("Set-Cookie").contains("HttpOnly"));
            String state = owner.parseUrlEncoded(java.net.URI.create(login.getResponseHeaders().getFirst("Location")).getRawQuery()).get("state");
            TestHttpExchange stolenCallback = new TestHttpExchange("GET", "/auth/callback?state=" + state + "&code=attacker", null);
            auth.handleAuthCallback(stolenCallback);
            assertEquals(401, stolenCallback.responseCode());
            assertTrue(owner.sessionManager().sessions().isEmpty());
            TestHttpExchange replay = new TestHttpExchange("POST", "/auth/login?request=" + request,
                    "browserProof=source-device".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            auth.handleAuthLogin(replay);
            assertEquals(401, replay.responseCode());
            TestHttpExchange directLogin = new TestHttpExchange("GET", "/auth/login", null);
            auth.handleAuthLogin(directLogin);
            assertTrue(directLogin.responseCode() >= 300 && directLogin.responseCode() < 400);
            owner.shortUrlService().updateOptions(new ShortUrlService.Options(
                    true, 60_000, 60_000, "https://short.example.com", 7, false));
            TestHttpExchange crossOrigin = new TestHttpExchange("GET",
                    "/auth/login?returnTo=https%3A%2F%2Fshort.example.com%2Fmy", null);
            auth.handleAuthLogin(crossOrigin);
            java.net.URI destination = java.net.URI.create(crossOrigin.getResponseHeaders().getFirst("Location"));
            assertEquals("short.example.com", destination.getHost());
            assertEquals("/api/short/session/login", destination.getPath());
            assertEquals("https://short.example.com/my", owner.parseUrlEncoded(destination.getRawQuery()).get("returnTo"));
        } finally {
            owner.shutdown();
        }
    }

    @Test
    void numberChainResetWithoutCsrfStopsBeforeMutation() throws Exception {
        WebControlServer owner = newOwner();
        try {
            putSession(owner, "session-a", "csrf-a");
            TestHttpExchange exchange = new TestHttpExchange(
                    "POST", "/api/guild/123/number-chain/reset", null)
                    .header("Cookie", "norule_session=session-a");

            new GuildSettingsWebService(owner).handleApiGuildRoute(exchange);

            assertEquals(403, exchange.responseCode());
            assertTrue(exchange.responseBodyUtf8().contains("INVALID_CSRF_TOKEN"));
        } finally {
            owner.shutdown();
        }
    }

    @Test
    void apiMeReturnsTheSessionTokenWithoutCaching() throws Exception {
        WebControlServer owner = newOwner();
        try {
            putSession(owner, "session-a", "csrf-a");
            TestHttpExchange exchange = new TestHttpExchange("GET", "/api/me", null)
                    .header("Cookie", "norule_session=session-a");

            new WebAuthService(owner, new WebSessionService(owner.sessionManager())).handleApiMe(exchange);

            assertEquals(200, exchange.responseCode());
            assertEquals("private, no-store", exchange.getResponseHeaders().getFirst("Cache-Control"));
            assertTrue(exchange.responseBodyUtf8().contains("\"csrfToken\":\"csrf-a\""));
        } finally {
            owner.shutdown();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void securityCenterRequiresTheApplicationOwnerSessionAndPostCsrf(boolean invalidProof, @TempDir Path directory) throws Exception {
        var appOwner = proxy(User.class, (self, method, args) -> "123");
        var application = proxy(ApplicationInfo.class, (self, method, args) ->
                "getOwner".equals(method.getName()) ? appOwner : null);
        var action = proxy(RestAction.class, (self, method, args) -> {
            if ("timeout".equals(method.getName())) return self;
            if ("queue".equals(method.getName())) {
                @SuppressWarnings("unchecked")
                Consumer<ApplicationInfo> success = (Consumer<ApplicationInfo>) args[0];
                success.accept(application);
            }
            return null;
        });
        var jda = proxy(JDA.class, (self, method, args) -> "retrieveApplicationInfo".equals(method.getName()) ? action : null);
        var repository = new WebHoneypotRepository(new SqliteDatabase(directory.resolve("shared.db")));
        var web = newOwner();
        try (var ops = new WebHoneypotOps(new HoneypotConfigFile(directory.resolve("honeypot.yml"),
                name -> invalidProof && "NORULE_HONEYPOT_EDGE_PROOF".equals(name) ? "invalid-proof" : null), repository,
                new WebHoneypotDiscord(jda, () -> null, () -> "en"), () -> "https://dash.example.com")) {
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            while ((!ops.health().storage() || !ops.owner("123")) && System.nanoTime() < deadline) Thread.sleep(10);
            assertTrue(ops.health().storage());
            assertTrue(ops.owner("123"));
            var controller = new WebHoneypotController(web, ops);
            String path = WebHoneypotController.PATH;
            putSession(web, "owner", "csrf");
            web.sessionManager().sessions().put("other", new WebSessionManager.WebSession(
                    "456", "nonowner", "", "", "csrf", System.currentTimeMillis() + 60_000L));
            var anonymous = new TestHttpExchange("GET", path, null);
            controller.handle(anonymous);
            assertEquals(401, anonymous.responseCode());
            var other = new TestHttpExchange("GET", path, null).header("Cookie", "norule_session=other");
            controller.handle(other);
            assertEquals(403, other.responseCode());
            var ownerGet = new TestHttpExchange("GET", path, null).header("Cookie", "norule_session=owner");
            repository.record(Instant.now().getEpochSecond(), "9.9.9.9", true, "GET", Rule.SENSITIVE, "/.env", "probe",
                    ops.settings().scoring(), false, true, false);
            controller.handle(ownerGet);
            assertEquals(200, ownerGet.responseCode());
            var summary = DataObject.fromJson(ownerGet.responseBodyUtf8());
            var health = summary.getObject("health");
            assertEquals("monitor", health.getString("configuredMode"));
            assertEquals("monitor", health.getString("effectiveMode"));
            assertEquals(invalidProof ? "EDGE_PROOF_INVALID" : "", health.getString("reason"));
            assertEquals("TOKEN_MISSING", health.getString("cloudflare"));
            var access = new TestHttpExchange("GET", path + "?view=access", null).header("Cookie", "norule_session=owner");
            controller.handle(access);
            assertEquals(200, access.responseCode());
            assertTrue(DataObject.fromJson(access.responseBodyUtf8()).getBoolean("allowed"));
            assertEquals(1, summary.getArray("trend24h").length());
            var events = new TestHttpExchange("GET", path + "?view=events", null).header("Cookie", "norule_session=owner");
            controller.handle(events);
            assertEquals("/.env", DataObject.fromJson(events.responseBodyUtf8()).getArray("items").getObject(0).getString("path"));
            byte[] update = "{\"operation\":\"settings\",\"threshold\":150}".getBytes(StandardCharsets.UTF_8);
            var withoutCsrf = new TestHttpExchange("POST", path, update).header("Cookie", "norule_session=owner");
            controller.handle(withoutCsrf);
            assertEquals(403, withoutCsrf.responseCode());
            var withCsrf = new TestHttpExchange("POST", path, update).header("Cookie", "norule_session=owner")
                    .header("X-CSRF-Token", "csrf").header("Content-Type", "application/json");
            controller.handle(withCsrf);
            assertEquals(202, withCsrf.responseCode());
            String id = DataObject.fromJson(withCsrf.responseBodyUtf8()).getString("job");
            while ("queued".equals(ops.job(id).status()) && System.nanoTime() < deadline) Thread.sleep(10);
            assertEquals("done", ops.job(id).status());
            assertEquals(150, ops.settings().scoring().threshold());
            String whitelistJob = ops.submit("123", "whitelist-add", java.util.Map.of("network", "9.9.9.9"));
            deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            while ("queued".equals(ops.job(whitelistJob).status()) && System.nanoTime() < deadline) Thread.sleep(10);
            assertEquals("done", ops.job(whitelistJob).status());
            assertEquals(java.util.List.of("9.9.9.9/32"), repository.whitelist());
        } finally {
            web.shutdown();
        }
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }

    private WebControlServer newOwner() {
        return new WebControlServer(
                null,
                null,
                null,
                null,
                null,
                new ShortUrlService(new EmptyShortUrlRepository()),
                () -> new WebSettings(false, 60_000, "https://dash.example.com", 60, "", "", ""),
                null,
                () -> "lang",
                null
        );
    }

    private void putSession(WebControlServer owner, String sessionId, String csrfToken) {
        owner.sessionManager().sessions().put(sessionId, new WebSessionManager.WebSession(
                "123", "user", "", "access-token", csrfToken,
                System.currentTimeMillis() + 60_000L));
    }

    private static final class EmptyShortUrlRepository implements ShortUrlRepository {
        @Override
        public ShortUrlService.ShortUrlEntry findByCode(String code) { return null; }

        @Override
        public ShortUrlService.ShortUrlEntry findActiveByTarget(String target, long nowMillis) { return null; }

        @Override
        public void save(ShortUrlService.ShortUrlEntry entry) { }

        @Override
        public void deleteByCode(String code) { }

        @Override
        public int cleanupExpired(long nowMillis) { return 0; }

        @Override
        public long incrementViewCount(String code) { return 0L; }

        @Override
        public Long findLogChannelId() { return null; }

        @Override
        public void saveLogChannelId(Long channelId) { }
    }
}
