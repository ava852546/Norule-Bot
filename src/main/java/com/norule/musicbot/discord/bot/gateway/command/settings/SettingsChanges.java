package com.norule.musicbot.discord.bot.gateway.command.settings;

import com.norule.musicbot.ModerationService;
import com.norule.musicbot.config.BotConfig;
import com.norule.musicbot.config.GuildSettingsService.GuildSettings;
import com.norule.musicbot.config.domain.QuestNotificationConfig;
import com.norule.musicbot.discord.bot.app.MusicCommandService;
import com.norule.musicbot.discord.bot.gateway.DeferredInteractionResponse;
import com.norule.musicbot.discord.bot.gateway.command.music.MusicTextResolver;
import com.norule.musicbot.discord.bot.gateway.panel.MusicPanelModeResolver;
import com.norule.musicbot.discord.bot.gateway.panel.MusicPanelTargetResolver;
import com.norule.musicbot.discord.bot.service.privateroom.PrivateRoomPermissions;
import com.norule.musicbot.domain.music.MusicPanelMode;
import com.norule.musicbot.domain.wordchain.WordChainStatusSnapshot;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.channel.middleman.GuildChannel;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.Stream;

final class SettingsChanges {
    static final class Rejected extends RuntimeException {
        Rejected(String message) {
            super(message);
        }
    }

    private final MusicCommandService owner;
    private final SettingsView view;

    SettingsChanges(MusicCommandService owner, SettingsView view) {
        this.owner = owner;
        this.view = view;
    }

    static boolean enabled(SettingsForm form, GuildSettings s, ModerationService moderation, long guildId,
                           WordChainStatusSnapshot word) {
        return switch (form) {
            case AUTOPLAY -> s.getMusic().isAutoplayEnabled();
            case ROOM_ENABLED -> s.getPrivateRoom().isEnabled();
            case NOTIFICATIONS_ENABLED -> s.getNotifications().isEnabled();
            case JOIN_ENABLED -> s.getNotifications().isMemberJoinEnabled();
            case LEAVE_ENABLED -> s.getNotifications().isMemberLeaveEnabled();
            case VOICE_ENABLED -> s.getNotifications().isVoiceLogEnabled();
            case LOGS_ENABLED -> s.getMessageLogs().isEnabled();
            case WELCOME_ENABLED -> s.getWelcome().isEnabled();
            case ROLE_LOG_ENABLED -> s.getMessageLogs().isRoleLogEnabled();
            case MODERATION_LOG_ENABLED -> s.getMessageLogs().isModerationLogEnabled();
            case COMMAND_LOG_ENABLED -> s.getMessageLogs().isCommandUsageLogEnabled();
            case CHANNEL_LOG_ENABLED -> s.getMessageLogs().isChannelLifecycleLogEnabled();
            case TICKET_ENABLED -> s.getTicket().isEnabled();
            case NUMBER_ENABLED -> moderation.isNumberChainEnabled(guildId);
            case WORD_ENABLED -> word != null && word.enabled();
            default -> throw new IllegalArgumentException("Unexpected settings toggle: " + form);
        };
    }

