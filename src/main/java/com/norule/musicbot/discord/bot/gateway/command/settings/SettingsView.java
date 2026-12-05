package com.norule.musicbot.discord.bot.gateway.command.settings;

import com.norule.musicbot.ModerationService;
import com.norule.musicbot.config.BotConfig;
import com.norule.musicbot.config.GuildSettingsService.GuildSettings;
import com.norule.musicbot.discord.bot.gateway.command.settings.view.SettingsInfoView;
import com.norule.musicbot.domain.discord.DiscordEmbedSanitizer;
import com.norule.musicbot.domain.music.MusicPanelMode;
import com.norule.musicbot.domain.wordchain.WordChainStatusSnapshot;
import com.norule.musicbot.i18n.I18nService;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.components.actionrow.ActionRow;
import net.dv8tion.jda.api.components.buttons.Button;
import net.dv8tion.jda.api.components.selections.EntitySelectMenu;
import net.dv8tion.jda.api.components.selections.SelectOption;
import net.dv8tion.jda.api.components.selections.StringSelectMenu;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.entities.channel.ChannelType;

import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static com.norule.musicbot.discord.bot.gateway.component.ComponentIds.SETTINGS_PANEL_PREFIX;

final class SettingsView {
    private static final int ITEMS_PER_PAGE = 8;
    private static final int COLOR = 0x2B9D8F;
    private static final String PANEL = "settings.panel.";
    static final List<SettingsForm> MODULES = List.of(
            SettingsForm.NOTIFICATIONS_ENABLED, SettingsForm.LOGS_ENABLED, SettingsForm.WELCOME_ENABLED,
            SettingsForm.JOIN_ENABLED, SettingsForm.LEAVE_ENABLED, SettingsForm.VOICE_ENABLED,
            SettingsForm.COMMAND_LOG_ENABLED, SettingsForm.CHANNEL_LOG_ENABLED, SettingsForm.ROLE_LOG_ENABLED,
            SettingsForm.MODERATION_LOG_ENABLED, SettingsForm.AUTOPLAY, SettingsForm.NUMBER_ENABLED,
            SettingsForm.TICKET_ENABLED, SettingsForm.ROOM_ENABLED);
    static final List<String> RESETS = List.of("language", "notifications", "message-logs", "music",
            "private-room", "ticket", "number-chain", "all");

    record Rendered(MessageEmbed embed, List<ActionRow> rows, int index) {}
    private record Field(String label, String value) {}

    private final Supplier<I18nService> i18n;
    private final ModerationService moderation;
    private final Supplier<BotConfig.Notifications> notificationDefaults;
    private final SettingsInfoView info;
    private volatile Supplier<String> dashboardBase = () -> "";

    SettingsView(Supplier<I18nService> i18n, ModerationService moderation, Supplier<BotConfig.Notifications> notificationDefaults) {
        this.i18n = i18n;
        this.moderation = moderation;
        this.notificationDefaults = notificationDefaults;
        this.info = new SettingsInfoView(i18n, moderation);
    }

    void initializeDashboard(Supplier<String> dashboardBase) {
        this.dashboardBase = dashboardBase;
    }

