package com.norule.musicbot.discord.bot.gateway.command.settings;

import com.norule.musicbot.ModerationService;
import com.norule.musicbot.config.BotConfig;
import com.norule.musicbot.config.GuildSettingsService;
import com.norule.musicbot.domain.wordchain.WordChainStatusSnapshot;
import com.norule.musicbot.i18n.I18nService;
import com.norule.musicbot.storage.sqlite.GuildSettingsSqliteRepository;
import com.norule.musicbot.storage.sqlite.ModerationSqliteRepository;
import com.norule.musicbot.storage.sqlite.SqliteDatabase;
import net.dv8tion.jda.api.components.selections.StringSelectMenu;
import net.dv8tion.jda.api.entities.Guild;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.yaml.snakeyaml.Yaml;

import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.LongStream;

import static com.norule.musicbot.discord.bot.gateway.command.settings.SettingsSession.Admission.*;
import static org.junit.jupiter.api.Assertions.*;

class SettingsPanelTest {
    @TempDir Path directory;

    @Test
    void categoriesAndEditorsFitDiscordAndHaveTranslationsInAllLanguages() {
        var i18n = I18nService.load(directory.resolve("lang"), "en");
        var moderation = new ModerationService(directory.resolve("moderation"));
        var defaults = config();
        var settings = new GuildSettingsService(directory.resolve("guilds"), defaults);
        var ids = LongStream.rangeClosed(1, 250).boxed().toList();
        var current = settings.updateSettings(41L, s -> s.withMessageLogs(s.getMessageLogs()
                        .withIgnoredMemberIds(ids).withIgnoredChannelIds(ids).withIgnoredRoleIds(ids))
                .withNotifications(s.getNotifications().withMemberJoinMessage("a".repeat(1000)).withVoiceJoinMessage("あ".repeat(1000))));
        var view = new SettingsView(() -> i18n, moderation, BotConfig.Notifications::defaultValues);
        view.initializeDashboard(() -> "https://example.com/dashboard");
        var guild = (Guild) Proxy.newProxyInstance(Guild.class.getClassLoader(), new Class<?>[]{Guild.class},
                (object, method, args) -> switch (method.getName()) {
                    case "getIdLong" -> 41L;
                    case "getName" -> "Test Guild";
                    case "getRoleById", "getGuildChannelById", "getTextChannelById" -> null;
                    default -> throw new AssertionError(method);
                });
        var session = new SettingsSession("token", 41L, 51L, Instant.EPOCH);
        var word = new WordChainStatusSnapshot(true, 3L, "apple", 'e', 3, 4);

        for (String lang : List.of("en", "zh-TW", "zh-CN")) {
            for (var page : SettingsPage.values()) {
                var screen = new SettingsSession.Screen(1, page, 0, null, null, null);
                var panel = view.render(session, screen, guild, current, word, lang, null);
                assertValid(panel);
                assertEquals(view.text(lang, page.label), panel.embed().getTitle().split(" · ", 2)[1]);
                assertFalse(panel.embed().getTitle().contains("—"));
                StringSelectMenu categories = panel.rows().getFirst().getComponents().getFirst().asStringSelectMenu();
                assertEquals(SettingsPage.values().length, categories.getOptions().size());
                assertEquals(List.of(page.name()), categories.getOptions().stream().filter(option -> option.isDefault())
                        .map(option -> option.getValue()).toList());
                assertTrue(panel.rows().getLast().getComponents().stream()
                        .anyMatch(component -> "https://example.com/dashboard/?guild=41#general".equals(component.asButton().getUrl())));
                for (var form : page.forms) {
                    assertNotEquals("—", view.text(lang, form.label), lang + " " + form);
                    if (!form.opensModal() && form.kind != SettingsForm.Kind.RELOAD) {
                        String target = form.kind == SettingsForm.Kind.CONFIRM ? form.name() : null;
                        var editor = new SettingsSession.Screen(2, page, 0, form, target, current);
                        assertValid(view.render(session, editor, guild, current, word, lang, null));
                    }
                }
            }
            var end = new SettingsSession.Screen(3, SettingsPage.FILTERS, 1000, null, null, null);
            var filters = view.render(session, end, guild, current, word, lang, null);
            assertTrue(filters.index() > 0);
            assertEquals(0, view.render(session, end, guild, settings.getSettings(42L), word, lang, null).index());
            assertTrue(filters.embed().getFields().stream().noneMatch(field -> field.getValue().matches("(?s).*<#\\d+>.*")));
            try (var bundle = I18nService.class.getResourceAsStream("/defaults/lang/" + lang + ".yml")) {
                Map<?, ?> yaml = new Yaml().load(bundle);
                var panel = (Map<?, ?>) ((Map<?, ?>) yaml.get("settings")).get("panel");
                for (String key : List.of("title", "edit", "enabled", "disabled", "expired", "stale", "changed",
                        "write_failed", "failed", "reset_templates", "remove_unavailable", "partial_reset")) {
                    assertInstanceOf(String.class, panel.get(key), lang + ":" + key);
                }
            } catch (java.io.IOException failure) {
                fail(failure);
            }
        }
    }

