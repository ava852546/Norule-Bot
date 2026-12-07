package com.norule.musicbot.web.service;

import com.norule.musicbot.ShortUrlService;
import com.norule.musicbot.config.BotConfig;
import com.norule.musicbot.config.GuildSettingsService;
import com.norule.musicbot.domain.stats.GuildActivityRepository;
import com.norule.musicbot.i18n.I18nService;
import com.norule.musicbot.service.stats.GuildActivityService;
import com.norule.musicbot.shorturl.ShortUrlRepository;
import com.norule.musicbot.web.infra.WebControlServer;
import com.norule.musicbot.web.infra.WebSettings;
import com.norule.musicbot.web.session.WebSessionManager;
import com.sun.net.httpserver.HttpServer;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.requests.restaction.CacheRestAction;
import net.dv8tion.jda.api.utils.data.DataObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class DashboardTrafficTest {
    @Test
    void sharesStatisticsQuotaAcrossTabsRoutesAndGuilds(@TempDir Path directory) throws Exception {
        try (var dashboard = new Dashboard(directory)) {
            for (int i = 0; i < 20; i++) {
                var response = dashboard.get(i % 2 == 0 ? "first" : "second",
                        "/api/guild/" + (i % 2 + 1) + "/analytics?days=7");
                assertEquals(200, response.statusCode());
            }
            var rejected = dashboard.get("second", "/api/guild/2/leveling/leaderboard?page=2");
            assertLimited(rejected, "statistics");
            assertEquals(2, dashboard.reportLoads.get(), "Twenty requests for two distinct guild reports");
            assertEquals(200, dashboard.get("first", "/api/guild/1/settings/general").statusCode());
            assertEquals(200, dashboard.get("other", "/api/guild/2/analytics?days=7").statusCode());
            assertEquals(2, dashboard.reportLoads.get());

            for (int i = 0; i < 3; i++) {
                assertEquals(200, dashboard.get("first", "/api/guild/1/analytics?days=7&format=csv").statusCode());
            }
            assertLimited(dashboard.get("second", "/api/guild/2/leveling/export?format=json"), "export");
            assertLimited(dashboard.get("other", "/api/guild/1/analytics?format=csv"), "guild-export");
            assertEquals(200, dashboard.get("other", "/api/guild/2/analytics?days=7").statusCode());
        }
    }

    @Test
    void coalescesSimultaneousAdministratorsWithoutSharingChannelPermissions(@TempDir Path directory) throws Exception {
        try (var dashboard = new Dashboard(directory)) {
            dashboard.reportGate = new CountDownLatch(1);
            try {
                var first = dashboard.getAsync("first", "/api/guild/1/analytics?days=7");
                assertTrue(dashboard.reportEntered.await(4, TimeUnit.SECONDS));
                var second = dashboard.getAsync("other", "/api/guild/1/analytics?days=7");
                assertTrue(dashboard.twoActorsAuthorized.await(4, TimeUnit.SECONDS));
                assertEquals(1, dashboard.reportLoads.get());
                dashboard.reportGate.countDown();
                assertTrue(first.get(4, TimeUnit.SECONDS).body().contains("restricted"));
                var restrictedViewer = second.get(4, TimeUnit.SECONDS);
                assertEquals(200, restrictedViewer.statusCode());
                assertFalse(restrictedViewer.body().contains("restricted"));
                assertEquals(1, dashboard.reportLoads.get());
            } finally {
                dashboard.reportGate.countDown();
            }
        }
    }

    @Test
    void filtersSharedReportOnEveryRequestAndLoadsUpdatedSettingsImmediately(@TempDir Path directory) throws Exception {
        try (var dashboard = new Dashboard(directory)) {
            assertTrue(dashboard.get("first", "/api/guild/1/analytics?days=7").body().contains("restricted"));
            assertFalse(dashboard.get("other", "/api/guild/1/analytics?days=7").body().contains("restricted"));
            assertEquals(403, dashboard.get("forbidden", "/api/guild/1/analytics?days=7").statusCode());
            assertTrue(dashboard.get("first", "/api/guild/1/analytics?days=7").body().contains("restricted"));
            assertFalse(dashboard.get("first", "/api/guild/2/analytics?days=7").body().contains("restricted"));
            assertEquals(2, dashboard.reportLoads.get());

            String url = "/api/guild/1/settings/notifications";
            var before = DataObject.fromJson(dashboard.get("first", url).body()).getObject("notifications").getBoolean("enabled");
            var update = DataObject.empty().put("notifications", DataObject.empty().put("enabled", !before)).toString();
            assertEquals(403, dashboard.send("other", "/api/guild/1/settings", "", "wrong").statusCode());
            var saved = dashboard.send("first", "/api/guild/1/settings", update, "csrf");
            assertEquals(200, saved.statusCode(), saved.body());
            var refreshed = DataObject.fromJson(dashboard.get("other", url).body()).getObject("notifications").getBoolean("enabled");
            assertNotEquals(before, refreshed);
        }
    }

    @Test
    void guildPermissionsDoNotExposeProcessHealthOrMusicMetrics(@TempDir Path directory) throws Exception {
        try (var dashboard = new Dashboard(directory)) {
            for (String session : List.of("first", "other")) {
                assertEquals(404, dashboard.get(session, "/api/guild/1/health").statusCode());
                assertEquals(404, dashboard.get(session, "/api/guild/1/stats/music").statusCode());
            }
        }
    }

    @Test
    void boundsSameAccountConcurrentReadsAndMergesMockDiscordMemberLookup(@TempDir Path directory) throws Exception {
        try (var dashboard = new Dashboard(directory)) {
            var member = new CompletableFuture<Member>();
            dashboard.pendingMember = member;
            var started = dashboard.getAsync("first", "/api/guild/1/settings/general");
            assertTrue(dashboard.restStarted.await(5, TimeUnit.SECONDS));
            var requests = List.of(
                    dashboard.getAsync("second", "/api/guild/1/settings/general"),
                    dashboard.getAsync("first", "/api/guild/1/settings/general"),
                    dashboard.getAsync("first", "/api/guild/1/settings/general"),
                    dashboard.getAsync("second", "/api/guild/1/settings/general"));
            @SuppressWarnings("unchecked")
            var rejected = (HttpResponse<String>) CompletableFuture.anyOf(requests.toArray(CompletableFuture[]::new))
                    .get(4, TimeUnit.SECONDS);
            assertLimited(rejected, "dashboard-read");
            assertEquals(1, dashboard.discordCalls.get());
            member.complete(dashboard.member(5));
            assertEquals(200, started.get(4, TimeUnit.SECONDS).statusCode());
            int accepted = 0;
            for (var request : requests) if (request.get(4, TimeUnit.SECONDS).statusCode() == 200) accepted++;
            assertEquals(3, accepted);
            assertEquals(1, dashboard.discordCalls.get());
            dashboard.pendingMember = null;
            assertEquals(200, dashboard.get("first", "/api/guild/1/settings/general").statusCode());
        }
    }

    private static void assertLimited(HttpResponse<String> response, String scope) {
        assertEquals(429, response.statusCode(), response.body());
        var body = DataObject.fromJson(response.body());
        assertEquals("RATE_LIMITED", body.getString("errorCode"));
        assertEquals(scope, body.getString("rateLimitScope"));
        assertTrue(body.getLong("retryAfterSeconds") >= 1);
        assertEquals(Long.toString(body.getLong("retryAfterSeconds")), response.headers().firstValue("Retry-After").orElseThrow());
    }

    private static final class Dashboard implements AutoCloseable {
        private final WebControlServer owner;
        private final HttpServer server;
        private final java.util.concurrent.ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
        private final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        private final AtomicInteger reportLoads = new AtomicInteger();
        private final AtomicInteger discordCalls = new AtomicInteger();
        private final CountDownLatch restStarted = new CountDownLatch(1);
        private final CountDownLatch reportEntered = new CountDownLatch(1);
        private final CountDownLatch twoActorsAuthorized = new CountDownLatch(2);
        private volatile CountDownLatch reportGate;
        private volatile CompletableFuture<Member> pendingMember;

        Dashboard(Path directory) throws Exception {
            var config = new BotConfig("", null, "&", false, null, null, null, null, "en", 0, 0,
                    null, null, null, null, null, null, null, null, null, null, null, null, null);
            var jda = proxy(JDA.class, (self, method, args) -> switch (method.getName()) {
                case "getStatus" -> JDA.Status.CONNECTED;
                case "getGuildById" -> guild((long) args[0]);
                default -> throw new AssertionError(method);
            });
            owner = new WebControlServer(jda, null, new GuildSettingsService(directory.resolve("guilds"), config),
                    null, null, new ShortUrlService(proxy(ShortUrlRepository.class, (self, method, args) -> null)),
                    () -> new WebSettings(false, 60000, "", 60, "", "", ""), null,
                    () -> directory.toString(), I18nService.load(directory.resolve("lang"), "en"));
            var repository = proxy(GuildActivityRepository.class, (self, method, args) -> {
                assertEquals("read", method.getName());
                reportLoads.incrementAndGet();
                if (reportGate != null) {
                    reportEntered.countDown();
                    assertTrue(reportGate.await(5, TimeUnit.SECONDS));
                }
                var channels = (long) args[0] == 1 ? List.of(new GuildActivityRepository.Channel(20, 1, 0)) : List.<GuildActivityRepository.Channel>of();
                return new GuildActivityRepository.Snapshot(List.of(), List.of(), channels, List.of());
            });
            owner.setGuildActivityService(new GuildActivityService(repository));
            session("first", "5");
            session("second", "5");
            session("other", "6");
            session("forbidden", "7");
            var service = new GuildSettingsWebService(owner);
            server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 16);
            server.createContext("/api/guild/", exchange -> {
                try {
                    service.handleApiGuildRoute(exchange);
                } catch (RuntimeException | AssertionError failure) {
                    failure.printStackTrace();
                    owner.sendJson(exchange, 500, DataObject.empty().put("error", failure.toString()));
                }
            });
            server.setExecutor(workers);
            server.start();
        }

        private void session(String key, String userId) {
            owner.sessionManager().sessions().put(key,
                    new WebSessionManager.WebSession(userId, "", "", "", "csrf", System.currentTimeMillis() + 60_000));
        }

        private Guild guild(long guild) {
            return proxy(Guild.class, (self, method, args) -> switch (method.getName()) {
                case "getIdLong" -> guild;
                case "getId" -> Long.toString(guild);
                case "getMemberById" -> pendingMember == null ? member((long) args[0]) : null;
                case "getGuildChannelById" -> proxy(TextChannel.class, (channel, call, values) -> switch (call.getName()) {
                    case "getId" -> "20";
                    case "getIdLong" -> 20L;
                    case "getName" -> "restricted";
                    default -> throw new AssertionError(call);
                });
                case "retrieveMemberById" -> proxy(CacheRestAction.class, (action, call, values) -> switch (call.getName()) {
                    case "useCache", "timeout" -> action;
                    case "submit" -> {
                        discordCalls.incrementAndGet();
                        restStarted.countDown();
                        yield pendingMember;
                    }
                    default -> throw new AssertionError(call);
                });
                default -> throw new AssertionError(method);
            });
        }

        private Member member(long userId) {
            return proxy(Member.class, (self, method, args) -> switch (method.getName()) {
                case "hasPermission" -> {
                    if (args.length == 1 && reportGate != null) twoActorsAuthorized.countDown();
                    yield args.length == 1 ? userId != 7L : userId == 5L;
                }
                default -> throw new AssertionError(method);
            });
        }

        private HttpRequest.Builder request(String session, String path) {
            return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + path))
                    .header("Cookie", "norule_session=" + session).timeout(Duration.ofSeconds(8));
        }

        HttpResponse<String> get(String session, String path) throws Exception {
            return client.send(request(session, path).GET().build(), HttpResponse.BodyHandlers.ofString());
        }

        CompletableFuture<HttpResponse<String>> getAsync(String session, String path) {
            return client.sendAsync(request(session, path).GET().build(), HttpResponse.BodyHandlers.ofString());
        }

        HttpResponse<String> send(String session, String path, String body, String csrf) throws Exception {
            return client.send(request(session, path).header("X-CSRF-Token", csrf)
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
        }

        @Override
        public void close() {
            if (pendingMember != null) pendingMember.cancel(true);
            server.stop(0);
            workers.close();
            client.close();
            owner.shutdown();
        }
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }
}
