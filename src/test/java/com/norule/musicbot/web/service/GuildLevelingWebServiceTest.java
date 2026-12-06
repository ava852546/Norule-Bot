package com.norule.musicbot.web.service;

import com.norule.musicbot.ShortUrlService;
import com.norule.musicbot.config.BotConfig;
import com.norule.musicbot.config.GuildSettingsService;
import com.norule.musicbot.domain.leveling.LevelRepository;
import com.norule.musicbot.domain.leveling.LevelSettings;
import com.norule.musicbot.domain.roles.RoleAssignmentReason;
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
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.SelfMember;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.utils.data.DataObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.*;

class GuildLevelingWebServiceTest {
    @Test
    void rejectsUnassignableRewardsAndListsLiveProblemsUntilTheyAreFixed(@TempDir Path temp) throws Exception {
        var roles = new RewardRole();
        var owner = createOwner(temp, true, roles);
        var repository = new LevelingSqliteRepository(new SqliteDatabase(temp.resolve("leveling.db")));
        try (var leveling = new LevelingService(repository, Clock.systemUTC())) {
            owner.setLevelingService(leveling);
            var route = new GuildSettingsWebService(owner);
            var reward = DataObject.empty().put("roleId", "71").put("level", 3);
            var initial = leveling.settings(1);

            for (int position : List.of(4, 5)) {
                roles.botPosition = position;
                assertRoleError(route, reward, 403, RoleAssignmentReason.BOT_HIERARCHY, "Regulars");
            }
            roles.botPosition = 6;
            roles.botPermission = false;
            assertRoleError(route, reward, 403, RoleAssignmentReason.BOT_PERMISSION, "Regulars");
            roles.botPermission = true;
            roles.exists = false;
            assertRoleError(route, reward, 404, RoleAssignmentReason.MISSING, "");
            roles.exists = true;
            roles.managed = true;
            assertRoleError(route, reward, 400, RoleAssignmentReason.MANAGED, "Regulars");
            roles.managed = false;
            roles.everyone = true;
            assertRoleError(route, reward, 400, RoleAssignmentReason.EVERYONE, "Regulars");
            roles.everyone = false;
            roles.actorPermission = false;
            assertRoleError(route, reward, 403, RoleAssignmentReason.ACTOR_PERMISSION, "Regulars");
            roles.actorPermission = true;
            roles.actorPosition = 5;
            assertRoleError(route, reward, 403, RoleAssignmentReason.ACTOR_HIERARCHY, "Regulars");
            roles.actorPosition = 6;
            assertEquals(initial, leveling.settings(1));
            assertTrue(leveling.rewards(1).isEmpty());
            assertTrue(leveling.audits(1, Long.MAX_VALUE, 10).isEmpty());

            roles.onValidation = () -> leveling.saveSettings(1, 5, initial.revision(), initial.settings().withEnabled(true));
            assertRoleError(route, reward, 409, RoleAssignmentReason.SETTINGS_CHANGED, "Regulars");
            roles.onValidation = () -> {};
            assertTrue(leveling.rewards(1).isEmpty());
            assertTrue(request(route, "POST", "/rewards", reward, 200).getBoolean("ok"));
            assertFalse(rewardRow(route).hasKey("issueCode"));

            roles.botPosition = 5;
            assertEquals("Regulars", rewardRow(route).getString("name"));
            assertEquals(RoleAssignmentReason.BOT_HIERARCHY.code(), rewardRow(route).getString("issueCode"));
            roles.botPosition = 6;
            assertFalse(rewardRow(route).hasKey("issueCode"));
            leveling.adjust(1, 5, 6, LevelRepository.Adjustment.SET, 1_000, "grant-reward");
            var job = leveling.pendingJobs().stream().filter(pending -> pending.kind() == LevelRepository.JobKind.ROLES)
                    .findFirst().orElseThrow();
            repository.recordRewardFailure(job, 71, RoleAssignmentReason.MEMBER_HIERARCHY);
            assertEquals(RoleAssignmentReason.MEMBER_HIERARCHY.code(), rewardRow(route).getString("deliveryIssueCode"));
            repository.recordRewardGrant(job, 71);
            assertFalse(rewardRow(route).hasKey("deliveryIssueCode"));
            roles.exists = false;
            assertEquals("UNVERIFIED", rewardRow(route).getString("state"));
            assertFalse(rewardRow(route).hasKey("issueCode"));
            assertTrue(leveling.updateRewardState(1, leveling.settings(1).revision(), leveling.rewardRules(1).getFirst(),
                    LevelRepository.RewardState.INVALID, RoleAssignmentReason.MISSING));
            assertEquals("INVALID", rewardRow(route).getString("state"));
            assertEquals(RoleAssignmentReason.MISSING.code(), rewardRow(route).getString("issueCode"));
            String previousRule = rewardRow(route).getString("ruleVersion");
            assertTrue(request(route, "PATCH", "/rewards/71",
                    DataObject.empty().put("enabled", false).put("ruleVersion", previousRule), 200).getBoolean("ok"));
            assertEquals("DISABLED", rewardRow(route).getString("state"));
            assertEquals(RoleAssignmentReason.SETTINGS_CHANGED.code(), request(route, "PATCH", "/rewards/71",
                    DataObject.empty().put("enabled", true).put("ruleVersion", previousRule), 409).getString("errorCode"));
            assertTrue(request(route, "DELETE", "/rewards/71", null, 200).getBoolean("ok"));
            assertTrue(leveling.rewards(1).isEmpty());
        } finally {
            owner.shutdown();
        }
    }