    CompletableFuture<String> toggle(Guild guild, SettingsForm form, boolean enabled, GuildSettings version, String lang) {
        long id = guild.getIdLong();
        if (form == SettingsForm.NUMBER_ENABLED) {
            owner.moderationService().setNumberChainEnabled(id, enabled);
            return saved(lang);
        }
        if (form == SettingsForm.WORD_ENABLED) {
            return wordStatus(id).thenCompose(word -> {
                if (word == null) throw reject(lang, "settings.panel.unavailable");
                if (enabled && !word.enabled()) {
                    if (word.channelId() == null) throw reject(lang, "settings.word_chain_channel_required");
                    validateTextChannel(guild, word.channelId(), lang, false);
                }
                return owner.wordChainOps().setEnabledIfChannelUnchanged(id, enabled, word.channelId()).thenCompose(applied -> {
                    if (!applied) throw reject(lang, "settings.panel.changed");
                    return saved(lang);
                });
            });
        }
        update(id, version, lang, s -> {
            if (enabled && requiresLogChannel(form) && !s.getMessageLogs().isEnabled() && s.getMessageLogs().getChannelId() == null) {
                throw reject(lang, "settings.logs_default_required");
            }
            if (form == SettingsForm.ROOM_ENABLED && enabled) validateRoom(guild, s.getPrivateRoom().getTriggerVoiceChannelId(), lang);
            return switch (form) {
                case AUTOPLAY -> s.withMusic(s.getMusic().withAutoplayEnabled(enabled));
                case ROOM_ENABLED -> s.withPrivateRoom(s.getPrivateRoom().withEnabled(enabled));
                case NOTIFICATIONS_ENABLED -> s.withNotifications(s.getNotifications().withEnabled(enabled));
                case JOIN_ENABLED -> s.withNotifications(s.getNotifications().withMemberJoinEnabled(enabled));
                case LEAVE_ENABLED -> s.withNotifications(s.getNotifications().withMemberLeaveEnabled(enabled));
                case VOICE_ENABLED -> s.withNotifications(s.getNotifications().withVoiceLogEnabled(enabled));
                case LOGS_ENABLED -> s.withMessageLogs(s.getMessageLogs().withEnabled(enabled));
                case WELCOME_ENABLED -> s.withWelcome(s.getWelcome().withEnabled(enabled));
                case ROLE_LOG_ENABLED -> s.withMessageLogs(s.getMessageLogs().withRoleLogEnabled(enabled));
                case MODERATION_LOG_ENABLED -> s.withMessageLogs(s.getMessageLogs().withModerationLogEnabled(enabled));
                case COMMAND_LOG_ENABLED -> s.withMessageLogs(s.getMessageLogs().withCommandUsageLogEnabled(enabled));
                case CHANNEL_LOG_ENABLED -> s.withMessageLogs(s.getMessageLogs().withChannelLifecycleLogEnabled(enabled));
                case TICKET_ENABLED -> s.withTicket(s.getTicket().withEnabled(enabled));
                default -> throw new IllegalArgumentException("Unexpected settings toggle: " + form);
            };
        });
        if (form == SettingsForm.AUTOPLAY && !enabled) owner.musicService().clearAutoplayNotice(id);
        return saved(lang);
    }

    CompletableFuture<String> choice(long guildId, SettingsForm form, String value, GuildSettings version, String lang) {
        switch (form) {
            case LANGUAGE -> {
                if (!owner.i18nService().getAvailableLanguages().containsKey(value)) throw reject(lang, "settings.panel.invalid");
                String normalized = owner.i18nService().normalizeLanguage(value);
                update(guildId, version, lang, s -> s.withLanguage(normalized));
                return CompletableFuture.completedFuture(view.translate(normalized, "settings.language_updated",
                        Map.of("language", view.language(normalized))));
            }
            case PANEL_MODE -> {
                MusicPanelMode mode = parse(MusicPanelMode.class, value, lang);
                update(guildId, version, lang, s -> s.withMusic(s.getMusic().withPanelMode(mode)));
            }
            case REPEAT_MODE -> {
                var mode = parse(BotConfig.Music.RepeatMode.class, value, lang);
                update(guildId, version, lang, s -> s.withMusic(s.getMusic().withDefaultRepeatMode(mode)));
            }
            default -> throw reject(lang, "settings.panel.invalid");
        }
        return saved(lang);
    }

    CompletableFuture<String> channel(Guild guild, SettingsForm form, long channelId, GuildSettings version, String lang) {
        long id = guild.getIdLong();
        if (form.editsFilter()) {
            if (!form.removesFilter()) validateTextChannel(guild, channelId, lang, true);
            return filter(id, form, channelId, lang);
        }
        if (form == SettingsForm.MUSIC_CHANNEL) return musicChannel(guild, channelId, version, lang);
        if (form == SettingsForm.ROOM_TRIGGER) {
            validateRoom(guild, channelId, lang);
            update(id, version, lang, s -> s.withPrivateRoom(s.getPrivateRoom().withTriggerVoiceChannelId(channelId).withEnabled(true)));
            return CompletableFuture.completedFuture(view.text(lang, "settings.private_room_auto_enabled_notice"));
        }
        validateTextChannel(guild, channelId, lang, false);
        if (form == SettingsForm.NUMBER_CHANNEL) {
            owner.moderationService().setNumberChainChannelId(id, channelId);
            return saved(lang);
        }
        if (form == SettingsForm.WORD_CHANNEL) {
            return wordStatus(id).thenCompose(word -> {
                if (word == null) throw reject(lang, "settings.panel.unavailable");
                return owner.wordChainOps().setChannel(id, channelId).thenCompose(ignored -> saved(lang));
            });
        }
        update(id, version, lang, s -> switch (form) {
            case MEMBER_CHANNEL -> s.withNotifications(s.getNotifications()
                    .withMemberChannelId(channelId).withMemberJoinChannelId(null).withMemberLeaveChannelId(null));
            case JOIN_CHANNEL -> s.withNotifications(s.getNotifications().withMemberChannelId(null).withMemberJoinChannelId(channelId));
            case LEAVE_CHANNEL -> s.withNotifications(s.getNotifications().withMemberChannelId(null).withMemberLeaveChannelId(channelId));
            case VOICE_CHANNEL -> s.withNotifications(s.getNotifications().withVoiceChannelId(channelId));
            case DEFAULT_LOG -> s.withMessageLogs(s.getMessageLogs().withChannelId(channelId));
            case MESSAGE_LOG -> s.withMessageLogs(s.getMessageLogs().withMessageLogChannelId(channelId));
            case ROLE_LOG -> s.withMessageLogs(s.getMessageLogs().withRoleLogChannelId(channelId));
            case MODERATION_LOG -> s.withMessageLogs(s.getMessageLogs().withModerationLogChannelId(channelId));
            case COMMAND_LOG -> s.withMessageLogs(s.getMessageLogs().withCommandUsageChannelId(channelId));
            case CHANNEL_LOG -> s.withMessageLogs(s.getMessageLogs().withChannelLifecycleChannelId(channelId));
            default -> throw reject(lang, "settings.panel.invalid");
        });
        return saved(lang);
    }

