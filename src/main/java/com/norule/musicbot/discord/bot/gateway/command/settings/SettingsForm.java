package com.norule.musicbot.discord.bot.gateway.command.settings;

import net.dv8tion.jda.api.components.buttons.Button;
import net.dv8tion.jda.api.entities.channel.ChannelType;

enum SettingsForm {
    LANGUAGE("info_language", Kind.LANGUAGE),
    RELOAD("reload", Kind.RELOAD),
    RESET("reset", Kind.RESET),
    PANEL_MODE("music.panel_mode_label", Kind.MODE),
    AUTOPLAY("key_music_autoplayEnabled", Kind.BOOLEAN),
    MUSIC_CHANNEL("key_music_commandChannelId", Kind.MUSIC_CHANNEL),
    REPEAT_MODE("info_key_default_repeat_mode", Kind.REPEAT),
    ROOM_TRIGGER("key_privateRoom_triggerVoiceChannelId", Kind.VOICE_CHANNEL),
    ROOM_ENABLED("key_privateRoom_enabled", Kind.BOOLEAN),
    ROOM_LIMIT("key_privateRoom_userLimit", Kind.TEXT),
    NOTIFICATIONS_ENABLED("key_notifications_enabled", Kind.BOOLEAN),
    JOIN_ENABLED("key_notifications_memberJoinEnabled", Kind.BOOLEAN),
    LEAVE_ENABLED("key_notifications_memberLeaveEnabled", Kind.BOOLEAN),
    VOICE_ENABLED("key_notifications_voiceLogEnabled", Kind.BOOLEAN),
    MEMBER_CHANNEL("key_notifications_memberChannelId", Kind.TEXT_CHANNEL),
    JOIN_CHANNEL("info_key_member_join_channel", Kind.TEXT_CHANNEL),
    LEAVE_CHANNEL("info_key_member_leave_channel", Kind.TEXT_CHANNEL),
    VOICE_CHANNEL("key_notifications_voiceChannelId", Kind.TEXT_CHANNEL),
    DEFAULT_LOG("info_key_log_channel", Kind.TEXT_CHANNEL),
    MESSAGE_LOG("info_key_message_log_channel", Kind.TEXT_CHANNEL),
    ROLE_LOG("info_key_log_role_channel", Kind.TEXT_CHANNEL),
    MODERATION_LOG("info_key_log_moderation_channel", Kind.TEXT_CHANNEL),
    COMMAND_LOG("info_key_log_command_channel", Kind.TEXT_CHANNEL),
    CHANNEL_LOG("info_key_log_channel_events_channel", Kind.TEXT_CHANNEL),
    JOIN_TEMPLATE("info_key_member_join_template", Kind.TEMPLATE),
    LEAVE_TEMPLATE("info_key_member_leave_template", Kind.TEMPLATE),
    VOICE_JOIN_TEMPLATE("info_key_voice_join_template", Kind.TEMPLATE),
    VOICE_LEAVE_TEMPLATE("info_key_voice_leave_template", Kind.TEMPLATE),
    VOICE_MOVE_TEMPLATE("info_key_voice_move_template", Kind.TEMPLATE),
    RESET_TEMPLATES("panel.reset_templates", Kind.CONFIRM),
    ADD_MEMBER("log_settings.ignore_member", Kind.USER),
    REMOVE_MEMBER("panel.remove_member", Kind.USER),
    ADD_ROLE("panel.add_role", Kind.ROLE),
    REMOVE_ROLE("panel.remove_role", Kind.ROLE),
    ADD_CHANNEL("log_settings.ignore_channel", Kind.TEXT_CHANNEL),
    REMOVE_CHANNEL("panel.remove_channel", Kind.TEXT_CHANNEL),
    ADD_PREFIX("log_settings.ignore_prefix", Kind.TEXT),
    REMOVE_PREFIX("panel.remove_prefix", Kind.TEXT),
    NUMBER_ENABLED("info_key_number_chain_enabled", Kind.BOOLEAN),
    NUMBER_CHANNEL("info_key_number_chain_channel", Kind.TEXT_CHANNEL),
    NUMBER_RESET("panel.reset_progress", Kind.CONFIRM),
    WORD_ENABLED("info_key_word_chain_enabled", Kind.BOOLEAN),
    WORD_CHANNEL("info_key_word_chain_channel", Kind.TEXT_CHANNEL),
    WORD_RESET("panel.reset_progress", Kind.CONFIRM),
    MODULE("panel.modules_edit", Kind.MODULE),
    LOGS_ENABLED("key_messageLogs_enabled", Kind.BOOLEAN),
    WELCOME_ENABLED("key_welcome_enabled", Kind.BOOLEAN),
    ROLE_LOG_ENABLED("info_key_log_role", Kind.BOOLEAN),
    MODERATION_LOG_ENABLED("info_key_log_moderation", Kind.BOOLEAN),
    COMMAND_LOG_ENABLED("info_key_log_command_usage", Kind.BOOLEAN),
    CHANNEL_LOG_ENABLED("info_key_log_channel_lifecycle", Kind.BOOLEAN),
    TICKET_ENABLED("key_ticket_enabled", Kind.BOOLEAN);

    enum Kind {
        LANGUAGE, RELOAD, RESET, MODE, BOOLEAN, REPEAT, TEXT, TEMPLATE, CONFIRM, USER, ROLE,
        TEXT_CHANNEL, VOICE_CHANNEL, MUSIC_CHANNEL, MODULE
    }

    final String label;
    final Kind kind;

    SettingsForm(String label, Kind kind) {
        this.label = label.startsWith("music.") ? label : "settings." + label;
        this.kind = kind;
    }

    boolean removesFilter() {
        return this == REMOVE_MEMBER || this == REMOVE_ROLE || this == REMOVE_CHANNEL || this == REMOVE_PREFIX;
    }

    boolean editsFilter() {
        return removesFilter() || this == ADD_MEMBER || this == ADD_ROLE || this == ADD_CHANNEL || this == ADD_PREFIX;
    }

    Button button(String id, String caption) {
        if (removesFilter() || kind == Kind.RESET || kind == Kind.CONFIRM) return Button.danger(id, caption);
        if (kind == Kind.RELOAD) return Button.secondary(id, caption);
        return Button.primary(id, caption);
    }

    boolean opensModal() {
        return kind == Kind.TEMPLATE || kind == Kind.TEXT;
    }

    boolean isEntity() {
        return switch (kind) {
            case TEXT_CHANNEL, VOICE_CHANNEL, MUSIC_CHANNEL, USER, ROLE -> true;
            default -> false;
        };
    }

    boolean acceptsChannel(ChannelType type) {
        return switch (kind) {
            case TEXT_CHANNEL -> type == ChannelType.TEXT;
            case VOICE_CHANNEL -> type == ChannelType.VOICE || type == ChannelType.STAGE;
            case MUSIC_CHANNEL -> switch (type) {
                case TEXT, NEWS, GUILD_PUBLIC_THREAD, GUILD_PRIVATE_THREAD, GUILD_NEWS_THREAD, VOICE -> true;
                default -> false;
            };
            default -> false;
        };
    }
}