    @Test
    void discordAndDashboardUseMatchingTranslationsForEveryRoleError(@TempDir Path temp) {
        var discord = I18nService.load(temp, "en");
        var dashboard = new WebLanguageService(temp::toString).loadWebBundles();
        for (String lang : List.of("en", "zh-TW", "zh-CN")) {
            for (var reason : RoleAssignmentReason.values()) {
                String key = reason.code().toLowerCase(Locale.ROOT);
                String web = dashboard.get(lang).get(key);
                assertNotNull(web, lang + " " + key);
                assertEquals(web, discord.t(lang, "role_assignment." + reason.name().toLowerCase(Locale.ROOT)));
            }
            assertEquals(dashboard.get(lang).get("role_assignment_role"), discord.t(lang, "role_assignment.role"));
        }
        assertEquals(3, dashboard.values().stream().map(bundle -> bundle.get("role_assignment_bot_hierarchy")).distinct().count());
    }

    private static void assertRoleError(GuildSettingsWebService route, DataObject reward, int status,
                                        RoleAssignmentReason reason, String name) throws Exception {
        var result = request(route, "POST", "/rewards", reward, status);
        assertEquals(reason.code(), result.getString("errorCode"));
        assertEquals("71", result.getString("roleId"));
        assertEquals(name, result.getString("roleName"));
        assertFalse(result.hasKey("exception"));
    }

    private static DataObject rewardRow(GuildSettingsWebService route) throws Exception {
        return request(route, "GET", "/rewards", null, 200).getArray("rewards").getObject(0);
    }

    @Test
    void dashboardReadsTheResetRevisionAndInvalidatesCachedGuildChannels(@TempDir Path temp) throws Exception {
        var owner = createOwner(temp);
        var repository = new LevelingSqliteRepository(new SqliteDatabase(temp.resolve("leveling.db")));
        try (var leveling = new LevelingService(repository, Clock.systemUTC(), owner.dashboardReads()::invalidateGuild)) {
            owner.setLevelingService(leveling);
            var route = new GuildSettingsWebService(owner);
            var notice = LevelSettings.Notification.DEFAULT.withDestination(LevelSettings.Destination.CHANNEL, 123);
            var settings = LevelSettings.DEFAULT.withEnabled(true).withNotification(notice);
            leveling.saveSettings(1, 5, 0, settings);
            var before = request(route, "GET", "/settings", null, 200);
            assertEquals("123", before.getObject("notification").getString("channelId"));
            var channels = new DashboardReadCache.Key<String>(1, "discord-channels", "");
            assertEquals("123", owner.dashboardReads().read(channels, 60, () -> "123"));

            assertNotNull(leveling.resetDeletedNotificationChannel(1, 123));

            assertEquals("", owner.dashboardReads().read(channels, 60, () -> ""));
            var latest = request(route, "GET", "/settings", null, 200);
            assertEquals(2, latest.getLong("revision"));
            assertEquals("ORIGINAL", latest.getObject("notification").getString("destination"));
            assertEquals("0", latest.getObject("notification").getString("channelId"));
            var stale = request(route, "PATCH", "/settings", DataObject.empty().put("revision", 1), 409);
            assertEquals("LEVELING_SETTINGS_CHANGED", stale.getString("errorCode"));
        } finally {
            owner.shutdown();
        }
    }