    Rendered render(SettingsSession session, SettingsSession.Screen screen, Guild guild, GuildSettings current,
                    WordChainStatusSnapshot word, String lang, String notice) {
        String prefix = idPrefix(session, screen.revision());
        var embed = new EmbedBuilder().setColor(COLOR).setTitle(DiscordEmbedSanitizer.sanitizeTitle(
                text(lang, PANEL + "title") + " · " + text(lang, screen.page().label)));
        if (notice != null) embed.setDescription(DiscordEmbedSanitizer.sanitizeDescription(notice));
        var rows = new ArrayList<ActionRow>();
        if (screen.form() != null) {
            editor(embed, rows, prefix, screen, current, word, guild, lang);
            rows.add(controls(prefix, screen.page(), guild, lang, true));
            return new Rendered(embed.build(), rows, screen.index());
        }

        var fields = fields(screen.page(), guild, current, word, lang);
        int pageSize = screen.page() == SettingsPage.TEMPLATES ? 4 : ITEMS_PER_PAGE;
        int last = Math.max(0, (fields.size() - 1) / pageSize);
        int index = Math.clamp(screen.index(), 0, last);
        fields.stream().skip((long) index * pageSize).limit(pageSize)
                .forEach(field -> addField(embed, field.label(), field.value()));
        if (screen.page() == SettingsPage.MUSIC) embed.setFooter(text(lang, "settings.music_auto_leave_policy"));
        if (last > 0) embed.setFooter((index + 1) + " / " + (last + 1));

        var categories = StringSelectMenu.create(prefix + "page")
                .setPlaceholder(text(lang, "settings.info_select_placeholder"));
        for (var page : SettingsPage.values()) {
            categories.addOptions(option(text(lang, page.label), page.name()).withDefault(page == screen.page()));
        }
        rows.add(ActionRow.of(categories.build()));

        var buttons = new ArrayList<Button>();
        for (var form : screen.page().forms) {
            String label = text(lang, form.label);
            if (form.kind != SettingsForm.Kind.CONFIRM && form.kind != SettingsForm.Kind.RESET
                    && form.kind != SettingsForm.Kind.RELOAD && form != SettingsForm.MODULE && !form.editsFilter()) {
                label = translate(lang, PANEL + "edit", Map.of("setting", label));
            }
            Button button = form.button(prefix + "open:" + form.name(), limit(label, 80));
            buttons.add(screen.page() == SettingsPage.WORD_CHAIN && word == null ? button.asDisabled() : button);
        }
        for (int i = 0; i < buttons.size(); i += 5) {
            rows.add(ActionRow.of(buttons.subList(i, Math.min(i + 5, buttons.size()))));
        }
        if (last > 0) {
            rows.add(ActionRow.of(
                    Button.secondary(prefix + "prev", text(lang, "leveling.panel.previous")).withDisabled(index == 0),
                    Button.secondary(prefix + "next", text(lang, "leveling.panel.next")).withDisabled(index == last)));
        }
        rows.add(controls(prefix, screen.page(), guild, lang, false));
        return new Rendered(embed.build(), rows, index);
    }

    static String idPrefix(SettingsSession session, int revision) {
        return SETTINGS_PANEL_PREFIX + session.token + ":" + revision + ":";
    }

    private void editor(EmbedBuilder embed, List<ActionRow> rows, String prefix, SettingsSession.Screen screen,
                        GuildSettings current, WordChainStatusSnapshot word, Guild guild, String lang) {
        SettingsForm form = screen.form();
        String target = text(lang, form.label);
        if (screen.confirmation() != null) {
            if (form == SettingsForm.RESET) target = text(lang, "settings.reset_target_" + screen.confirmation());
            addField(embed, text(lang, "settings.reset_confirm_title"),
                    translate(lang, "settings.reset_confirm_desc", Map.of("target", target)));
            rows.add(ActionRow.of(Button.danger(prefix + "confirm", text(lang, "settings.reset_confirm_button"))));
            return;
        }
        addField(embed, target, text(lang, form.kind == SettingsForm.Kind.RESET ? "settings.reset_desc" : PANEL + "pick"));
        if (form.isEntity()) {
            EntitySelectMenu.SelectTarget type = switch (form.kind) {
                case USER -> EntitySelectMenu.SelectTarget.USER;
                case ROLE -> EntitySelectMenu.SelectTarget.ROLE;
                default -> EntitySelectMenu.SelectTarget.CHANNEL;
            };
            var select = EntitySelectMenu.create(prefix + "entity", type).setRequiredRange(1, 1);
            if (type == EntitySelectMenu.SelectTarget.CHANNEL) {
                select.setChannelTypes(Arrays.stream(ChannelType.values()).filter(form::acceptsChannel).toList());
            }
            rows.add(ActionRow.of(select.build()));
            addStoredFilterPicker(rows, prefix, form, current, guild, lang);
            return;
        }
        var select = StringSelectMenu.create(prefix + "value");
        switch (form.kind) {
            case RESET -> RESETS.forEach(value -> select.addOptions(option(text(lang, "settings.reset_option_" + value.replace('-', '_')), value)));
            case MODULE -> MODULES.forEach(value -> select.addOptions(option(text(lang, value.label), value.name())));
            case LANGUAGE -> i18n.get().getAvailableLanguages().entrySet().stream().limit(25).forEach(entry ->
                    select.addOptions(option(entry.getValue(), entry.getKey()).withDefault(entry.getKey().equalsIgnoreCase(current.getLanguage()))));
            case MODE -> {
                for (MusicPanelMode mode : MusicPanelMode.values()) {
                    select.addOptions(option(mode(lang, mode), mode.name()).withDefault(mode == current.getMusic().getPanelMode()));
                }
            }
            case REPEAT -> {
                for (var mode : BotConfig.Music.RepeatMode.values()) {
                    select.addOptions(option(repeat(lang, mode), mode.name()).withDefault(mode == current.getMusic().getDefaultRepeatMode()));
                }
            }
            case BOOLEAN -> {
                boolean enabled = SettingsChanges.enabled(form, current, moderation, guild.getIdLong(), word);
                rows.add(ActionRow.of(Button.success(prefix + "enable", bool(lang, true)).withDisabled(enabled),
                        Button.secondary(prefix + "disable", bool(lang, false)).withDisabled(!enabled)));
                return;
            }
            default -> throw new IllegalArgumentException("Unexpected settings editor: " + form);
        }
        rows.add(ActionRow.of(select.build()));
    }