    private CompletableFuture<String> musicChannel(Guild guild, long channelId, GuildSettings version, String lang) {
        var check = MusicPanelTargetResolver.resolve(guild, channelId, null);
        if (!check.available()) {
            throw new Rejected(new MusicTextResolver(owner::i18nService).panelStatus(lang, new MusicPanelModeResolver.Selection(
                    MusicPanelMode.MODERN, MusicPanelMode.LEGACY, channelId, null, check.reason(), check.missingPermissions())));
        }
        long id = guild.getIdLong();
        var updated = update(id, version, lang, s -> s.withMusic(s.getMusic().withCommandChannelId(channelId)));
        if (updated.getMusic().getPanelMode() != MusicPanelMode.MODERN) return saved(lang);
        return owner.musicPanelController().synchronizeSettings(guild, channelId).orTimeout(12, TimeUnit.SECONDS)
                .handle((ignored, failure) -> view.text(lang, "settings.panel.saved") + "\n" + (failure == null
                        ? owner.musicText(lang, "panel_ready", Map.of("channel", "<#" + channelId + ">"))
                        : owner.musicText(lang, "panel_update_failed", Map.of("error",
                                DeferredInteractionResponse.failureReason(failure, false)))));
    }

    CompletableFuture<String> filter(long guildId, SettingsForm form, long value, String lang) {
        update(guildId, null, lang, s -> {
            var logs = s.getMessageLogs();
            return s.withMessageLogs(switch (form) {
                case ADD_MEMBER, REMOVE_MEMBER -> logs.withIgnoredMemberIds(changeList(logs.getIgnoredMemberIds(), value, form, lang));
                case ADD_ROLE, REMOVE_ROLE -> logs.withIgnoredRoleIds(changeList(logs.getIgnoredRoleIds(), value, form, lang));
                case ADD_CHANNEL, REMOVE_CHANNEL -> logs.withIgnoredChannelIds(changeList(logs.getIgnoredChannelIds(), value, form, lang));
                default -> throw reject(lang, "settings.panel.invalid");
            });
        });
        return saved(lang);
    }

    private <T> List<T> changeList(List<T> current, T value, SettingsForm form, String lang) {
        var updated = new ArrayList<>(current);
        if (form.removesFilter()) {
            if (!updated.remove(value)) throw reject(lang, "settings.panel.filter_missing");
        } else if (!updated.contains(value)) {
            updated.add(value);
        }
        return updated;
    }