    @Test
    void voiceSettingsUseSharedBoundsAndRejectInvalidOrStaleUpdatesAtomically(@TempDir Path temp) throws Exception {
        var owner = createOwner(temp);
        var database = new SqliteDatabase(temp.resolve("leveling.db"));
        var repository = new LevelingSqliteRepository(database);
        try (var leveling = new LevelingService(repository, Clock.systemUTC())) {
            owner.setLevelingService(leveling);
            var route = new GuildSettingsWebService(owner);
            var initial = request(route, "GET", "/settings", null, 200);
            assertEquals(2, initial.getObject("voice").getInt("minimumHumans"));
            var limits = initial.getObject("voiceLimits").getObject("voice.minimumHumans");
            assertEquals(1, limits.getInt("min"));
            assertEquals(99, limits.getInt("max"));

            for (int invalid : List.of(0, 100)) {
                var result = request(route, "PATCH", "/settings", DataObject.empty().put("revision", 0)
                        .put("voice", DataObject.empty().put("minimumHumans", invalid).put("xpPerMinute", 60)), 400);
                assertVoiceError(result, "voice.minimumHumans", "OUT_OF_RANGE", 1, 99);
                assertEquals(0, repository.settings(1).revision());
                assertEquals(5, repository.settings(1).settings().voice().xpPerMinute());
            }
            var voice = DataObject.empty().put("xpPerMinute", 60).put("minimumHumans", 1).put("dailyCap", 100_000);
            var saved = request(route, "PATCH", "/settings", DataObject.empty().put("revision", 0).put("voice", voice), 200);
            assertEquals(1, saved.getLong("revision"));
            assertEquals(1, new LevelingSqliteRepository(database).settings(1).settings().voice().minimumHumans());
            assertEquals(100_000, leveling.settings(1).settings().voice().dailyCap());

            var current = leveling.settings(1);
            leveling.saveSettings(1, 99, current.revision(), current.settings().withEnabled(true));
            assertTrue(request(route, "GET", "/settings", null, 200).getBoolean("enabled"));
            var stale = request(route, "PATCH", "/settings", DataObject.empty().put("revision", 1)
                    .put("voice", DataObject.empty().put("minimumHumans", 2)), 409);
            assertEquals("LEVELING_SETTINGS_CHANGED", stale.getString("errorCode"));
            assertEquals(1, repository.settings(1).settings().voice().minimumHumans());
            for (int allowed : List.of(2, 99)) {
                var next = request(route, "PATCH", "/settings", DataObject.empty().put("revision", leveling.settings(1).revision())
                        .put("voice", DataObject.empty().put("minimumHumans", allowed)), 200);
                assertEquals(allowed, next.getObject("voice").getInt("minimumHumans"));
            }
        } finally {
            owner.shutdown();
        }
    }

    @Test
    void voiceApiIdentifiesMalformedNumbersAndKeepsManagerPermission(@TempDir Path temp) throws Exception {
        var owner = createOwner(temp);
        var database = new SqliteDatabase(temp.resolve("levelling.db"));
        try (var leveling = new LevelingService(new LevelingSqliteRepository(database), Clock.systemUTC())) {
            owner.setLevelingService(leveling);
            var route = new GuildSettingsWebService(owner);
            for (String value : List.of("1.5", "null", "\"\"", "4294967297")) {
                var result = request(route, "PATCH", "/settings", DataObject.fromJson(
                        "{\"revision\":0,\"voice\":{\"minimumHumans\":" + value + "}}"), 400);
                assertVoiceError(result, "voice.minimumHumans", "INVALID_INTEGER", 1, 99);
            }
            var invalid = request(route, "PATCH", "/settings", DataObject.fromJson("""
                    {"revision":0,"options":{"voiceSettlementSeconds":121}}
                    """), 400);
            assertVoiceError(invalid, "options.voiceSettlementSeconds", "OUT_OF_RANGE", 15, 120);
            assertEquals(0, leveling.settings(1).revision());

            var unprivileged = createOwner(temp, false);
            try {
                unprivileged.setLevelingService(leveling);
                var denied = exchange("PATCH", "/settings", DataObject.fromJson("""
                        {"revision":0,"voice":{"minimumHumans":1}}
                        """));
                new GuildSettingsWebService(unprivileged).handleApiGuildRoute(denied);
                assertEquals(403, denied.responseCode());
                assertEquals(0, leveling.settings(1).revision());
            } finally {
                unprivileged.shutdown();
            }
        } finally {
            owner.shutdown();
        }
    }

    private static void assertVoiceError(DataObject result, String field, String reason, int min, int max) {
        assertEquals("INVALID_LEVELING_INPUT", result.getString("errorCode"));
        assertEquals(field, result.getString("field"));
        assertEquals(reason, result.getString("reason"));
        assertEquals(min, result.getInt("min"));
        assertEquals(max, result.getInt("max"));
    }

