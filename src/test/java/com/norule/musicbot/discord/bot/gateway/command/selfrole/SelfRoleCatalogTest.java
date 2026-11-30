package com.norule.musicbot.discord.bot.gateway.command.selfrole;

import com.norule.musicbot.discord.bot.gateway.command.registry.DiscordCommandCatalog;
import com.norule.musicbot.i18n.I18nService;
import net.dv8tion.jda.api.interactions.DiscordLocale;
import net.dv8tion.jda.api.interactions.commands.build.SlashCommandData;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SelfRoleCatalogTest {
    @TempDir Path directory;

    @Test
    void registersGuildRoleSubcommandsWithLocalizedDescriptions() {
        var role = new DiscordCommandCatalog().buildCommands().stream().filter(command -> command.getName().equals("role"))
                .map(SlashCommandData.class::cast).findFirst().orElseThrow();
        assertEquals(3, role.getSubcommandGroups().size());
        assertEquals(List.of("list", "status", "logs"), role.getSubcommands().stream().map(sub -> sub.getName()).toList());
        var data = role.toData();
        assertTrue(data.toString().contains(DiscordLocale.CHINESE_CHINA.getLocale()));
        assertTrue(data.toString().contains(DiscordLocale.ENGLISH_US.getLocale()));
    }

    @Test
    void bundlesResolveRoleRepliesInAllSupportedLanguages() {
        I18nService i18n = I18nService.load(directory, "zh-TW");
        for (String key : List.of("placeholder", "capacity_unknown", "cycle", "pending", "saved_refresh")) {
            String fullKey = "self_role." + key;
            var values = List.of(i18n.t("zh-TW", fullKey), i18n.t("zh-CN", fullKey), i18n.t("en", fullKey));
            assertTrue(values.stream().noneMatch(fullKey::equals), fullKey);
            assertNotEquals(values.getFirst(), values.getLast(), fullKey);
        }
    }
}