    CompletableFuture<String> text(Guild guild, SettingsForm form, String input, String rawColor, GuildSettings version, String lang) {
        long id = guild.getIdLong();
        if (form == SettingsForm.ROOM_LIMIT) {
            try {
                int limit = Integer.parseInt(input.strip());
                if (limit < 0 || limit > 99) throw reject(lang, "settings.panel.limit_invalid");
                update(id, version, lang, s -> s.withPrivateRoom(s.getPrivateRoom().withUserLimit(limit)));
            } catch (NumberFormatException invalid) {
                throw reject(lang, "settings.panel.limit_invalid");
            }
        } else if (form.editsFilter()) {
            String prefix = input.strip();
            if (prefix.isBlank() || prefix.length() > 50) throw reject(lang, "settings.panel.prefix_invalid");
            update(id, null, lang, s -> s.withMessageLogs(s.getMessageLogs().withIgnoredPrefixes(
                    changeList(s.getMessageLogs().getIgnoredPrefixes(), prefix, form, lang))));
        } else if (form.kind == SettingsForm.Kind.TEMPLATE) {
            if (input.isBlank() || input.length() > 1000) throw reject(lang, "settings.panel.template_invalid");
            Integer color = rawColor.isBlank() ? null : owner.parseHexColor(rawColor);
            if (!rawColor.isBlank() && (!isMemberTemplate(form) || color == null)) throw reject(lang, "settings.template_color_invalid");
            update(id, version, lang, s -> s.withNotifications(changeTemplate(form, s.getNotifications(), input, color)));
            return CompletableFuture.completedFuture(view.text(lang, "settings.panel.saved") + "\n**"
                    + view.text(lang, "settings.template_preview_title") + "**\n" + templatePreview(input, guild.getName()));
        } else {
            throw reject(lang, "settings.panel.invalid");
        }
        return saved(lang);
    }

    static boolean isMemberTemplate(SettingsForm form) {
        return form == SettingsForm.JOIN_TEMPLATE || form == SettingsForm.LEAVE_TEMPLATE;
    }

    static String templateValue(SettingsForm form, BotConfig.Notifications n) {
        return switch (form) {
            case JOIN_TEMPLATE -> n.getMemberJoinMessage();
            case LEAVE_TEMPLATE -> n.getMemberLeaveMessage();
            case VOICE_JOIN_TEMPLATE -> n.getVoiceJoinMessage();
            case VOICE_LEAVE_TEMPLATE -> n.getVoiceLeaveMessage();
            case VOICE_MOVE_TEMPLATE -> n.getVoiceMoveMessage();
            default -> throw new IllegalArgumentException("Unexpected notification template: " + form);
        };
    }

    private BotConfig.Notifications changeTemplate(SettingsForm form, BotConfig.Notifications n, String template, Integer color) {
        return switch (form) {
            case JOIN_TEMPLATE -> (color == null ? n : n.withMemberJoinColor(color)).withMemberJoinMessage(template);
            case LEAVE_TEMPLATE -> (color == null ? n : n.withMemberLeaveColor(color)).withMemberLeaveMessage(template);
            case VOICE_JOIN_TEMPLATE -> n.withVoiceJoinMessage(template);
            case VOICE_LEAVE_TEMPLATE -> n.withVoiceLeaveMessage(template);
            case VOICE_MOVE_TEMPLATE -> n.withVoiceMoveMessage(template);
            default -> throw new IllegalArgumentException("Unexpected notification template: " + form);
        };
    }

    CompletableFuture<String> confirm(long id, SettingsForm form, String target, GuildSettings version, String lang) {
        if (form == SettingsForm.WORD_RESET) {
            if (owner.wordChainOps() == null) throw reject(lang, "settings.panel.unavailable");
            return owner.wordChainOps().reset(id).thenCompose(ignored -> saved(lang));
        }
        if (form == SettingsForm.NUMBER_RESET) {
            owner.moderationService().resetNumberChain(id);
        } else if (form == SettingsForm.RESET_TEMPLATES) {
            var defaults = owner.runtimeConfigSnapshot().getDefaultNotifications();
            update(id, version, lang, s -> s.withNotifications(s.getNotifications()
                    .withMemberJoinMessage(defaults.getMemberJoinMessage()).withMemberJoinColor(defaults.getMemberJoinColor())
                    .withMemberLeaveMessage(defaults.getMemberLeaveMessage()).withMemberLeaveColor(defaults.getMemberLeaveColor())
                    .withVoiceJoinMessage(defaults.getVoiceJoinMessage()).withVoiceLeaveMessage(defaults.getVoiceLeaveMessage())
                    .withVoiceMoveMessage(defaults.getVoiceMoveMessage())));
        } else if (form == SettingsForm.RESET) {
            reset(id, target, version, lang);
            return CompletableFuture.completedFuture(view.translate(owner.lang(id), "settings.reset_done",
                    Map.of("target", view.text(owner.lang(id), "settings.reset_target_" + target))));
        } else {
            throw reject(lang, "settings.panel.invalid");
        }
        return saved(lang);
    }

