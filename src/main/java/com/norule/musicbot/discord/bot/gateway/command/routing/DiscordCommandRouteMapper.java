package com.norule.musicbot.discord.bot.gateway.command.routing;

import com.norule.musicbot.discord.bot.gateway.command.CommandNames;
import com.norule.musicbot.discord.bot.gateway.command.CommandOptions;

import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;

public class DiscordCommandRouteMapper {
    private static final String ROUTE_LANGUAGE    = "language";
    private static final String ROUTE_RELOAD      = "reload";
    private static final String ROUTE_TEMPLATE    = "template";
    private static final String ROUTE_MODULE      = "module";
    private static final String ROUTE_LOG_SETTINGS = "log-settings";
    private static final String ROUTE_ACTION      = CommandOptions.ACTION;
    private static final String OPTION_RESET      = CommandOptions.RESET;

    public String canonicalSettingsSubcommand(String sub) {
        return switch (sub) {
            case "詳細資訊" -> "info";
            case "重載設定" -> ROUTE_RELOAD;
            case "恢復預設" -> OPTION_RESET;
            case "模板編輯" -> ROUTE_TEMPLATE;
            case "模組開關" -> ROUTE_MODULE;
            case "日誌頻道" -> "logs";
            case "日誌忽略" -> ROUTE_LOG_SETTINGS;
            case "音樂設定" -> CommandNames.CMD_MUSIC;
            case "語言設置" -> ROUTE_LANGUAGE;
            case "接龍遊戲" -> CommandNames.CMD_NUMBER_CHAIN;
            case "英文接龍" -> CommandNames.CMD_WORD_CHAIN;
            default -> sub;
        };
    }

    public String buildSlashRoute(SlashCommandInteractionEvent event) {
        String command = event.getName();
        String group   = event.getSubcommandGroup();
        String sub     = event.getSubcommandName();
        if ("settings".equals(command) && sub != null) {
            sub = canonicalSettingsSubcommand(sub);
        } else if ("settings".equals(command) && event.getOption(ROUTE_ACTION) != null) {
            sub = canonicalSettingsSubcommand(event.getOption(ROUTE_ACTION).getAsString());
        }
        if (("warnings".equals(command) || "anti-duplicate".equals(command) || CommandNames.CMD_TICKET.equals(command))
                && sub == null && event.getOption(ROUTE_ACTION) != null) {
            sub = event.getOption(ROUTE_ACTION).getAsString();
        }
        if (group != null && sub != null) {
            return command + " " + group + " " + sub;
        }
        if (sub != null) {
            return command + " " + sub;
        }
        return command;
    }

    public boolean isSlashMusicCommand(String name) {
        return "join".equals(name)
                || "play".equals(name)
                || "skip".equals(name)
                || "stop".equals(name)
                || CommandNames.CMD_LEAVE.equals(name)
                || CommandNames.CMD_REPEAT.equals(name)
                || CommandNames.CMD_VOLUME.equals(name)
                || CommandNames.CMD_HISTORY.equals(name)
                || CommandNames.CMD_MUSIC.equals(name)
                || CommandNames.CMD_PLAYLIST.equals(name)
                || "music-panel".equals(name);
    }

    public static boolean isDeferredMusicCommand(String name) {
        return CommandNames.CMD_PLAY.equals(name) || CommandNames.CMD_MUSIC_PANEL.equals(name);
    }

    public boolean isKnownSlashCommand(String name) {
        return isLevelingCommand(name)
                || "help".equals(name)
                || "ping".equals(name)
                || "welcome".equals(name)
                || CommandNames.CMD_VOLUME.equals(name)
                || CommandNames.CMD_HISTORY.equals(name)
                || CommandNames.CMD_MUSIC.equals(name)
                || CommandNames.CMD_PLAYLIST.equals(name)
                || "join".equals(name)
                || "play".equals(name)
                || "skip".equals(name)
                || "stop".equals(name)
                || CommandNames.CMD_LEAVE.equals(name)
                || "music-panel".equals(name)
                || CommandNames.CMD_REPEAT.equals(name)
                || "settings".equals(name)
                || "delete-messages".equals(name)
                || "private-room-settings".equals(name)
                || "warnings".equals(name)
                || "anti-duplicate".equals(name)
                || "honeypot-channel".equals(name)
                || CommandNames.CMD_NUMBER_CHAIN.equals(name)
                || CommandNames.CMD_WORD_CHAIN.equals(name)
                || CommandNames.CMD_TICKET.equals(name)
                || CommandNames.CMD_CLOSE.equals(name)
                || "user-info".equals(name)
                || "role-info".equals(name)
                || CommandNames.CMD_ROLE.equals(name)
                || "server-info".equals(name)
                || "url".equals(name)
                || "mcstatus".equals(name)
                || "stats".equals(name)
                || "top".equals(name)
                || CommandNames.CMD_REPORT.equals(name)
                || CommandNames.CMD_QUEST_NOTIFICATIONS.equals(name);
    }

    public boolean isLevelingCommand(String name) {
        return CommandNames.CMD_RANK.equals(name) || CommandNames.CMD_LEVEL_LEADERBOARD.equals(name)
                || CommandNames.CMD_LEVEL.equals(name) || CommandNames.CMD_XP.equals(name);
    }
}