    @Test
    void dashboardCanRestoreAndPreviewTheSharedDefaultsAndCannotSelectDirectMessages(@TempDir Path temp) throws Exception {
        var owner = createOwner(temp);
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

    @Test
    void removedImportRoutesPreserveHistoricalXpAndStillAllowExportsAndManualAdjustments(@TempDir Path temp) throws Exception {
        var database = new SqliteDatabase(temp.resolve("leveling.db"));
        var existingRepository = new LevelingSqliteRepository(database);
        long revision = existingRepository.saveSettings(1, 5, 0, LevelSettings.DEFAULT.withEnabled(true), Instant.EPOCH).revision();
        database.write("test", "fixture", com.norule.musicbot.storage.sqlite.SqliteDatabase.Priority.CRITICAL, connection -> {
            try (var statement = connection.createStatement()) {
                statement.executeUpdate("""
                        INSERT INTO level_profiles(guild_id, user_id, text_xp, voice_xp, manual_xp, level, created_at, updated_at)
                        VALUES (1, 5, 20, 30, 60, 1, 0, 0)
                        """);
                statement.executeUpdate("""
                        INSERT INTO level_xp_transactions(guild_id, user_id, event_key, source, occurred_at, amount)
                        VALUES (1, 0, 'import:previous-operation', 'MANUAL', 0, 0)
                        """);
                statement.executeUpdate("""
                        INSERT INTO level_audit_logs(guild_id, actor_id, action, occurred_at, detail)
                        VALUES (1, 5, 'xp_import', 0, '1')
                        """);
            }
            return null;
        });

        var owner = createOwner(temp);
        try (var leveling = new LevelingService(new LevelingSqliteRepository(database), Clock.systemUTC())) {
            owner.setLevelingService(leveling);
            var route = new GuildSettingsWebService(owner);
            var payload = DataObject.empty().put("format", "csv").put("revision", revision).put("content",
                    "user_id,text_xp,voice_xp,manual_xp,total_xp,level,present\r\n5,0,0,0,0,0,true\r\n");
            for (String formerPath : List.of("/import", "/import/preview", "/import/confirm")) {
                var exchange = exchange("POST", formerPath, payload);
                route.handleApiGuildRoute(exchange);
                assertEquals(404, exchange.responseCode(), formerPath);
                assertEquals("NOT_FOUND", DataObject.fromJson(exchange.responseBodyUtf8()).getString("errorCode"));
                assertFalse(exchange.requestBodyOpened(), formerPath);
            }

            var csv = exchange("GET", "/export?format=csv", null);
            route.handleApiGuildRoute(csv);
            assertEquals(200, csv.responseCode());
            assertEquals("attachment; filename=leveling-1.csv", csv.getResponseHeaders().getFirst("Content-Disposition"));
            assertEquals("user_id,text_xp,voice_xp,manual_xp,total_xp,level,present\r\n5,20,30,60,110,1,true\r\n",
                    csv.responseBodyUtf8());
            var json = exchange("GET", "/export?format=json", null);
            route.handleApiGuildRoute(json);
            assertEquals(200, json.responseCode());
            assertEquals("attachment; filename=leveling-1.json", json.getResponseHeaders().getFirst("Content-Disposition"));
            var members = DataObject.fromJson(json.responseBodyUtf8()).getArray("members");
            assertEquals(1, members.length());
            assertEquals("5", members.getObject(0).getString("userId"));
            assertEquals(110, members.getObject(0).getLong("totalXp"));
            assertEquals(1, members.getObject(0).getInt("level"));
            assertEquals(revision, leveling.settings(1).revision());

            var adjustment = DataObject.empty().put("userId", "5").put("operation", "ADD").put("amount", 25)
                    .put("requestId", "manual-adjustment");
            var denied = exchange("POST", "/xp/adjust", adjustment).header("X-CSRF-Token", "invalid");
            route.handleApiGuildRoute(denied);
            assertEquals(403, denied.responseCode());
            var updated = request(route, "POST", "/xp/adjust", adjustment, 200);
            assertEquals(135, updated.getLong("totalXp"));
            adjustment.put("amount", -1).put("requestId", "invalid-adjustment");
            assertEquals("INVALID_LEVELING_INPUT", request(route, "POST", "/xp/adjust", adjustment, 400).getString("errorCode"));
            var audits = request(route, "GET", "/audit-logs", null, 200).getArray("entries");
            assertEquals(3, audits.length());
            assertEquals("xp_add", audits.getObject(0).getString("action"));
            assertEquals("5", audits.getObject(0).getString("actorId"));
            assertEquals("xp_import", audits.getObject(1).getString("action"));
            assertEquals("1", audits.getObject(1).getString("detail"));
            try (var connection = database.open(); var statement = connection.createStatement();
                 var transactions = statement.executeQuery("SELECT event_key FROM level_xp_transactions ORDER BY event_key")) {
                assertTrue(transactions.next());
                assertEquals("import:previous-operation", transactions.getString(1));
                assertTrue(transactions.next());
                assertEquals("manual:manual-adjustment", transactions.getString(1));
                assertFalse(transactions.next());
            }
        } finally {
            owner.shutdown();
        }
    }

    private static DataObject request(GuildSettingsWebService route, String method, String path, DataObject payload, int status)
            throws Exception {
        var exchange = exchange(method, path, payload);
        route.handleApiGuildRoute(exchange);
        assertEquals(status, exchange.responseCode(), exchange.responseBodyUtf8());
        return DataObject.fromJson(exchange.responseBodyUtf8());
    }

    private static TestHttpExchange exchange(String method, String path, DataObject payload) {
        return new TestHttpExchange(method, "/api/guild/1/leveling" + path,
                payload == null ? null : payload.toString().getBytes(StandardCharsets.UTF_8))
                .header("Cookie", "norule_session=test-session").header("X-CSRF-Token", "csrf");
    }

    private static WebControlServer createOwner(Path temp) throws Exception {
        return createOwner(temp, true);
    }

    private static WebControlServer createOwner(Path temp, boolean manager) throws Exception {
        return createOwner(temp, manager, new RewardRole());
    }

    private static WebControlServer createOwner(Path temp, boolean manager, RewardRole roles) throws Exception {
        var user = proxy(User.class, (self, method, args) -> switch (method.getName()) {
            case "isBot" -> false;
            case "getName" -> "alex";
            default -> throw new AssertionError(method);
        });
        var guild = proxy(Guild.class, (self, method, args) -> switch (method.getName()) {
            case "getId" -> "1";
            case "getIdLong" -> 1L;
            case "getName" -> "Test server";
            case "getChannels", "getThreadChannels" -> List.of();
            case "getRoleById" -> roles.exists && (long) args[0] == 71L ? roles.role : null;
            case "getSelfMember" -> proxy(SelfMember.class, (member, call, parameters) -> switch (call.getName()) {
                case "hasPermission" -> roles.botPermission;
                case "canInteract" -> {
                    roles.onValidation.run();
                    yield roles.botPosition > 5;
                }
                default -> throw new AssertionError(call);
            });
            case "getMemberById" -> proxy(Member.class, (member, call, parameters) -> switch (call.getName()) {
                case "getId" -> "5";
                case "getIdLong" -> 5L;
                case "getEffectiveName" -> "Alex";
                case "getEffectiveAvatarUrl" -> "https://example.com/avatar.png";
                case "getGuild" -> self;
                case "getUser" -> user;
                case "hasPermission" -> switch (((Permission[]) parameters[0])[0]) {
                    case MANAGE_SERVER -> manager;
                    case MANAGE_ROLES -> roles.actorPermission;
                    default -> false;
                };
                case "canInteract" -> roles.actorPosition > 5;
                default -> throw new AssertionError(call);
            });
            default -> throw new AssertionError(method);
        });
        var settings = new GuildSettingsService(temp.resolve("guilds"), new BotConfig("", null, "&", false,
                null, null, null, null, "en", 0, 0, null, null, null, null, null, null, null, null, null, null, null, null, null));
        var owner = new WebControlServer(proxy(JDA.class, (self, method, args) ->
                "getStatus".equals(method.getName()) ? JDA.Status.CONNECTED : guild), null, settings, null, null,
                new ShortUrlService(proxy(ShortUrlRepository.class, (self, method, args) -> null)),
                () -> new WebSettings(false, 60000, "https://example.com", 60, "", "", ""),
                null, () -> temp.toString(), I18nService.load(temp.resolve("lang"), "en"));
        owner.sessionManager().sessions().put("test-session", new WebSessionManager.WebSession(
                "5", "member", "", "", "csrf", System.currentTimeMillis() + 60_000));
        return owner;
    }

    private static final class RewardRole {
        private boolean exists = true;
        private boolean managed;
        private boolean everyone;
        private boolean botPermission = true;
        private boolean actorPermission = true;
        private int actorPosition = 6;
        private int botPosition = 6;
        private Runnable onValidation = () -> {};
        private final Role role = proxy(Role.class, (self, method, args) -> switch (method.getName()) {
            case "getName" -> "Regulars";
            case "isManaged" -> managed;
            case "isPublicRole" -> everyone;
            case "getPermissionsRaw" -> 0L;
            default -> throw new AssertionError(method);
        });
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }
}