    private void addStoredFilterPicker(List<ActionRow> rows, String prefix, SettingsForm form, GuildSettings current,
                                       Guild guild, String lang) {
        var logs = current.getMessageLogs();
        List<Long> missing = switch (form) {
            case REMOVE_CHANNEL -> logs.getIgnoredChannelIds().stream().filter(id -> guild.getTextChannelById(id) == null).toList();
            case REMOVE_ROLE -> logs.getIgnoredRoleIds().stream().filter(id -> guild.getRoleById(id) == null).toList();
            default -> List.of();
        };
        if (missing.isEmpty()) return;
        var menu = StringSelectMenu.create(prefix + "stored-filter").setPlaceholder(text(lang, PANEL + "remove_unavailable"));
        for (int i = 0; i < Math.min(25, missing.size()); i++) {
            String label = text(lang, PANEL + (form == SettingsForm.REMOVE_ROLE ? "unavailable_role" : "unavailable_channel"));
            menu.addOptions(option(label + " (" + (i + 1) + ")", Long.toUnsignedString(missing.get(i))));
        }
        rows.add(ActionRow.of(menu.build()));
    }

    private ActionRow controls(String prefix, SettingsPage page, Guild guild, String lang, boolean editing) {
        var controls = new ArrayList<Button>();
        if (editing) controls.add(Button.secondary(prefix + "cancel", text(lang, "leveling.panel.cancel")));
        if (page != SettingsPage.OVERVIEW) {
            controls.add(Button.secondary(prefix + "home", text(lang, "leveling.panel.back")));
        }
        controls.add(Button.secondary(prefix + "refresh", text(lang, "leveling.panel.refresh")));
        String link = dashboardUrl(guild.getIdLong());
        if (!link.isEmpty()) controls.add(Button.link(link, text(lang, "leveling.panel.dashboard")));
        return ActionRow.of(controls);
    }

    private String dashboardUrl(long guildId) {
        String configured = dashboardBase.get();
        if (configured == null || configured.isBlank()) return "";
        try {
            URI base = URI.create(configured.strip());
            if (base.getHost() == null || base.getUserInfo() != null || base.getQuery() != null
                    || base.getFragment() != null || !("https".equalsIgnoreCase(base.getScheme())
                    || "http".equalsIgnoreCase(base.getScheme()))) return "";
            String link = base.toASCIIString().replaceFirst("/+$", "") + "/?guild=" + guildId + "#general";
            return link.length() <= 512 ? link : "";
        } catch (IllegalArgumentException invalid) {
            return "";
        }
    }