    @Test
    void sessionRejectsOtherUsersGuildsMessagesAndStaleInteractions() {
        var session = new SettingsSession("token", 41L, 51L, Instant.EPOCH);
        session.messageId = 61L;
        assertEquals(WRONG_ACTOR, session.claim(Instant.EPOCH, 42, 51, 61, "0", 1, false));
        assertEquals(WRONG_ACTOR, session.claim(Instant.EPOCH, 41, 52, 61, "0", 1, false));
        assertEquals(STALE, session.claim(Instant.EPOCH, 41, 51, 62, "0", 1, false));
        assertEquals(STALE, session.claim(Instant.EPOCH, 41, 51, 61, "1", 1, false));
        assertEquals(ACCEPTED, session.claim(Instant.EPOCH, 41, 51, 61, "0", 1, false));
        assertEquals(DUPLICATE, session.claim(Instant.EPOCH, 41, 51, 61, "0", 1, false));
        assertEquals(BUSY, session.claim(Instant.EPOCH, 41, 51, 61, "0", 2, false));
        assertEquals(EXPIRED, session.claim(Instant.EPOCH.plusSeconds(600), 41, 51, 61, "0", 2, false));
    }

    @Test
    void failedSqliteSaveKeepsCachedAndRestartedSettingsAtTheLastSavedVersion() throws Exception {
        var database = new SqliteDatabase(directory.resolve("settings.db"));
        var repository = new GuildSettingsSqliteRepository(database);
        var settingsDir = directory.resolve("guilds");
        var settings = new GuildSettingsService(settingsDir, config(), repository);
        var saved = settings.updateSettings(41L, s -> s.withLanguage("zh-CN"));
        database.write("test", "fixture", com.norule.musicbot.storage.sqlite.SqliteDatabase.Priority.CRITICAL, connection -> {
            try (var statement = connection.createStatement()) {
                statement.execute("CREATE TRIGGER reject_settings_update BEFORE UPDATE ON guild_settings_snapshot "
                        + "BEGIN SELECT RAISE(ABORT, 'simulated write failure'); END");
            }
            return null;
        });
        assertThrows(GuildSettingsService.SettingsWriteException.class,
                () -> settings.updateSettings(41L, s -> s.withLanguage("en")));
        assertSame(saved, settings.getSettings(41L));
        assertEquals("zh-CN", new GuildSettingsService(settingsDir, config(), repository).getLanguage(41L));
    }

    @Test
    void numberChainReloadUsesTheSqliteSnapshotWhenYamlIsMissingOrStale() throws Exception {
        var repository = new ModerationSqliteRepository(new SqliteDatabase(directory.resolve("moderation.db")));
        Path settings = directory.resolve("moderation");
        var moderation = new ModerationService(settings, repository);
        moderation.setNumberChainEnabled(41L, true);
        moderation.setNumberChainChannelId(41L, 61L);
        Path snapshot = settings.resolve("41.yml");
        String beforeReset = Files.readString(snapshot);
        Files.delete(snapshot);
        assertEquals(61L, new ModerationService(settings, repository).getNumberChainChannelId(41L));

        moderation.resetNumberChainSettings(41L);
        Files.writeString(snapshot, beforeReset);
        var restarted = new ModerationService(settings, repository);
        assertFalse(restarted.isNumberChainEnabled(41L));
        assertNull(restarted.getNumberChainChannelId(41L));
    }

    private void assertValid(SettingsView.Rendered panel) {
        assertTrue(panel.embed().getLength() <= 6000);
        assertTrue(panel.rows().size() <= 5);
        assertTrue(panel.rows().stream().allMatch(row -> row.getComponents().size() <= 5));
    }

    private BotConfig config() {
        return new BotConfig("", null, "&", false, null, null, null, null, "en", 0, 0,
                null, null, null, null, null, null, null, null, null, null, null, null, null);
    }
}
