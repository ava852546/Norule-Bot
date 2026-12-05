package com.norule.musicbot.discord.bot.gateway.command.settings.view;

import com.norule.musicbot.ModerationService;
import com.norule.musicbot.discord.bot.gateway.panel.MusicPanelTargetResolver;
import com.norule.musicbot.i18n.I18nService;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.channel.attribute.ICategorizableChannel;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.entities.channel.middleman.AudioChannel;

import java.util.function.Supplier;

public final class SettingsInfoView {
    private final Supplier<I18nService> i18n;
    private final SettingsUiText uiText;

    public SettingsInfoView(Supplier<I18nService> i18n, ModerationService moderation) {
        this.i18n = i18n;
        this.uiText = new SettingsUiText(i18n, moderation);
    }

    public String text(String lang, String key) {
        String value = i18n.get().t(lang, key);
        return value == null || value.isBlank() || value.equals(key) ? "—" : value;
    }

    public String channel(Guild guild, String lang, Long id, boolean voice, boolean usesDefault) {
        if (id == null) return text(lang, usesDefault ? "settings.panel.uses_default" : "settings.info_channels_none");
        var channel = guild.getGuildChannelById(id);
        if (voice ? channel instanceof AudioChannel : channel instanceof TextChannel) return channel.getAsMention();
        return text(lang, "settings.panel.unavailable_channel");
    }

    public String musicChannel(Guild guild, String lang, Long id) {
        if (id == null) return text(lang, "settings.info_channels_none");
        return MusicPanelTargetResolver.resolve(guild, id, null).available()
                ? "<#" + id + ">" : text(lang, "settings.panel.unavailable_channel");
    }

    public String category(Guild guild, String lang, Long id) {
        if (id == null) return text(lang, "settings.info_channels_none");
        if (guild.getGuildChannelById(id) instanceof ICategorizableChannel channel) {
            var category = channel.getParentCategory();
            return category == null ? text(lang, "settings.info_channels_none") : category.getAsMention();
        }
        return text(lang, "settings.panel.unavailable_channel");
    }

    public String role(Guild guild, String lang, long id) {
        var role = guild.getRoleById(id);
        return role == null ? text(lang, "settings.panel.unavailable_role") : role.getAsMention();
    }

    public String template(String lang, String value, String defaultValue) {
        if (value == null || value.isBlank()) return text(lang, "settings.panel.uses_default");
        return value.equals(defaultValue) ? text(lang, "settings.panel.uses_default") + "\n" + value : value;
    }

    public String bestNumberLabel(String lang) {
        return text(lang, "settings.panel.best_number");
    }

    public String contributorsLabel(String lang) {
        return text(lang, "settings.panel.top_contributors");
    }

    public String contributors(Guild guild, String lang) {
        return uiText.formatNumberChainTopContributors(guild, lang);
    }
}
