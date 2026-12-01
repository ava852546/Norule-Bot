package com.norule.musicbot.web.service;

import com.norule.musicbot.ShortUrlService;
import com.norule.musicbot.config.BotConfig;
import com.norule.musicbot.config.GuildSettingsService;
import com.norule.musicbot.i18n.I18nService;
import com.norule.musicbot.service.leveling.LevelingService;
import com.norule.musicbot.shorturl.ShortUrlRepository;
import com.norule.musicbot.storage.sqlite.LevelingSqliteRepository;
import com.norule.musicbot.storage.sqlite.SqliteDatabase;
import com.norule.musicbot.web.TestHttpExchange;
import com.norule.musicbot.web.infra.WebControlServer;
import com.norule.musicbot.web.infra.WebSettings;
import com.norule.musicbot.web.session.WebSessionManager;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.utils.data.DataObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class GuildLevelingWebServiceTest {
    @Test
    void dashboardCanRestoreAndPreviewTheSharedDefaultsAndCannotSelectDirectMessages(@TempDir Path temp) throws Exception {
        var user = proxy(User.class, (self, method, args) -> "alex");
        var guild = proxy(Guild.class, (self, method, args) -> switch (method.getName()) {
            case "getId" -> "1";
            case "getIdLong" -> 1L;
            case "getName" -> "Test server";
            case "getChannels", "getThreadChannels" -> List.of();
            case "getMemberById" -> proxy(Member.class, (member, call, parameters) -> switch (call.getName()) {
                case "getId" -> "5";
                case "getIdLong" -> 5L;
                case "getEffectiveName" -> "Alex";
                case "getEffectiveAvatarUrl" -> "https://example.com/avatar.png";
                case "getGuild" -> self;
                case "getUser" -> user;
                case "hasPermission" -> ((Permission[]) parameters[0])[0] == Permission.MANAGE_SERVER;
                default -> throw new AssertionError(call);
            });
            default -> throw new AssertionError(method);
        });
        var settings = new GuildSettingsService(temp.resolve("guilds"), new BotConfig("", null, "&", false,
                null, null, null, null, "en", 0, 0, null, null, null, null, null, null, null, null, null, null, null, null, null));
        var owner = new WebControlServer(proxy(JDA.class, (self, method, args) -> guild), null, settings, null, null,
                new ShortUrlService(proxy(ShortUrlRepository.class, (self, method, args) -> null)),
                () -> new WebSettings(false, 60000, "https://example.com", 60, "", "", ""),
                null, () -> temp.toString(), I18nService.load(temp.resolve("lang"), "en"));
        owner.sessionManager().sessions().put("test-session", new WebSessionManager.WebSession(
                "5", "member", "", "", "csrf", System.currentTimeMillis() + 60_000));
        var database = new SqliteDatabase(temp.resolve("leveling.db"));
        try (var leveling = new LevelingService(new LevelingSqliteRepository(database), Clock.systemUTC())) {
            owner.setLevelingService(leveling);
            var route = new GuildSettingsWebService(owner);
            var initial = request(route, "GET", "/settings", null, 200);
            var defaults = request(route, "GET", "/notifications", null, 200).getObject("defaults");
            assertFalse(initial.getBoolean("enabled"));
            assertEquals(defaults.toString(), initial.getObject("notification").toString());
            assertEquals("ORIGINAL", defaults.getString("destination"));
            for (String option : List.of("embed", "showAvatar", "showXp", "showRank", "showProgress")) {
                assertTrue(defaults.getBoolean(option), option);
            }
            assertFalse(defaults.getBoolean("showRewards"));
            assertFalse(defaults.getBoolean("mention"));

            var customized = request(route, "PATCH", "/settings", DataObject.empty().put("revision", 0).put("enabled", true)
                    .put("notification", DataObject.empty().put("mention", true).put("showXp", false)), 200);
            assertTrue(customized.getObject("notification").getBoolean("mention"));
            assertFalse(customized.getObject("notification").getBoolean("showXp"));
            var restore = DataObject.empty().put("notification", defaults);
            var preview = request(route, "POST", "/notifications/preview", restore, 200);
            assertEquals(0, preview.getObject("allowed_mentions").getArray("parse").length());
            assertFalse(preview.getObject("allowed_mentions").hasKey("users"));
            var embed = preview.getArray("embeds").getObject(0);
            assertEquals("https://example.com/avatar.png", embed.getObject("thumbnail").getString("url"));
            assertEquals(3, embed.getArray("fields").length());
            var restored = request(route, "PATCH", "/settings", restore.put("revision", customized.getLong("revision")), 200);
            assertTrue(restored.getBoolean("enabled"));
            assertEquals(defaults.toString(), restored.getObject("notification").toString());

            var legacyRequest = DataObject.empty().put("notification", DataObject.empty().put("destination", "DIRECT"));
            var invalid = request(route, "POST", "/notifications/test", legacyRequest, 400);
            assertEquals("INVALID_LEVELING_INPUT", invalid.getString("errorCode"));
        } finally {
            owner.shutdown();
        }
    }

    private static DataObject request(GuildSettingsWebService route, String method, String path, DataObject payload, int status)
            throws Exception {
        var exchange = new TestHttpExchange(method, "/api/guild/1/leveling" + path,
                payload == null ? null : payload.toString().getBytes(StandardCharsets.UTF_8))
                .header("Cookie", "norule_session=test-session").header("X-CSRF-Token", "csrf");
        route.handleApiGuildRoute(exchange);
        assertEquals(status, exchange.responseCode(), exchange.responseBodyUtf8());
        return DataObject.fromJson(exchange.responseBodyUtf8());
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }
}
