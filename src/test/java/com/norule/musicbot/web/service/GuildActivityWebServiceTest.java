package com.norule.musicbot.web.service;

import com.norule.musicbot.ShortUrlService;
import com.norule.musicbot.domain.stats.SqliteMessageStatsRepository;
import com.norule.musicbot.service.stats.GuildActivityService;
import com.norule.musicbot.shorturl.ShortUrlRepository;
import com.norule.musicbot.web.TestHttpExchange;
import com.norule.musicbot.web.infra.WebControlServer;
import com.norule.musicbot.web.infra.WebSettings;
import com.norule.musicbot.web.session.WebSessionManager;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.entities.channel.concrete.ThreadChannel;
import net.dv8tion.jda.api.entities.channel.middleman.GuildChannel;
import net.dv8tion.jda.api.utils.data.DataObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class GuildActivityWebServiceTest {
    @TempDir Path temp;
    boolean manageServer;

    @Test
    void channelVisibilityRequiresViewPermissionAndPrivateThreadAccess() {
        var ordinaryChannel = channel(10, "public");
        var hiddenChannel = channel(20, "restricted");
        var privateThread = proxy(ThreadChannel.class, (o, method, args) -> switch (method.getName()) {
            case "isPublic" -> false;
            case "getThreadMemberById" -> null;
            default -> throw new AssertionError(method.getName());
        });
        var viewer = proxy(Member.class, (o, method, args) -> switch (method.getName()) {
            case "getIdLong" -> 5L;
            case "hasPermission" -> args[0] != hiddenChannel && ((Permission[]) args[1])[0] == Permission.VIEW_CHANNEL;
            default -> throw new AssertionError(method.getName());
        });
        assertTrue(GuildActivityWebService.canView(viewer, ordinaryChannel));
        assertFalse(GuildActivityWebService.canView(viewer, hiddenChannel));
        assertFalse(GuildActivityWebService.canView(viewer, privateThread));
        assertFalse(GuildActivityWebService.canView(viewer, null));
    }

    @Test
    void csvUsesUtf8BomEscapesChannelNamesAndIncludesEveryActivitySection() {
        var stats = new SqliteMessageStatsRepository(temp.resolve("export.db"));
        var analytics = new GuildActivityService(stats.activity());
        var now = Instant.parse("2026-06-01T06:00:00Z");
        analytics.trackMusic(1, 5L, now.minusSeconds(1).toEpochMilli());
        var report = analytics.report(1, 1, now);
        var csv = GuildActivityWebService.csv(report, List.of(
                new GuildActivityWebService.VisibleChannel("10", " =1,2\" test", 4, 900)));

        assertTrue(csv.startsWith("\uFEFFtype,timezone,"));
        assertTrue(csv.contains("daily,UTC,2026-06-01,,,,1,0,0,1,"));
        assertTrue(csv.contains("hourly,UTC,,5,,,1,0,0,1,"));
        assertTrue(csv.contains("channel,UTC,,,10,\"' =1,2\"\" test\",,4,900,"));
        assertEquals(27L, csv.lines().count());
    }

    @Test
    void reportAndCsvShareGuildAuthorizationAndExcludeHiddenChannels() throws Exception {
        var visible = channel(10, " =1,2\" test");
        var hidden = channel(20, "restricted");
        var thread = proxy(ThreadChannel.class, (o, method, args) -> switch (method.getName()) {
            case "getIdLong" -> 30L;
            case "isPublic" -> false;
            case "getThreadMemberById" -> null;
            default -> throw new AssertionError(method.getName());
        });
        var member = proxy(Member.class, (o, method, args) -> switch (method.getName()) {
            case "getIdLong" -> 5L;
            case "hasPermission" -> args.length == 1
                    ? manageServer && ((Permission[]) args[0])[0] == Permission.MANAGE_SERVER
                    : ((Permission[]) args[1])[0] == Permission.VIEW_CHANNEL && ((GuildChannel) args[0]).getIdLong() != 20;
            default -> throw new AssertionError(method.getName());
        });
        var guild = proxy(Guild.class, (o, method, args) -> switch (method.getName()) {
            case "getIdLong" -> 1L;
            case "getId" -> "1";
            case "getMemberById" -> member;
            case "getGuildChannelById" -> switch (((Long) args[0]).intValue()) {
                case 10 -> visible;
                case 20 -> hidden;
                case 30 -> thread;
                default -> null;
            };
            default -> throw new AssertionError(method.getName());
        });
        var jda = proxy(JDA.class, (o, method, args) -> {
            if ("getStatus".equals(method.getName())) return JDA.Status.CONNECTED;
            assertEquals("getGuildById", method.getName());
            return (long) args[0] == 1 ? guild : null;
        });
        var stats = new SqliteMessageStatsRepository(temp.resolve("stats.db"));
        long snowflake = (System.currentTimeMillis() - 1_420_070_400_000L) << 22;
        for (long channelId : new long[]{10, 20, 30, 40}) {
            stats.incrementIfNewMessage(1, 5, snowflake + channelId, channelId);
        }
        stats.incrementIfNewMessage(2, 6, snowflake + 41, 10);
        var owner = new WebControlServer(jda, null, null, null, null,
                new ShortUrlService(proxy(ShortUrlRepository.class, (o, method, args) -> null)),
                () -> new WebSettings(false, 60000, "https://example.com", 60, "", "", ""),
                null, () -> temp.toString(), null);
        owner.setGuildActivityService(new GuildActivityService(stats.activity()));
        owner.sessionManager().sessions().put("test-session", new WebSessionManager.WebSession(
                "5", "member", "", "", "csrf", System.currentTimeMillis() + 60_000));
        try {
            var route = new GuildSettingsWebService(owner);
            var anonymous = new TestHttpExchange("GET", "/api/guild/1/analytics?format=csv", null);
            route.handleApiGuildRoute(anonymous);
            assertEquals(401, anonymous.responseCode());
            var forbidden = get(route, "/api/guild/1/analytics?format=csv");
            assertEquals(403, forbidden.responseCode());
            manageServer = true;
            assertEquals(404, get(route, "/api/guild/2/analytics").responseCode());
            assertEquals(400, get(route, "/api/guild/1/analytics?days=91").responseCode());

            var json = get(route, "/api/guild/1/analytics?days=7");
            assertEquals(200, json.responseCode());
            var body = DataObject.fromJson(json.responseBodyUtf8());
            assertEquals("UTC", body.getString("timezone"));
            assertEquals(7, body.getArray("daily").length());
            assertEquals(1, body.getArray("channels").length());
            assertEquals("10", body.getArray("channels").getObject(0).getString("id"));
            assertEquals(1, body.getArray("channels").getObject(0).getLong("messages"));

            var csv = get(route, "/api/guild/1/analytics?days=7&format=csv");
            assertEquals(200, csv.responseCode());
            assertEquals("private, no-store", csv.getResponseHeaders().getFirst("Cache-Control"));
            assertEquals("text/csv; charset=UTF-8", csv.getResponseHeaders().getFirst("Content-Type"));
            assertTrue(csv.getResponseHeaders().getFirst("Content-Disposition").startsWith("attachment;"));
            assertTrue(csv.responseBodyUtf8().startsWith("\uFEFFtype,timezone,"));
            assertTrue(csv.responseBodyUtf8().contains("channel,UTC,,,10,\"' =1,2\"\" test\",,1,"));
            assertFalse(csv.responseBodyUtf8().contains("restricted"));
            assertEquals(33L, csv.responseBodyUtf8().lines().count());
        } finally {
            owner.shutdown();
        }
    }

    private static TestHttpExchange get(GuildSettingsWebService route, String path) throws Exception {
        var exchange = new TestHttpExchange("GET", path, null).header("Cookie", "norule_session=test-session");
        route.handleApiGuildRoute(exchange);
        return exchange;
    }

    private static TextChannel channel(long id, String name) {
        return proxy(TextChannel.class, (o, method, args) -> switch (method.getName()) {
            case "getIdLong" -> id;
            case "getId" -> Long.toString(id);
            case "getName" -> name;
            default -> throw new AssertionError(method.getName());
        });
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }
}