    private List<Field> fields(SettingsPage page, Guild guild, GuildSettings s, WordChainStatusSnapshot word, String lang) {
        var n = s.getNotifications();
        var logs = s.getMessageLogs();
        var music = s.getMusic();
        var room = s.getPrivateRoom();
        long id = guild.getIdLong();
        return switch (page) {
            case OVERVIEW -> List.of(field(lang, "info_language", language(s.getLanguage())),
                    new Field(text(lang, PANEL + "guild"), guild.getName()),
                    flag(lang, "key_notifications_enabled", n.isEnabled()),
                    flag(lang, "key_messageLogs_enabled", logs.isEnabled()),
                    flag(lang, "key_privateRoom_enabled", room.isEnabled()),
                    flag(lang, "key_numberChain_enabled", moderation.isNumberChainEnabled(id)));
            case LANGUAGES -> List.of(field(lang, "info_language", language(s.getLanguage())));
            case MUSIC -> List.of(new Field(text(lang, SettingsForm.PANEL_MODE.label), mode(lang, music.getPanelMode())),
                    flag(lang, "key_music_autoplayEnabled", music.isAutoplayEnabled()),
                    field(lang, "info_key_default_repeat_mode", repeat(lang, music.getDefaultRepeatMode())),
                    field(lang, "info_key_music_command_channel", info.musicChannel(guild, lang, music.getCommandChannelId())),
                    field(lang, "info_key_trigger_channel", info.channel(guild, lang, room.getTriggerVoiceChannelId(), true, false)));
            case NOTIFICATIONS -> List.of(flag(lang, "info_key_enabled", n.isEnabled()),
                    flag(lang, "info_key_member_join_enabled", n.isMemberJoinEnabled()),
                    flag(lang, "info_key_member_leave_enabled", n.isMemberLeaveEnabled()),
                    flag(lang, "info_key_voice_log_enabled", n.isVoiceLogEnabled()),
                    field(lang, "info_key_member_channel_mode", text(lang, n.getMemberJoinChannelId() != null
                            || n.getMemberLeaveChannelId() != null ? "settings.logs_member_mode_split" : "settings.logs_member_mode_shared")),
                    channel(guild, lang, "info_key_member_channel", n.getMemberChannelId(), false),
                    channel(guild, lang, "info_key_member_join_channel", n.getMemberJoinChannelId(), false),
                    channel(guild, lang, "info_key_member_leave_channel", n.getMemberLeaveChannelId(), false),
                    channel(guild, lang, "info_key_voice_channel", n.getVoiceChannelId(), false));
            case TEMPLATES -> Stream.of(template(lang, SettingsForm.JOIN_TEMPLATE, n.getMemberJoinMessage()),
                    List.of(field(lang, "info_key_member_join_color", color(n.getMemberJoinColor()))),
                    template(lang, SettingsForm.LEAVE_TEMPLATE, n.getMemberLeaveMessage()),
                    List.of(field(lang, "info_key_member_leave_color", color(n.getMemberLeaveColor()))),
                    template(lang, SettingsForm.VOICE_JOIN_TEMPLATE, n.getVoiceJoinMessage()),
                    template(lang, SettingsForm.VOICE_LEAVE_TEMPLATE, n.getVoiceLeaveMessage()),
                    template(lang, SettingsForm.VOICE_MOVE_TEMPLATE, n.getVoiceMoveMessage())).flatMap(List::stream).toList();
            case LOGS -> List.of(flag(lang, "info_key_enabled", logs.isEnabled()),
                    channel(guild, lang, "info_key_log_channel", logs.getChannelId(), false),
                    channel(guild, lang, "info_key_message_log_channel", logs.getMessageLogChannelId(), true),
                    channel(guild, lang, "info_key_log_role_channel", logs.getRoleLogChannelId(), true),
                    channel(guild, lang, "info_key_log_moderation_channel", logs.getModerationLogChannelId(), true),
                    channel(guild, lang, "info_key_log_command_channel", logs.getCommandUsageChannelId(), true),
                    channel(guild, lang, "info_key_log_channel_events_channel", logs.getChannelLifecycleChannelId(), true),
                    flag(lang, "info_key_log_role", logs.isRoleLogEnabled()),
                    flag(lang, "info_key_log_moderation", logs.isModerationLogEnabled()),
                    flag(lang, "info_key_log_command_usage", logs.isCommandUsageLogEnabled()),
                    flag(lang, "info_key_log_channel_lifecycle", logs.isChannelLifecycleLogEnabled()));
            case FILTERS -> Stream.of(
                    list(lang, "info_key_log_ignored_members", logs.getIgnoredMemberIds().stream().map(member -> "<@" + member + ">")),
                    list(lang, "panel.ignored_roles", logs.getIgnoredRoleIds().stream().map(role -> info.role(guild, lang, role))),
                    list(lang, "info_key_log_ignored_channels", logs.getIgnoredChannelIds().stream().map(channel ->
                            info.channel(guild, lang, channel, false, false))),
                    list(lang, "info_key_log_ignored_prefixes", logs.getIgnoredPrefixes().stream().map(prefix ->
                            "`" + prefix.replace("`", "'").replace('\n', ' ') + "`"))).flatMap(List::stream).toList();
            case PRIVATE_ROOM -> List.of(flag(lang, "info_key_enabled", room.isEnabled()),
                    field(lang, "info_key_trigger_channel", info.channel(guild, lang, room.getTriggerVoiceChannelId(), true, false)),
                    field(lang, "info_key_category_auto", info.category(guild, lang, room.getTriggerVoiceChannelId())),
                    field(lang, "info_key_user_limit", room.getUserLimit() == 0 ? text(lang, "room_settings.unlimited") : Integer.toString(room.getUserLimit())));
            case NUMBER_CHAIN -> List.of(flag(lang, "info_key_number_chain_enabled", moderation.isNumberChainEnabled(id)),
                    channel(guild, lang, "info_key_number_chain_channel", moderation.getNumberChainChannelId(id), false),
                    field(lang, "info_key_number_chain_next", String.valueOf(moderation.getNumberChainNext(id))),
                    new Field(info.bestNumberLabel(lang), String.valueOf(moderation.getNumberChainHighestNumber(id))),
                    new Field(info.contributorsLabel(lang), info.contributors(guild, lang)));
            case WORD_CHAIN -> word == null ? List.of(field(lang, "info_word_chain", text(lang, PANEL + "unavailable")))
                    : List.of(flag(lang, "info_key_word_chain_enabled", word.enabled()),
                            channel(guild, lang, "info_key_word_chain_channel", word.channelId(), false),
                            field(lang, "info_key_word_chain_last_word", word.lastWord() == null || word.lastWord().isBlank()
                                    ? text(lang, PANEL + "none") : word.lastWord()),
                            field(lang, "info_key_word_chain_next", word.nextRequiredStartLetter() == null
                                    ? text(lang, PANEL + "none") : String.valueOf(word.nextRequiredStartLetter())),
                            field(lang, "info_key_word_chain_chain_count", String.valueOf(word.chainCount())),
                            field(lang, "panel.words_used", String.valueOf(word.usedWordCount())));
            case MODULES -> Stream.concat(MODULES.stream().map(form -> new Field(text(lang, form.label),
                            bool(lang, SettingsChanges.enabled(form, s, moderation, id, word)))),
                    Stream.of(field(lang, "key_ticket_maxOpenPerUser", String.valueOf(s.getTicket().getMaxOpenPerUser())),
                            field(lang, "key_ticket_blacklistUserIds", String.valueOf(s.getTicket().getBlacklistedUserIds().size())))).toList();
        };
    }

