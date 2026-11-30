package com.norule.musicbot;

import com.norule.musicbot.discord.bot.gateway.command.CommandNames;
import com.norule.musicbot.discord.bot.gateway.command.registry.DiscordCommandCatalog;
import com.norule.musicbot.discord.bot.gateway.command.routing.DiscordCommandRouteMapper;
import com.norule.musicbot.i18n.I18nService;
import net.dv8tion.jda.api.interactions.commands.build.CommandData;
import net.dv8tion.jda.api.utils.data.DataObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReadmeCommandDocumentationTest {
    private static final Path README = Path.of("README.md");
    private static final List<Path> HELP_FILES = List.of(
            Path.of("src/main/resources/defaults/lang/en.yml"),
            Path.of("src/main/resources/defaults/lang/zh-TW.yml"),
            Path.of("src/main/resources/defaults/lang/zh-CN.yml")
    );
    private static final Pattern HELP_BLOCK = Pattern.compile("(?ms)^help:\\R.*?(?=^settings:\\R)");
    private static final Pattern CHINESE_SLASH_NAME = Pattern.compile("`/[a-z-]*\\p{IsHan}");
    private static final Pattern CHINESE_TEXT = Pattern.compile("\\p{IsHan}");
    private static final List<String> RETIRED_ENTRY_SYNTAX = List.of(
            "/settings action:",
            "/設定 選項:",
            "/ticket action:",
            "/客服單 action:",
            "/number-chain action:",
            "/數字接龍 action:",
            "/delete-messages channel",
            "/quest-notification"
    );

    @Test
    void slashCommandPayloadsUseEnglishNamesAndLocalizedDescriptions() {
        List<CommandData> commands = new DiscordCommandCatalog().buildCommands();
        DiscordCommandRouteMapper routes = new DiscordCommandRouteMapper();
        assertEquals((long) commands.size(), commands.stream().map(CommandData::getName).distinct().count());
        for (CommandData command : commands) {
            DataObject payload = command.toData();
            assertEnglishNamesAndLocalizedDescriptions(payload);
            assertTrue(routes.isKnownSlashCommand(command.getName()), command.getName());
            if (CommandNames.CMD_JOIN.equals(command.getName())) {
                assertEquals("\u8b93bot\u52a0\u5165\u4f60\u7684\u8a9e\u97f3\u983b\u9053", payload.getString("description"));
                DataObject descriptions = payload.getObject("description_localizations");
                assertEquals("\u8ba9 Bot \u52a0\u5165\u4f60\u7684\u8bed\u97f3\u9891\u9053", descriptions.getString("zh-CN"));
                assertEquals("Have the bot join your voice channel", descriptions.getString("en-US"));
            }
        }
        assertTrue(commands.stream().anyMatch(command -> CommandNames.CMD_JOIN.equals(command.getName())));
        assertFalse(routes.isKnownSlashCommand("\u52a0\u5165"));
    }

    @Test
    void olderLanguageFilesUseCurrentCommandGuide(@TempDir Path languageDir) throws IOException {
        Files.writeString(languageDir.resolve("zh-TW.yml"), """
                help:
                  title: "Custom help title"
                  content_music: "Try `/\u52a0\u5165`"
                  content_ticket: "Try `/ticket action:close`"
                music:
                  playlist_track_remove_hint: "Try `/\u6b4c\u55ae \u67e5\u770b name:{name}`"
                ticket:
                  disabled: "Try `/\u8a2d\u5b9a`"
                """, StandardCharsets.UTF_8);

        I18nService i18n = I18nService.load(languageDir, "zh-TW");
        assertTrue(i18n.t("zh-TW", "help.content_music").contains("`/join`"));
        assertTrue(i18n.t("zh-TW", "help.content_ticket").contains("`/ticket add user:<成員>`"));
        assertTrue(i18n.t("zh-TW", "help.content_ticket").contains("`/close`"));
        assertTrue(i18n.t("zh-TW", "music.playlist_track_remove_hint").contains("`/playlist view name:{name}`"));
        assertTrue(i18n.t("zh-TW", "ticket.disabled").contains("`/settings`"));
        assertEquals("Custom help title", i18n.t("zh-TW", "help.title"));
    }

    @Test
    void allPackagedLanguagesTranslateTicketMenuAndMemberReplies(@TempDir Path languageDir) throws IOException {
        I18nService i18n = I18nService.load(languageDir, "zh-TW");
        List<String> keys = List.of("action_menu_title", "action_menu_desc", "action_menu_placeholder",
                "action_enable_desc", "action_status_desc", "action_panel_desc", "action_close_desc",
                "action_limit_desc", "action_blacklist_add_desc", "action_blacklist_remove_desc",
                "action_blacklist_list_desc", "open_command_help", "add_invalid_member", "add_closed",
                "add_no_permission", "add_success");
        for (Path file : HELP_FILES) {
            String language = file.getFileName().toString().replace(".yml", "");
            Map<?, ?> bundle = new Yaml().load(Files.readString(file, StandardCharsets.UTF_8));
            Map<?, ?> ticket = (Map<?, ?>) bundle.get("ticket");
            for (String key : keys) {
                String fullKey = "ticket." + key;
                String translated = i18n.t(language, fullKey);
                assertFalse(translated.isBlank() || translated.equals(fullKey), language + ": " + fullKey);
                assertEquals(ticket.get(key), translated, language + ": " + fullKey);
            }

            String commands = i18n.t(language, "ticket.open_command_help");
            assertTrue(commands.contains("`/ticket add`") && commands.contains("`user`")
                    && commands.contains("`/close`"), language);
            assertTrue(i18n.t(language, "ticket.add_success", Map.of("user", "<@123>")).contains("<@123>"), language);
        }
    }

    @Test
    void readmeDocumentsEveryRegisteredSlashCommand() throws IOException {
        String readme = Files.readString(README, StandardCharsets.UTF_8);
        List<String> missing = new DiscordCommandCatalog().buildCommands().stream()
                .map(CommandData::getName)
                .filter(name -> !readme.contains("/" + name))
                .toList();

        assertTrue(missing.isEmpty(), "README is missing registered slash commands: " + missing);
    }

    @Test
    void readmeAndHelpAvoidRetiredCommandEntrySyntax() throws IOException {
        assertDoesNotContainRetiredSyntax("README", Files.readString(README, StandardCharsets.UTF_8));
        for (Path helpFile : HELP_FILES) {
            String source = Files.readString(helpFile, StandardCharsets.UTF_8);
            Matcher matcher = HELP_BLOCK.matcher(source);
            assertTrue(matcher.find(), "Missing help block in " + helpFile);
            assertDoesNotContainRetiredSyntax(helpFile.toString(), matcher.group());
        }
    }

    @Test
    void editedDocumentationUsesUtf8WithoutBom() throws IOException {
        for (Path path : allDocumentationFiles()) {
            byte[] content = Files.readAllBytes(path);
            assertFalse(hasUtf8Bom(content), path + " must not contain a UTF-8 BOM");
            Files.readString(path, StandardCharsets.UTF_8);
        }
    }

    private static void assertDoesNotContainRetiredSyntax(String sourceName, String source) {
        assertFalse(CHINESE_SLASH_NAME.matcher(source).find(), sourceName + " still contains a Chinese slash name");
        for (String retiredSyntax : RETIRED_ENTRY_SYNTAX) {
            assertFalse(source.contains(retiredSyntax),
                    sourceName + " still contains retired syntax: " + retiredSyntax);
        }
    }

    private static void assertEnglishNamesAndLocalizedDescriptions(DataObject payload) {
        String name = payload.getString("name");
        assertTrue(name.matches("[a-z][a-z0-9_-]*"), name);
        assertTrue(CHINESE_TEXT.matcher(payload.getString("description")).find(), name);
        assertTrue(payload.isNull("name_localizations") || payload.getObject("name_localizations").toMap().isEmpty(), name);
        DataObject descriptions = payload.getObject("description_localizations");
        assertTrue(CHINESE_TEXT.matcher(descriptions.getString("zh-CN")).find(), name);
        String englishDescription = descriptions.getString("en-US");
        assertFalse(englishDescription.isBlank() || CHINESE_TEXT.matcher(englishDescription).find(), name);
        assertEquals(englishDescription, descriptions.getString("en-GB"), name);
        payload.optArray("options").ifPresent(options -> {
            for (int index = 0; index < options.length(); index++) {
                assertEnglishNamesAndLocalizedDescriptions(options.getObject(index));
            }
        });
    }

    private static List<Path> allDocumentationFiles() {
        return java.util.stream.Stream.concat(java.util.stream.Stream.of(README), HELP_FILES.stream()).toList();
    }

    private static boolean hasUtf8Bom(byte[] content) {
        return content.length >= 3
                && (content[0] & 0xFF) == 0xEF
                && (content[1] & 0xFF) == 0xBB
                && (content[2] & 0xFF) == 0xBF;
    }
}