    private void reset(long id, String target, GuildSettings version, String lang) {
        var defaults = owner.runtimeConfigSnapshot();
        if (!"number-chain".equals(target)) {
            update(id, version, lang, s -> switch (target) {
                case "language" -> s.withLanguage(defaults.getDefaultLanguage());
                case "notifications" -> s.withNotifications(defaults.getDefaultNotifications())
                        .withQuestNotifications(QuestNotificationConfig.defaultValues());
                case "message-logs" -> s.withMessageLogs(defaults.getDefaultMessageLogs());
                case "music" -> s.withMusic(defaults.getDefaultMusic());
                case "private-room" -> s.withPrivateRoom(defaults.getDefaultPrivateRoom());
                case "ticket" -> s.withTicket(defaults.getDefaultTicket());
                case "all" -> new GuildSettings(defaults.getDefaultLanguage(), defaults.getDefaultNotifications(),
                        defaults.getDefaultWelcome(), defaults.getDefaultMessageLogs(), defaults.getDefaultMusic(),
                        defaults.getDefaultPrivateRoom(), defaults.getDefaultTicket(), QuestNotificationConfig.defaultValues());
                default -> throw reject(lang, "settings.panel.invalid");
            });
        }
        if ("number-chain".equals(target) || "all".equals(target)) {
            try {
                owner.moderationService().resetNumberChainSettings(id);
            } catch (ModerationService.NumberChainWriteException failed) {
                if ("all".equals(target)) throw reject(owner.lang(id), "settings.panel.partial_reset");
                throw failed;
            }
        }
    }

    CompletableFuture<WordChainStatusSnapshot> wordStatus(long guildId) {
        return owner.wordChainOps() == null ? CompletableFuture.completedFuture(null) : owner.wordChainOps().status(guildId);
    }

    private GuildSettings update(long id, GuildSettings version, String lang, UnaryOperator<GuildSettings> edit) {
        return owner.settingsService().updateSettings(id, current -> {
            if (version != null && current != version) throw reject(lang, "settings.panel.changed");
            return edit.apply(current);
        });
    }

    private void validateRoom(Guild guild, Long channelId, String lang) {
        var check = PrivateRoomPermissions.check(guild, channelId);
        if (!check.triggerAvailable()) throw reject(lang, "settings.panel.unavailable_channel");
        if (!check.allowed()) throw new Rejected(check.message(owner.i18nService(), lang));
    }

    private void validateTextChannel(Guild guild, long channelId, String lang, boolean filter) {
        GuildChannel channel = guild.getTextChannelById(channelId);
        if (channel == null) throw reject(lang, "settings.panel.unavailable_channel");
        if (filter) return;
        String missing = Stream.of(Permission.VIEW_CHANNEL, Permission.MESSAGE_SEND, Permission.MESSAGE_EMBED_LINKS)
                .filter(permission -> !guild.getSelfMember().hasPermission(channel, permission))
                .map(permission -> view.text(lang, "music.panel_permission_" + permission.name()))
                .collect(Collectors.joining(", "));
        if (!missing.isEmpty()) throw new Rejected(view.translate(lang, "general.missing_permissions", Map.of("permissions", missing)));
    }

    private boolean requiresLogChannel(SettingsForm form) {
        return switch (form) {
            case LOGS_ENABLED, ROLE_LOG_ENABLED, MODERATION_LOG_ENABLED, COMMAND_LOG_ENABLED, CHANNEL_LOG_ENABLED -> true;
            default -> false;
        };
    }

    private <T extends Enum<T>> T parse(Class<T> type, String value, String lang) {
        try {
            return Enum.valueOf(type, value);
        } catch (IllegalArgumentException invalid) {
            throw reject(lang, "settings.panel.invalid");
        }
    }

    private Rejected reject(String lang, String key) {
        return new Rejected(view.text(lang, key));
    }

    private CompletableFuture<String> saved(String lang) {
        return CompletableFuture.completedFuture(view.text(lang, "settings.panel.saved"));
    }

    private String templatePreview(String template, String guild) {
        return template.replace("{user}", "@NoRuleUser").replace("{username}", "NoRuleUser").replace("{guild}", guild)
                .replace("{id}", "123456789012345678").replace("{tag}", "NoRuleUser#0001").replace("{isBot}", "false")
                .replace("{createdAt}", "2024-01-01 12:00:00 UTC").replace("{accountAgeDays}", "999")
                .replace("{channel}", "#general").replace("{from}", "Lobby").replace("{to}", "Gaming");
    }
}