    private List<Field> template(String lang, SettingsForm form, String value) {
        String label = text(lang, form.label);
        String content = info.template(lang, value, SettingsChanges.templateValue(form, notificationDefaults.get()));
        var fields = new ArrayList<Field>();
        int start = 0;
        while (start < content.length()) {
            int end = Math.min(start + 1000, content.length());
            if (end < content.length() && Character.isHighSurrogate(content.charAt(end - 1))) end--;
            fields.add(new Field(label, content.substring(start, end)));
            start = end;
        }
        return fields;
    }

    private List<Field> list(String lang, String key, Stream<String> values) {
        List<String> entries = values.toList();
        if (entries.isEmpty()) return List.of(field(lang, key, text(lang, PANEL + "none")));
        var fields = new ArrayList<Field>();
        for (int i = 0; i < entries.size(); i += 5) {
            fields.add(field(lang, key, String.join("\n", entries.subList(i, Math.min(i + 5, entries.size())))));
        }
        return fields;
    }

    private Field channel(Guild guild, String lang, String key, Long id, boolean useDefault) {
        return field(lang, key, info.channel(guild, lang, id, false, useDefault));
    }

    private Field flag(String lang, String key, boolean value) {
        return field(lang, key, bool(lang, value));
    }

    private Field field(String lang, String key, String value) {
        return new Field(text(lang, "settings." + key), value);
    }

    String text(String lang, String key) {
        return info.text(lang, key);
    }

    String translate(String lang, String key, Map<String, String> args) {
        String value = i18n.get().t(lang, key, args);
        return value == null || value.isBlank() || value.equals(key) ? text(lang, key) : value;
    }

    String language(String code) {
        return i18n.get().getAvailableLanguages().getOrDefault(code, code);
    }

    private String mode(String lang, MusicPanelMode mode) {
        return text(lang, "music.panel_mode_" + mode.name().toLowerCase(Locale.ROOT));
    }

    private String repeat(String lang, BotConfig.Music.RepeatMode mode) {
        return text(lang, "settings.panel.repeat_" + mode.name().toLowerCase(Locale.ROOT));
    }

    private String bool(String lang, boolean enabled) {
        return text(lang, PANEL + (enabled ? "enabled" : "disabled"));
    }

    static String color(int value) {
        return String.format("#%06X", value & 0xFFFFFF);
    }

    static String limit(String value, int max) {
        if (value.length() <= max) return value;
        int end = max - 1;
        if (end > 0 && Character.isHighSurrogate(value.charAt(end - 1))) end--;
        return value.substring(0, end) + "…";
    }

    private static SelectOption option(String caption, String value) {
        return SelectOption.of(limit(caption, 100), value);
    }

    private static void addField(EmbedBuilder embed, String label, String value) {
        int room = Math.min(MessageEmbed.VALUE_MAX_LENGTH, 5900 - embed.length() - label.length());
        if (room > 1) embed.addField(DiscordEmbedSanitizer.sanitizeFieldName(label),
                limit(value == null || value.isBlank() ? "—" : value, room), false);
    }
}
