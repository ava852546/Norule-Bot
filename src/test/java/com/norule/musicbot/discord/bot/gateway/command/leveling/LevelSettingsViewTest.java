package com.norule.musicbot.discord.bot.gateway.command.leveling;

import com.norule.musicbot.domain.leveling.LevelOptions;
import com.norule.musicbot.domain.leveling.LevelRepository;
import com.norule.musicbot.domain.leveling.LevelSettings;
import com.norule.musicbot.i18n.I18nService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.LongStream;

import static org.junit.jupiter.api.Assertions.*;

class LevelSettingsViewTest {
    @Test
    void allPagesAndModalsFitDiscordLimitsAndHaveTranslations(@TempDir Path temp) {
        var i18n = I18nService.load(temp, "en");
        var base = LevelSettings.DEFAULT;
        var ids = LongStream.range(1, 251).boxed().collect(Collectors.toSet());
        var notice = new LevelSettings.Notification(LevelSettings.Destination.CHANNEL, 8, true,
                LevelSettings.NoticeWhen.SPECIFIC, 1, 0x123456, "https://example.com/" + "a".repeat(900),
                true, "x".repeat(1_500), "x".repeat(256), true, true, true, true, true, 60,
                IntStream.rangeClosed(1, 1_000).boxed().collect(Collectors.toSet()));
        var boosts = IntStream.rangeClosed(1, 100).mapToObj(i -> new LevelOptions.Multiplier(
                LevelOptions.Scope.VOICE_CHANNEL, i, 2.0, Instant.EPOCH, Instant.EPOCH.plusSeconds(1))).toList();
        var settings = new LevelSettings(true, ZoneId.of("Asia/Taipei"), base.formula(),
                new LevelSettings.Text(31, 42, 68, 7, 900, 69, true), base.voice(), ids, ids,
                LevelSettings.RewardMode.REPLACE, notice, new LevelOptions(42, ids, 9.5, boosts, base.options().rankStyle()));
        var version = new LevelRepository.SettingsVersion(settings, 18);
        var states = LevelRepository.RewardState.values();
        var rewards = IntStream.rangeClosed(1, 100).mapToObj(i ->
                new LevelRepository.RewardRule(new LevelRepository.Reward(i, i), i, states[i % states.length],
                        i % states.length == 2 ? com.norule.musicbot.domain.roles.RoleAssignmentReason.BOT_HIERARCHY : null)).toList();
        for (String lang : List.of("en", "zh-TW", "zh-CN")) {
            UnaryOperator<String> t = key -> {
                String full = key.startsWith("role_assignment.") ? key : "leveling.panel." + key;
                String value = i18n.t(lang, full);
                assertNotEquals(full, value, lang);
                return value;
            };
            for (var reason : LevelRepository.NoticeReason.values()) {
                t.apply("notice_reason_" + reason.name().toLowerCase(java.util.Locale.ROOT));
            }
            var notices = List.of(new LevelRepository.NoticeResult(1, "notice:one", 2, 8, 0, 1, Instant.EPOCH,
                    LevelRepository.NoticeStatus.RETRY, LevelRepository.NoticeReason.MISSING_EMBED_PERMISSION));
            var view = new LevelSettingsView(t);
            for (var page : LevelSettingsView.Page.values()) {
                var panel = view.render("token", page, 3, version, rewards, notices, "https://example.com", "", null);
                assertTrue(panel.embed().getLength() <= 6_000);
                assertTrue(panel.rows().size() <= 5);
                assertTrue(panel.rows().stream().allMatch(row -> row.getComponents().size() <= 5));
                for (var form : LevelSettingsForm.values()) {
                    if (page.allows(form)) assertNotNull(form.modal("modal", settings, t));
                }
            }
            var home = view.render("token", LevelSettingsView.Page.HOME, 0, version, rewards, notices, "", "", null);
            assertTrue(home.embed().getFields().stream().anyMatch(field -> "Asia/Taipei".equals(field.getValue())));
            var voice = view.render("token", LevelSettingsView.Page.VOICE_XP, 0, version, rewards, notices, "", "", null);
            assertTrue(voice.embed().getFields().stream().anyMatch(field ->
                    t.apply("settlement").equals(field.getName()) && "42".equals(field.getValue())));
            for (var field : LevelSettingsForm.VOICE.fields(settings)) {
                var range = field.voiceNumber();
                String hint = field.component(t).getDescription();
                assertTrue(hint.contains(Integer.toString(range.min())), lang);
                assertTrue(hint.contains(Integer.toString(range.max())), lang);
                assertFalse(hint.contains("{"), lang);
                if (range == LevelSettings.VoiceNumber.MINIMUM_HUMANS) {
                    assertTrue(hint.contains("XP"), lang);
                }
            }
        }
    }
}
