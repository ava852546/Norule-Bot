package com.norule.musicbot.discord.bot.gateway.command.settings;

import java.util.List;

import static com.norule.musicbot.discord.bot.gateway.command.settings.SettingsForm.*;

enum SettingsPage {
    OVERVIEW("info_section_overview", LANGUAGE, RELOAD, RESET),
    MUSIC("info_music", PANEL_MODE, AUTOPLAY, MUSIC_CHANNEL, REPEAT_MODE, ROOM_TRIGGER),
    NOTIFICATIONS("info_notifications", NOTIFICATIONS_ENABLED, JOIN_ENABLED, LEAVE_ENABLED, VOICE_ENABLED,
            MEMBER_CHANNEL, JOIN_CHANNEL, LEAVE_CHANNEL, VOICE_CHANNEL),
    TEMPLATES("info_notification_templates", JOIN_TEMPLATE, LEAVE_TEMPLATE, VOICE_JOIN_TEMPLATE,
            VOICE_LEAVE_TEMPLATE, VOICE_MOVE_TEMPLATE, RESET_TEMPLATES),
    LOGS("info_message_logs", DEFAULT_LOG, MESSAGE_LOG, ROLE_LOG, MODERATION_LOG, COMMAND_LOG, CHANNEL_LOG),
    FILTERS("log_settings.title", ADD_MEMBER, REMOVE_MEMBER, ADD_ROLE, REMOVE_ROLE,
            ADD_CHANNEL, REMOVE_CHANNEL, ADD_PREFIX, REMOVE_PREFIX),
    PRIVATE_ROOM("info_private_room", ROOM_ENABLED, ROOM_TRIGGER, ROOM_LIMIT),
    NUMBER_CHAIN("info_number_chain", NUMBER_ENABLED, NUMBER_CHANNEL, NUMBER_RESET),
    WORD_CHAIN("info_word_chain", WORD_ENABLED, WORD_CHANNEL, WORD_RESET),
    MODULES("info_module", MODULE),
    LANGUAGES("info_language", LANGUAGE);

    final String label;
    final List<SettingsForm> forms;

    SettingsPage(String label, SettingsForm... forms) {
        this.label = "settings." + label;
        this.forms = List.of(forms);
    }
}
