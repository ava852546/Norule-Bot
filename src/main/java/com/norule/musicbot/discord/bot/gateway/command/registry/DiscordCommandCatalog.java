package com.norule.musicbot.discord.bot.gateway.command.registry;

import com.norule.musicbot.discord.bot.gateway.command.CommandNames;
import com.norule.musicbot.discord.bot.gateway.command.CommandOptions;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.channel.ChannelType;
import net.dv8tion.jda.api.interactions.DiscordLocale;
import net.dv8tion.jda.api.interactions.InteractionContextType;
import net.dv8tion.jda.api.interactions.commands.DefaultMemberPermissions;
import net.dv8tion.jda.api.interactions.commands.OptionType;
import net.dv8tion.jda.api.interactions.commands.build.CommandData;
import net.dv8tion.jda.api.interactions.commands.build.Commands;
import net.dv8tion.jda.api.interactions.commands.build.OptionData;
import net.dv8tion.jda.api.interactions.commands.build.SlashCommandData;
import net.dv8tion.jda.api.interactions.commands.build.SubcommandData;
import net.dv8tion.jda.api.interactions.commands.build.SubcommandGroupData;

import java.util.List;
import java.util.Map;

public final class DiscordCommandCatalog {
    private static final String PLAYLIST_SCOPE_MINE = "mine";
    private static final String PLAYLIST_SCOPE_ALL = "all";

    public List<CommandData> buildCommands() {
        return List.of(
                slash(CommandNames.CMD_HELP,
                        "\u986f\u793a\u6a5f\u5668\u4eba\u8aaa\u660e",
                        "\u663e\u793a\u673a\u5668\u4eba\u5e2e\u52a9",
                        "Show bot help")
                        .setDefaultPermissions(DefaultMemberPermissions.ENABLED),
                slash(CommandNames.CMD_PING,
                        "\u6aa2\u67e5 Bot \u5ef6\u9072",
                        "\u68c0\u67e5 Bot \u5ef6\u8fdf",
                        "Check bot latency")
                        .setDefaultPermissions(DefaultMemberPermissions.ENABLED),
                slash(CommandNames.CMD_SHORT_URL,
                        "\u5efa\u7acb\u77ed\u7db2\u5740",
                        "\u521b\u5efa\u77ed\u7f51\u5740",
                        "Create a short URL")
                        .setDefaultPermissions(DefaultMemberPermissions.ENABLED)
                        .addOptions(
                                option(OptionType.STRING, "url", true,
                                        "\u76ee\u6a19 URL\uff08http \u6216 https\uff09",
                                        "\u76ee\u6807 URL\uff08http \u6216 https\uff09",
                                        "Target URL (HTTP or HTTPS)"),
                                option(OptionType.STRING, "slug", false,
                                        "\u81ea\u8a02\u77ed\u78bc\uff08\u9078\u586b\uff09\uff0c\u4f8b\u5982 discord",
                                        "\u81ea\u5b9a\u4e49\u77ed\u7801\uff08\u9009\u586b\uff09\uff0c\u4f8b\u5982 discord",
                                        "Custom short code (optional), e.g. discord")
                        ),
                buildMinecraftStatusCommand(),
                slash(CommandNames.CMD_WELCOME,
                        "\u8a2d\u5b9a\u6b61\u8fce\u8a0a\u606f",
                        "\u8bbe\u7f6e\u6b22\u8fce\u6d88\u606f",
                        "Configure welcome messages")
                        .addOptions(
                                option(OptionType.STRING, CommandOptions.ACTION, false,
                                        "\u6b61\u8fce\u8a0a\u606f\u64cd\u4f5c",
                                        "\u6b22\u8fce\u6d88\u606f\u64cd\u4f5c",
                                        "Welcome message action")
                                        .addChoice("enable", "enable")
                                        .addChoice("status", "status"),
                                option(OptionType.CHANNEL, CommandOptions.CHANNEL, false,
                                        "\u6b61\u8fce\u8a0a\u606f\u983b\u9053",
                                        "\u6b22\u8fce\u6d88\u606f\u9891\u9053",
                                        "Welcome message channel")
                                        .setChannelTypes(ChannelType.TEXT)
                        )
                        .setDefaultPermissions(DefaultMemberPermissions.enabledFor(Permission.MANAGE_SERVER)),
                slash(CommandNames.CMD_JOIN,
                        "\u8b93bot\u52a0\u5165\u4f60\u7684\u8a9e\u97f3\u983b\u9053",
                        "\u8ba9 Bot \u52a0\u5165\u4f60\u7684\u8bed\u97f3\u9891\u9053",
                        "Have the bot join your voice channel")
                        .setDefaultPermissions(DefaultMemberPermissions.ENABLED),
                slash(CommandNames.CMD_PLAY,
                        "\u64ad\u653e\u97f3\u6a02",
                        "\u64ad\u653e\u97f3\u4e50",
                        "Play music")
                        .setDefaultPermissions(DefaultMemberPermissions.ENABLED)
                        .addOptions(option(OptionType.STRING, "query", true,
                                "\u7db2\u5740\u6216\u95dc\u9375\u5b57",
                                "\u7f51\u5740\u6216\u5173\u952e\u8bcd",
                                "URL or keywords")),
                slash(CommandNames.CMD_SKIP,
                        "\u8df3\u904e\u76ee\u524d\u6b4c\u66f2",
                        "\u8df3\u8fc7\u5f53\u524d\u6b4c\u66f2",
                        "Skip the current track")
                        .setDefaultPermissions(DefaultMemberPermissions.ENABLED),
                slash(CommandNames.CMD_STOP,
                        "\u505c\u6b62\u64ad\u653e\u4e26\u6e05\u7a7a\u4f47\u5217",
                        "\u505c\u6b62\u64ad\u653e\u5e76\u6e05\u7a7a\u961f\u5217",
                        "Stop playback and clear the queue")
                        .setDefaultPermissions(DefaultMemberPermissions.ENABLED),
                slash(CommandNames.CMD_LEAVE,
                        "\u8b93 Bot \u96e2\u958b\u8a9e\u97f3\u983b\u9053",
                        "\u8ba9 Bot \u79bb\u5f00\u8bed\u97f3\u9891\u9053",
                        "Have the bot leave the voice channel")
                        .setDefaultPermissions(DefaultMemberPermissions.ENABLED),
                slash(CommandNames.CMD_MUSIC_PANEL,
                        "\u5efa\u7acb\u97f3\u6a02\u63a7\u5236\u9762\u677f",
                        "\u521b\u5efa\u97f3\u4e50\u63a7\u5236\u9762\u677f",
                        "Create a music control panel")
                        .setDefaultPermissions(DefaultMemberPermissions.ENABLED),
                slash(CommandNames.CMD_ROOM_SETTINGS,
                        "\u7ba1\u7406\u4f60\u7684\u79c1\u4eba\u8a9e\u97f3\u5305\u5ec2",
                        "\u7ba1\u7406\u4f60\u7684\u79c1\u4eba\u8bed\u97f3\u5305\u53a2",
                        "Manage your private voice room")
                        .setDefaultPermissions(DefaultMemberPermissions.ENABLED),
                slash(CommandNames.CMD_REPEAT,
                        "\u8a2d\u5b9a\u5faa\u74b0\u6a21\u5f0f",
                        "\u8bbe\u7f6e\u5faa\u73af\u6a21\u5f0f",
                        "Set repeat mode")
                        .setDefaultPermissions(DefaultMemberPermissions.ENABLED)
                        .addOptions(option(OptionType.STRING, "mode", true,
                                "off\uff08\u95dc\uff09\uff0fsingle\uff08\u55ae\u66f2\uff09\uff0fall\uff08\u4f47\u5217\uff09",
                                "off\uff08\u5173\uff09\uff0fsingle\uff08\u5355\u66f2\uff09\uff0fall\uff08\u961f\u5217\uff09",
                                "Choose off, single, or all")
                                .addChoice("off", "OFF")
                                .addChoice("single", "SINGLE")
                                .addChoice("all", "ALL")),
                slash(CommandNames.CMD_VOLUME,
                        "\u8a2d\u5b9a\u64ad\u653e\u97f3\u91cf",
                        "\u8bbe\u7f6e\u64ad\u653e\u97f3\u91cf",
                        "Set playback volume")
                        .setDefaultPermissions(DefaultMemberPermissions.ENABLED)
                        .addOptions(option(OptionType.INTEGER, CommandOptions.VALUE, true,
                                "\u97f3\u91cf\uff081\u2013100\uff09",
                                "\u97f3\u91cf\uff081\u2013100\uff09",
                                "Volume (1 to 100)")
                                .setRequiredRange(1, 100)),
                slash(CommandNames.CMD_HISTORY,
                        "\u986f\u793a\u6700\u8fd1\u64ad\u653e\u7684\u6b4c\u66f2",
                        "\u663e\u793a\u6700\u8fd1\u64ad\u653e\u7684\u6b4c\u66f2",
                        "Show recently played tracks")
                        .setDefaultPermissions(DefaultMemberPermissions.ENABLED),
                slash(CommandNames.CMD_MUSIC,
                        "\u97f3\u6a02\u5de5\u5177\u6307\u4ee4",
                        "\u97f3\u4e50\u5de5\u5177\u547d\u4ee4",
                        "Music utility commands")
                        .setDefaultPermissions(DefaultMemberPermissions.ENABLED)
                        .addSubcommands(subcommand("stats",
                                "\u986f\u793a\u97f3\u6a02\u7d71\u8a08",
                                "\u663e\u793a\u97f3\u4e50\u7edf\u8ba1",
                                "Show music statistics")),
                buildPlaylistCommand(),
                slash(CommandNames.CMD_SETTINGS,
                        "\u8abf\u6574\u4f3a\u670d\u5668\u8a2d\u5b9a",
                        "\u8c03\u6574\u670d\u52a1\u5668\u8bbe\u7f6e",
                        "Manage server settings")
                        .setDefaultPermissions(DefaultMemberPermissions.enabledFor(Permission.MANAGE_SERVER)),
                buildDeleteCommand(),
                buildWarningsCommand(),
                buildAntiDuplicateCommand(),
                slash(CommandNames.CMD_HONEYPOT,
                        "\u5efa\u7acb\u5bc6\u7f50\u6587\u5b57\u983b\u9053",
                        "\u521b\u5efa\u871c\u7f50\u6587\u5b57\u9891\u9053",
                        "Create a honeypot text channel")
                        .setDefaultPermissions(DefaultMemberPermissions.enabledFor(Permission.MANAGE_SERVER)),
                slash(CommandNames.CMD_NUMBER_CHAIN,
                        "\u67e5\u770b\u6578\u5b57\u63a5\u9f8d\u72c0\u614b",
                        "\u67e5\u770b\u6570\u5b57\u63a5\u9f99\u72b6\u6001",
                        "Check the number chain status")
                        .setDefaultPermissions(DefaultMemberPermissions.ENABLED),
                slash(CommandNames.CMD_WORD_CHAIN,
                        "\u67e5\u770b\u82f1\u6587\u55ae\u5b57\u63a5\u9f8d\u72c0\u614b",
                        "\u67e5\u770b\u82f1\u6587\u5355\u8bcd\u63a5\u9f99\u72b6\u6001",
                        "Check the English word chain status")
                        .setDefaultPermissions(DefaultMemberPermissions.ENABLED),
                buildTicketCommand(),
                buildSelfRoleCommand(),
                slash(CommandNames.CMD_RANK, "\u67e5\u770b\u6210\u54e1\u7b49\u7d1a", "\u67e5\u770b\u6210\u5458\u7b49\u7ea7", "Show a member's rank")
                        .addOptions(levelUser(false)),
                slash(CommandNames.CMD_LEVEL_LEADERBOARD, "\u67e5\u770b XP \u6392\u884c\u699c", "\u67e5\u770b XP \u6392\u884c\u699c", "Show the XP leaderboard")
                        .addOptions(option(OptionType.STRING, CommandOptions.TYPE, false, "XP \u985e\u578b", "XP \u7c7b\u578b", "XP type")
                                        .addChoice("Total", "TOTAL").addChoice("Text", "TEXT").addChoice("Voice", "VOICE"),
                                option(OptionType.STRING, CommandOptions.PERIOD, false, "\u671f\u9593", "\u671f\u95f4", "Period")
                                        .addChoice("All time", "ALL").addChoice("Today", "DAY").addChoice("This week", "WEEK").addChoice("This month", "MONTH"),
                                levelUser(false)),
                buildLevelCommand(),
                buildXpCommand(),
                slash(CommandNames.CMD_CLOSE,
                        "\u95dc\u9589\u76ee\u524d\u983b\u9053\u7684\u5ba2\u670d\u55ae",
                        "\u5173\u95ed\u5f53\u524d\u9891\u9053\u7684\u5de5\u5355",
                        "Close the ticket in this channel")
                        .setContexts(InteractionContextType.GUILD)
                        .setDefaultPermissions(DefaultMemberPermissions.ENABLED),
                slash(CommandNames.CMD_USER_INFO,
                        "\u67e5\u8a62\u4f7f\u7528\u8005\u8cc7\u8a0a",
                        "\u67e5\u8be2\u7528\u6237\u4fe1\u606f",
                        "Show user information")
                        .setDefaultPermissions(DefaultMemberPermissions.ENABLED)
                        .addOptions(option(OptionType.USER, CommandOptions.USER, false,
                                "\u8981\u67e5\u8a62\u7684\u4f7f\u7528\u8005",
                                "\u8981\u67e5\u8be2\u7684\u7528\u6237",
                                "User to look up")),
                slash(CommandNames.CMD_ROLE_INFO,
                        "\u67e5\u8a62\u8eab\u5206\u7d44\u8cc7\u8a0a",
                        "\u67e5\u8be2\u8eab\u4efd\u7ec4\u4fe1\u606f",
                        "Show role information")
                        .setDefaultPermissions(DefaultMemberPermissions.ENABLED)
                        .addOptions(option(OptionType.ROLE, "role", true,
                                "\u8981\u67e5\u8a62\u7684\u8eab\u5206\u7d44",
                                "\u8981\u67e5\u8be2\u7684\u8eab\u4efd\u7ec4",
                                "Role to look up")),
                slash(CommandNames.CMD_SERVER_INFO,
                        "\u67e5\u8a62\u4f3a\u670d\u5668\u8cc7\u8a0a",
                        "\u67e5\u8be2\u670d\u52a1\u5668\u4fe1\u606f",
                        "Show server information")
                        .setDefaultPermissions(DefaultMemberPermissions.ENABLED),
                slash(CommandNames.CMD_STATS,
                        "\u986f\u793a\u4f7f\u7528\u8005\u7684\u8a0a\u606f\u8207\u8a9e\u97f3\u7d71\u8a08",
                        "\u663e\u793a\u7528\u6237\u7684\u6d88\u606f\u548c\u8bed\u97f3\u7edf\u8ba1",
                        "Show message and voice statistics for a user")
                        .addOptions(option(OptionType.USER, CommandOptions.USER, false,
                                "\u76ee\u6a19\u4f7f\u7528\u8005",
                                "\u76ee\u6807\u7528\u6237",
                                "Target user"))
                        .setDefaultPermissions(DefaultMemberPermissions.ENABLED),
                slash(CommandNames.CMD_LEADERBOARD,
                        "\u958b\u555f\u6392\u884c\u699c\u9078\u55ae",
                        "\u6253\u5f00\u6392\u884c\u699c\u83dc\u5355",
                        "Open the leaderboard menu")
                        .setDefaultPermissions(DefaultMemberPermissions.ENABLED),
                buildReportCommand()
        );
    }

    private SlashCommandData buildLevelCommand() {
        return slash(CommandNames.CMD_LEVEL, "\u7b49\u7d1a\u7cfb\u7d71", "\u7b49\u7ea7\u7cfb\u7edf", "Leveling rules and settings")
                .addSubcommands(
                        subcommand(CommandNames.LEVEL_INFO, "\u67e5\u770b XP \u53d6\u5f97\u65b9\u5f0f\u3001\u5347\u7d1a\u9580\u6abb\u8207\u734e\u52f5", "\u67e5\u770b XP \u83b7\u5f97\u65b9\u5f0f\u3001\u5347\u7ea7\u95e8\u69db\u4e0e\u5956\u52b1", "Show how to earn XP, level thresholds, and rewards"),
                        subcommand(CommandNames.LEVEL_REWARDS, "\u67e5\u770b\u7b49\u7d1a\u734e\u52f5", "\u67e5\u770b\u7b49\u7ea7\u5956\u52b1", "Show role rewards"),
                        subcommand(CommandNames.LEVEL_ENABLE, "\u555f\u7528\u7b49\u7d1a\u7cfb\u7d71", "\u542f\u7528\u7b49\u7ea7\u7cfb\u7edf", "Enable leveling"),
                        subcommand(CommandNames.LEVEL_DISABLE, "\u505c\u7528\u7b49\u7d1a\u7cfb\u7d71", "\u505c\u7528\u7b49\u7ea7\u7cfb\u7edf", "Disable leveling"),
                        subcommand(CommandNames.LEVEL_SETTINGS, "\u958b\u555f\u4f3a\u670d\u5668\u7ba1\u7406\u54e1\u7684\u4e92\u52d5\u5f0f\u7b49\u7d1a\u8a2d\u5b9a", "\u6253\u5f00\u670d\u52a1\u5668\u7ba1\u7406\u5458\u7684\u4ea4\u4e92\u5f0f\u7b49\u7ea7\u8bbe\u7f6e", "Open the interactive leveling settings for server managers"),
                        subcommand(CommandNames.LEVEL_REWARD_ADD, "\u65b0\u589e\u734e\u52f5\u8eab\u5206\u7d44", "\u6dfb\u52a0\u5956\u52b1\u8eab\u4efd\u7ec4", "Add a role reward").addOptions(levelRewardOptions()),
                        subcommand(CommandNames.LEVEL_REWARD_REMOVE, "\u79fb\u9664\u734e\u52f5\u8eab\u5206\u7d44", "\u79fb\u9664\u5956\u52b1\u8eab\u4efd\u7ec4", "Remove a role reward").addOptions(levelRewardOptions()),
                        subcommand(CommandNames.LEVEL_SYNC_ROLES, "\u540c\u6b65\u734e\u52f5\u8eab\u5206\u7d44", "\u540c\u6b65\u5956\u52b1\u8eab\u4efd\u7ec4", "Sync member rewards").addOptions(levelUser(true)),
                        subcommand(CommandNames.LEVEL_EXPORT, "\u532f\u51fa XP \u8cc7\u6599", "\u5bfc\u51fa XP \u6570\u636e", "Export XP data"));
    }

    private SlashCommandData buildXpCommand() {
        return slash(CommandNames.CMD_XP, "\u7ba1\u7406\u6210\u54e1 XP", "\u7ba1\u7406\u6210\u5458 XP", "Manage member XP")
                .setDefaultPermissions(DefaultMemberPermissions.enabledFor(Permission.MANAGE_SERVER))
                .addSubcommands(
                        subcommand("add", "\u65b0\u589e XP", "\u589e\u52a0 XP", "Add XP").addOptions(levelUser(true), xpAmount()),
                        subcommand("remove", "\u6263\u9664 XP", "\u6263\u9664 XP", "Remove XP").addOptions(levelUser(true), xpAmount()),
                        subcommand("set", "\u8a2d\u5b9a XP", "\u8bbe\u7f6e XP", "Set XP").addOptions(levelUser(true), xpAmount()),
                        subcommand(CommandOptions.RESET, "\u91cd\u8a2d\u6210\u54e1 XP", "\u91cd\u7f6e\u6210\u5458 XP", "Reset member XP").addOptions(levelUser(true)),
                        subcommand(CommandNames.XP_RESET_ALL, "\u91cd\u8a2d\u4f3a\u670d\u5668 XP", "\u91cd\u7f6e\u670d\u52a1\u5668 XP", "Reset all server XP after confirmation"));
    }

    private static OptionData levelUser(boolean required) {
        return option(OptionType.USER, CommandOptions.USER, required, "\u6210\u54e1", "\u6210\u5458", "Server member");
    }

    private static OptionData xpAmount() {
        return option(OptionType.INTEGER, CommandOptions.AMOUNT, true, "XP \u6578\u91cf", "XP \u6570\u91cf", "XP amount")
                .setRequiredRange(0, com.norule.musicbot.domain.leveling.LevelRepository.MAX_XP);
    }

    private static List<OptionData> levelRewardOptions() {
        return List.of(option(OptionType.INTEGER, CommandOptions.LEVEL, true, "\u7b49\u7d1a", "\u7b49\u7ea7", "Required level").setRequiredRange(1, 1_000),
                option(OptionType.ROLE, CommandOptions.ROLE, true, "\u8eab\u5206\u7d44", "\u8eab\u4efd\u7ec4", "Reward role"));
    }

    private SlashCommandData buildReportCommand() {
        OptionData typeOption = option(OptionType.STRING, CommandOptions.TYPE, true,
                "\u56de\u5831\u985e\u578b",
                "\u53cd\u9988\u7c7b\u578b",
                "Report type")
                .addChoice("bug", "bug")
                .addChoice("feedback", "feedback");
        return slash(CommandNames.CMD_REPORT,
                "\u56de\u5831\u554f\u984c\u6216\u63d0\u4f9b\u5efa\u8b70\u7d66\u958b\u767c\u8005",
                "\u5411\u5f00\u53d1\u8005\u62a5\u544a\u95ee\u9898\u6216\u63d0\u4f9b\u5efa\u8bae",
                "Report a bug or send feedback to the developers")
                .setDefaultPermissions(DefaultMemberPermissions.ENABLED)
                .addOptions(typeOption);
    }

    private SlashCommandData buildSelfRoleCommand() {
        return slash(CommandNames.CMD_ROLE, "\u81ea\u52a9\u8eab\u5206\u7d44", "\u81ea\u52a9\u8eab\u4efd\u7ec4", "Self-assignable roles")
                .setContexts(InteractionContextType.GUILD)
                .setDefaultPermissions(DefaultMemberPermissions.ENABLED)
                .addSubcommandGroups(
                        new SubcommandGroupData(CommandNames.ROLE_PANEL, "\u7ba1\u7406\u8eab\u5206\u7d44\u9762\u677f")
                        .setDescriptionLocalizations(descriptionLocalizations("\u7ba1\u7406\u8eab\u4efd\u7ec4\u9762\u677f", "Manage role panels"))
                        .addSubcommands(subcommand(CommandNames.ROLE_CREATE, "\u5efa\u7acb\u9762\u677f", "\u521b\u5efa\u9762\u677f", "Create a role panel")
                                .addOptions(option(OptionType.STRING, CommandOptions.PANEL, true, "\u9762\u677f ID", "\u9762\u677f ID", "Panel ID").setMaxLength(32),
                                        option(OptionType.STRING, CommandOptions.NAME, true, "\u9762\u677f\u540d\u7a31", "\u9762\u677f\u540d\u79f0", "Panel name").setMaxLength(80),
                                        option(OptionType.STRING, CommandOptions.LAYOUT, false, "\u5143\u4ef6\u5916\u89c0", "\u7ec4\u4ef6\u5916\u89c2", "Component layout").addChoice("BUTTONS", "BUTTONS").addChoice("SELECT", "SELECT"),
                                        option(OptionType.STRING, CommandOptions.MODE, false, "\u9818\u53d6\u6a21\u5f0f", "\u9886\u53d6\u6a21\u5f0f", "Assignment mode").addChoice("TOGGLE", "TOGGLE").addChoice("SINGLE", "SINGLE").addChoice("MULTIPLE", "MULTIPLE").addChoice("ADD_ONLY", "ADD_ONLY").addChoice("REMOVE_ONLY", "REMOVE_ONLY")),
                                subcommand(CommandNames.ROLE_EDIT, "\u7de8\u8f2f\u9762\u677f", "\u7f16\u8f91\u9762\u677f", "Edit a role panel")
                                .addOptions(option(OptionType.STRING, CommandOptions.PANEL, true, "\u9762\u677f ID", "\u9762\u677f ID", "Panel ID").setMaxLength(32),
                                        option(OptionType.STRING, CommandOptions.NAME, false, "\u9762\u677f\u540d\u7a31", "\u9762\u677f\u540d\u79f0", "Panel name").setMaxLength(80),
                                        option(OptionType.STRING, CommandOptions.LAYOUT, false, "\u5143\u4ef6\u5916\u89c0", "\u7ec4\u4ef6\u5916\u89c2", "Component layout").addChoice("BUTTONS", "BUTTONS").addChoice("SELECT", "SELECT"),
                                        option(OptionType.STRING, CommandOptions.MODE, false, "\u9818\u53d6\u6a21\u5f0f", "\u9886\u53d6\u6a21\u5f0f", "Assignment mode").addChoice("TOGGLE", "TOGGLE").addChoice("SINGLE", "SINGLE").addChoice("MULTIPLE", "MULTIPLE").addChoice("ADD_ONLY", "ADD_ONLY").addChoice("REMOVE_ONLY", "REMOVE_ONLY"),
                                        option(OptionType.INTEGER, CommandOptions.MIN, false, "\u6700\u4f4e\u6301\u6709\u6578", "\u6700\u4f4e\u6301\u6709\u6570", "Minimum roles held").setRequiredRange(0, 25),
                                        option(OptionType.INTEGER, CommandOptions.MAX, false, "\u6700\u9ad8\u6301\u6709\u6578", "\u6700\u9ad8\u6301\u6709\u6570", "Maximum roles held").setRequiredRange(1, 25),
                                        option(OptionType.CHANNEL, CommandOptions.CHANNEL, false, "\u767c\u5e03\u983b\u9053", "\u53d1\u5e03\u9891\u9053", "Publication channel").setChannelTypes(ChannelType.TEXT, ChannelType.NEWS),
                                        option(OptionType.STRING, CommandOptions.TITLE, false, "\u9762\u677f\u6a19\u984c", "\u9762\u677f\u6807\u9898", "Panel title").setMaxLength(256),
                                        option(OptionType.STRING, CommandOptions.DESCRIPTION, false, "\u9762\u677f\u63cf\u8ff0", "\u9762\u677f\u63cf\u8ff0", "Panel description").setMaxLength(4000),
                                        option(OptionType.STRING, CommandOptions.COLOR, false, "\u5341\u516d\u9032\u4f4d\u984f\u8272", "\u5341\u516d\u8fdb\u5236\u989c\u8272", "Hex color").setMaxLength(7),
                                        option(OptionType.STRING, CommandOptions.IMAGE, false, "\u5716\u7247 HTTPS \u7db2\u5740", "\u56fe\u7247 HTTPS \u7f51\u5740", "HTTPS image URL").setMaxLength(1024),
                                        option(OptionType.STRING, CommandOptions.THUMBNAIL, false, "\u7e2e\u5716 HTTPS \u7db2\u5740", "\u7f29\u7565\u56fe HTTPS \u7f51\u5740", "HTTPS thumbnail URL").setMaxLength(1024),
                                        option(OptionType.STRING, CommandOptions.FOOTER, false, "\u9762\u677f\u9801\u5c3e", "\u9762\u677f\u9875\u5c3e", "Panel footer").setMaxLength(1000),
                                        option(OptionType.STRING, CommandOptions.PLACEHOLDER, false, "\u9078\u55ae\u63d0\u793a\u6587\u5b57", "\u83dc\u5355\u63d0\u793a\u6587\u5b57", "Menu placeholder").setMaxLength(150)),
                                subcommand(CommandNames.ROLE_DELETE, "\u522a\u9664\u9762\u677f", "\u5220\u9664\u9762\u677f", "Delete a role panel")
                                .addOptions(option(OptionType.STRING, CommandOptions.PANEL, true, "\u9762\u677f ID", "\u9762\u677f ID", "Panel ID").setMaxLength(32)),
                                subcommand(CommandNames.ROLE_LIST, "\u5217\u51fa\u9762\u677f", "\u5217\u51fa\u9762\u677f", "List role panels"),
                                subcommand(CommandNames.ROLE_PUBLISH, "\u767c\u5e03\u9762\u677f", "\u53d1\u5e03\u9762\u677f", "Publish a role panel")
                                .addOptions(option(OptionType.STRING, CommandOptions.PANEL, true, "\u9762\u677f ID", "\u9762\u677f ID", "Panel ID").setMaxLength(32),
                                        option(OptionType.CHANNEL, CommandOptions.CHANNEL, false, "\u767c\u5e03\u983b\u9053", "\u53d1\u5e03\u9891\u9053", "Publication channel").setChannelTypes(ChannelType.TEXT, ChannelType.NEWS)),
                                subcommand(CommandNames.ROLE_REFRESH, "\u66f4\u65b0\u9762\u677f\u8a0a\u606f", "\u66f4\u65b0\u9762\u677f\u6d88\u606f", "Refresh the panel message")
                                .addOptions(option(OptionType.STRING, CommandOptions.PANEL, true, "\u9762\u677f ID", "\u9762\u677f ID", "Panel ID").setMaxLength(32)),
                                subcommand(CommandNames.ROLE_ENABLE, "\u555f\u7528\u9762\u677f", "\u542f\u7528\u9762\u677f", "Enable a role panel")
                                .addOptions(option(OptionType.STRING, CommandOptions.PANEL, true, "\u9762\u677f ID", "\u9762\u677f ID", "Panel ID").setMaxLength(32)),
                                subcommand(CommandNames.ROLE_DISABLE, "\u505c\u7528\u9762\u677f", "\u505c\u7528\u9762\u677f", "Disable a role panel")
                                .addOptions(option(OptionType.STRING, CommandOptions.PANEL, true, "\u9762\u677f ID", "\u9762\u677f ID", "Panel ID").setMaxLength(32)),
                                subcommand(CommandNames.ROLE_CLONE, "\u8907\u88fd\u9762\u677f", "\u590d\u5236\u9762\u677f", "Clone a role panel")
                                .addOptions(option(OptionType.STRING, CommandOptions.PANEL, true, "\u9762\u677f ID", "\u9762\u677f ID", "Panel ID").setMaxLength(32),
                                        option(OptionType.STRING, CommandOptions.NEW_ID, true, "\u65b0\u9762\u677f ID", "\u65b0\u9762\u677f ID", "New panel ID").setMaxLength(32),
                                        option(OptionType.STRING, CommandOptions.NAME, true, "\u9762\u677f\u540d\u7a31", "\u9762\u677f\u540d\u79f0", "Panel name").setMaxLength(80))),
                        new SubcommandGroupData(CommandNames.ROLE_ITEM, "\u7ba1\u7406\u9762\u677f\u9078\u9805")
                        .setDescriptionLocalizations(descriptionLocalizations("\u7ba1\u7406\u9762\u677f\u9009\u9879", "Manage panel options"))
                        .addSubcommands(subcommand(CommandNames.ROLE_ADD, "\u65b0\u589e\u8eab\u5206\u7d44\u9078\u9805", "\u6dfb\u52a0\u8eab\u4efd\u7ec4\u9009\u9879", "Add a role option")
                                .addOptions(option(OptionType.STRING, CommandOptions.PANEL, true, "\u9762\u677f ID", "\u9762\u677f ID", "Panel ID").setMaxLength(32),
                                        option(OptionType.ROLE, CommandOptions.ROLE, true, "\u76ee\u6a19\u8eab\u5206\u7d44", "\u76ee\u6807\u8eab\u4efd\u7ec4", "Target role"),
                                        option(OptionType.STRING, CommandOptions.LABEL, false, "\u986f\u793a\u6587\u5b57", "\u663e\u793a\u6587\u5b57", "Display label").setMaxLength(80),
                                        option(OptionType.STRING, CommandOptions.STYLE, false, "\u6309\u9215\u984f\u8272", "\u6309\u94ae\u989c\u8272", "Button style").addChoice("PRIMARY", "PRIMARY").addChoice("SECONDARY", "SECONDARY").addChoice("SUCCESS", "SUCCESS").addChoice("DANGER", "DANGER"),
                                        option(OptionType.STRING, CommandOptions.EMOJI, false, "\u8868\u60c5\u7b26\u865f", "\u8868\u60c5\u7b26\u53f7", "Button or menu emoji").setMaxLength(100),
                                        option(OptionType.BOOLEAN, CommandOptions.ENABLED, false, "\u662f\u5426\u555f\u7528", "\u662f\u5426\u542f\u7528", "Whether the option is enabled"),
                                        option(OptionType.INTEGER, CommandOptions.CAPACITY, false, "\u6301\u6709\u4eba\u6578\u4e0a\u9650\uff0c0 \u70ba\u4e0d\u9650", "\u6301\u6709\u4eba\u6570\u4e0a\u9650\uff0c0 \u4e3a\u4e0d\u9650", "Maximum role holders, 0 for unlimited").setRequiredRange(0, 10000000),
                                        option(OptionType.INTEGER, CommandOptions.POSITION, false, "\u6392\u5217\u4f4d\u7f6e", "\u6392\u5217\u4f4d\u7f6e", "Display position").setRequiredRange(1, 25)),
                                subcommand(CommandNames.ROLE_EDIT, "\u7de8\u8f2f\u8eab\u5206\u7d44\u9078\u9805", "\u7f16\u8f91\u8eab\u4efd\u7ec4\u9009\u9879", "Edit a role option")
                                .addOptions(option(OptionType.STRING, CommandOptions.PANEL, true, "\u9762\u677f ID", "\u9762\u677f ID", "Panel ID").setMaxLength(32),
                                        option(OptionType.ROLE, CommandOptions.ROLE, true, "\u76ee\u6a19\u8eab\u5206\u7d44", "\u76ee\u6807\u8eab\u4efd\u7ec4", "Target role"),
                                        option(OptionType.STRING, CommandOptions.LABEL, false, "\u986f\u793a\u6587\u5b57", "\u663e\u793a\u6587\u5b57", "Display label").setMaxLength(80),
                                        option(OptionType.STRING, CommandOptions.STYLE, false, "\u6309\u9215\u984f\u8272", "\u6309\u94ae\u989c\u8272", "Button style").addChoice("PRIMARY", "PRIMARY").addChoice("SECONDARY", "SECONDARY").addChoice("SUCCESS", "SUCCESS").addChoice("DANGER", "DANGER"),
                                        option(OptionType.STRING, CommandOptions.EMOJI, false, "\u8868\u60c5\u7b26\u865f", "\u8868\u60c5\u7b26\u53f7", "Button or menu emoji").setMaxLength(100),
                                        option(OptionType.BOOLEAN, CommandOptions.ENABLED, false, "\u662f\u5426\u555f\u7528", "\u662f\u5426\u542f\u7528", "Whether the option is enabled"),
                                        option(OptionType.INTEGER, CommandOptions.CAPACITY, false, "\u6301\u6709\u4eba\u6578\u4e0a\u9650\uff0c0 \u70ba\u4e0d\u9650", "\u6301\u6709\u4eba\u6570\u4e0a\u9650\uff0c0 \u4e3a\u4e0d\u9650", "Maximum role holders, 0 for unlimited").setRequiredRange(0, 10000000),
                                        option(OptionType.INTEGER, CommandOptions.POSITION, false, "\u6392\u5217\u4f4d\u7f6e", "\u6392\u5217\u4f4d\u7f6e", "Display position").setRequiredRange(1, 25)),
                                subcommand(CommandNames.ROLE_REMOVE, "\u79fb\u9664\u8eab\u5206\u7d44\u9078\u9805", "\u79fb\u9664\u8eab\u4efd\u7ec4\u9009\u9879", "Remove a role option")
                                .addOptions(option(OptionType.STRING, CommandOptions.PANEL, true, "\u9762\u677f ID", "\u9762\u677f ID", "Panel ID").setMaxLength(32),
                                        option(OptionType.ROLE, CommandOptions.ROLE, true, "\u76ee\u6a19\u8eab\u5206\u7d44", "\u76ee\u6807\u8eab\u4efd\u7ec4", "Target role"))),
                        new SubcommandGroupData(CommandNames.ROLE_RULE, "\u7ba1\u7406\u9818\u53d6\u898f\u5247")
                        .setDescriptionLocalizations(descriptionLocalizations("\u7ba1\u7406\u9886\u53d6\u89c4\u5219", "Manage role rules"))
                        .addSubcommands(subcommand(CommandNames.ROLE_CONFIGURE, "\u6aa2\u8996\u6216\u66f4\u65b0\u898f\u5247", "\u67e5\u770b\u6216\u66f4\u65b0\u89c4\u5219", "View or update rules")
                                .addOptions(option(OptionType.STRING, CommandOptions.CONFIG, false, "\u898f\u5247 JSON\uff0c\u7559\u7a7a\u67e5\u770b\u8a2d\u5b9a", "\u89c4\u5219 JSON\uff0c\u7559\u7a7a\u67e5\u770b\u8bbe\u7f6e", "Rules JSON. Omit to view current settings").setMaxLength(6000))))
                .addSubcommands(
                        subcommand(CommandNames.ROLE_LIST, "\u67e5\u770b\u53ef\u9818\u53d6\u7684\u8eab\u5206\u7d44", "\u67e5\u770b\u53ef\u9886\u53d6\u7684\u8eab\u4efd\u7ec4", "List available roles"),
                        subcommand(CommandNames.ROLE_STATUS, "\u67e5\u770b\u5df2\u6301\u6709\u7684\u8eab\u5206\u7d44", "\u67e5\u770b\u5df2\u6301\u6709\u7684\u8eab\u4efd\u7ec4", "Show your self-assignable roles"),
                        subcommand(CommandNames.ROLE_LOGS, "\u67e5\u770b\u8eab\u5206\u7d44\u64cd\u4f5c\u7d00\u9304", "\u67e5\u770b\u8eab\u4efd\u7ec4\u64cd\u4f5c\u8bb0\u5f55", "View role activity")
                                .addOptions(option(OptionType.USER, CommandOptions.USER, false, "\u7be9\u9078\u4f7f\u7528\u8005", "\u7b5b\u9009\u7528\u6237", "Filter by user"),
                                        option(OptionType.ROLE, CommandOptions.ROLE, false, "\u76ee\u6a19\u8eab\u5206\u7d44", "\u76ee\u6807\u8eab\u4efd\u7ec4", "Target role"),
                                        option(OptionType.INTEGER, CommandOptions.SINCE_DAYS, false, "\u67e5\u8a62\u6700\u8fd1\u5e7e\u5929", "\u67e5\u8be2\u6700\u8fd1\u51e0\u5929", "Days to search").setRequiredRange(1, 365)));
    }

    private SlashCommandData buildTicketCommand() {
        return slash(CommandNames.CMD_TICKET,
                "\u5ba2\u670d\u55ae\u7cfb\u7d71",
                "\u5de5\u5355\u7cfb\u7edf",
                "Ticket system")
                .setDefaultPermissions(DefaultMemberPermissions.ENABLED)
                .addSubcommands(
                        subcommand(CommandNames.SUB_TICKET_MENU,
                                "\u958b\u555f\u5ba2\u670d\u55ae\u7ba1\u7406\u9078\u55ae",
                                "\u6253\u5f00\u5de5\u5355\u7ba1\u7406\u83dc\u5355",
                                "Open the ticket management menu"),
                        subcommand(CommandNames.SUB_TICKET_ADD,
                                "\u5c07\u6210\u54e1\u52a0\u5165\u76ee\u524d\u7684\u5ba2\u670d\u55ae",
                                "\u5c06\u6210\u5458\u52a0\u5165\u5f53\u524d\u5de5\u5355",
                                "Add a member to the current ticket")
                                .addOptions(option(OptionType.USER, CommandOptions.USER, true,
                                        "\u8981\u52a0\u5165\u7684\u6210\u54e1",
                                        "\u8981\u52a0\u5165\u7684\u6210\u5458",
                                        "Member to add"))
                );
    }

    private SlashCommandData buildPlaylistCommand() {
        SubcommandData save = subcommand("save",
                "\u5132\u5b58\u76ee\u524d\u4f47\u5217\u70ba\u6b4c\u55ae",
                "\u5c06\u5f53\u524d\u961f\u5217\u4fdd\u5b58\u4e3a\u6b4c\u5355",
                "Save the current queue as a playlist")
                .addOptions(option(OptionType.STRING, "name", true,
                        "\u6b4c\u55ae\u540d\u7a31",
                        "\u6b4c\u5355\u540d\u79f0",
                        "Playlist name").setAutoComplete(true));
        SubcommandData load = subcommand("load",
                "\u8f09\u5165\u5df2\u5132\u5b58\u6b4c\u55ae",
                "\u52a0\u8f7d\u5df2\u4fdd\u5b58\u7684\u6b4c\u5355",
                "Load a saved playlist")
                .addOptions(option(OptionType.STRING, "name", true,
                        "\u6b4c\u55ae\u540d\u7a31",
                        "\u6b4c\u5355\u540d\u79f0",
                        "Playlist name").setAutoComplete(true));
        SubcommandData add = subcommand("add",
                "\u5c07\u6307\u5b9a\u7db2\u5740\u7684\u6b4c\u66f2\u65b0\u589e\u5230\u6b4c\u55ae\uff08\u50c5\u9650\u6b4c\u55ae\u5efa\u7acb\u8005\uff09",
                "\u5c06\u6307\u5b9a\u7f51\u5740\u7684\u6b4c\u66f2\u6dfb\u52a0\u5230\u6b4c\u5355\uff08\u4ec5\u9650\u6b4c\u5355\u521b\u5efa\u8005\uff09",
                "Add a track by URL to a playlist (playlist creator only)")
                .addOptions(
                        option(OptionType.STRING, "name", true,
                                "\u6b4c\u55ae\u540d\u7a31",
                                "\u6b4c\u5355\u540d\u79f0",
                                "Playlist name").setAutoComplete(true),
                        option(OptionType.STRING, "url", true,
                                "\u6b4c\u66f2\u7db2\u5740",
                                "\u6b4c\u66f2\u7f51\u5740",
                                "Track URL")
                );
        SubcommandData delete = subcommand("delete",
                "\u522a\u9664\u5df2\u5132\u5b58\u6b4c\u55ae",
                "\u5220\u9664\u5df2\u4fdd\u5b58\u7684\u6b4c\u5355",
                "Delete a saved playlist")
                .addOptions(option(OptionType.STRING, "name", true,
                        "\u6b4c\u55ae\u540d\u7a31",
                        "\u6b4c\u5355\u540d\u79f0",
                        "Playlist name").setAutoComplete(true));
        SubcommandData list = subcommand("list",
                "\u5217\u51fa\u5df2\u5132\u5b58\u6b4c\u55ae",
                "\u5217\u51fa\u5df2\u4fdd\u5b58\u7684\u6b4c\u5355",
                "List saved playlists")
                .addOptions(option(OptionType.STRING, "scope", false,
                        "\u9078\u64c7\u986f\u793a\u81ea\u5df1\u7684\u6b4c\u55ae\u6216\u5168\u90e8\u6b4c\u55ae",
                        "\u9009\u62e9\u663e\u793a\u81ea\u5df1\u7684\u6b4c\u5355\u6216\u5168\u90e8\u6b4c\u5355",
                        "Show your own playlists or all playlists")
                        .addChoice("Only mine", PLAYLIST_SCOPE_MINE)
                        .addChoice("All playlists", PLAYLIST_SCOPE_ALL));
        SubcommandData view = subcommand("view",
                "\u67e5\u770b\u6b4c\u55ae\u5167\u7684\u6b4c\u66f2",
                "\u67e5\u770b\u6b4c\u5355\u4e2d\u7684\u6b4c\u66f2",
                "View tracks in a playlist")
                .addOptions(option(OptionType.STRING, "name", true,
                        "\u6b4c\u55ae\u540d\u7a31",
                        "\u6b4c\u5355\u540d\u79f0",
                        "Playlist name").setAutoComplete(true));
        SubcommandData removeTrack = subcommand("remove-track",
                "\u522a\u9664\u6b4c\u55ae\u5167\u7684\u6b4c\u66f2\uff08\u5148\u7528 /playlist view \u67e5\u770b\u7de8\u865f\uff09",
                "\u5220\u9664\u6b4c\u5355\u4e2d\u7684\u6b4c\u66f2\uff08\u5148\u7528 /playlist view \u67e5\u770b\u7f16\u53f7\uff09",
                "Remove a track from a playlist (use /playlist view to find the track number)")
                .addOptions(
                        option(OptionType.STRING, "name", true,
                                "\u6b4c\u55ae\u540d\u7a31",
                                "\u6b4c\u5355\u540d\u79f0",
                                "Playlist name").setAutoComplete(true),
                        option(OptionType.INTEGER, "index", true,
                                "\u6b4c\u66f2\u7de8\u865f\uff08\u5f9e 1 \u958b\u59cb\uff09",
                                "\u6b4c\u66f2\u7f16\u53f7\uff08\u4ece 1 \u5f00\u59cb\uff09",
                                "Track number (starting at 1)")
                                .setRequiredRange(1, 10000)
                );
        SubcommandData export = subcommand("export",
                "\u7522\u751f 6 \u4f4d\u6578\u4ee3\u78bc\u4f9b\u8de8\u4f3a\u670d\u5668\u532f\u5165",
                "\u751f\u6210 6 \u4f4d\u6570\u5b57\u4ee3\u7801\uff0c\u4f9b\u8de8\u670d\u52a1\u5668\u5bfc\u5165",
                "Generate a 6-digit code for importing on another server")
                .addOptions(option(OptionType.STRING, "name", true,
                        "\u6b4c\u55ae\u540d\u7a31",
                        "\u6b4c\u5355\u540d\u79f0",
                        "Playlist name").setAutoComplete(true));
        SubcommandData importSub = subcommand("import",
                "\u4f7f\u7528 6 \u4f4d\u6578\u4ee3\u78bc\u532f\u5165\u6b4c\u55ae",
                "\u4f7f\u7528 6 \u4f4d\u6570\u5b57\u4ee3\u7801\u5bfc\u5165\u6b4c\u5355",
                "Import a playlist using a 6-digit code")
                .addOptions(
                        option(OptionType.STRING, "code", true,
                                "\u516d\u4f4d\u6578\u4ee3\u78bc",
                                "\u516d\u4f4d\u6570\u5b57\u4ee3\u7801",
                                "6-digit code"),
                        option(OptionType.STRING, "name", false,
                                "\u65b0\u6b4c\u55ae\u540d\u7a31\uff08\u9078\u586b\uff09",
                                "\u65b0\u6b4c\u5355\u540d\u79f0\uff08\u9009\u586b\uff09",
                                "New playlist name (optional)")
                );
        return slash(CommandNames.CMD_PLAYLIST,
                "\u6b4c\u55ae\u7ba1\u7406",
                "\u6b4c\u5355\u7ba1\u7406",
                "Manage playlists")
                .setDefaultPermissions(DefaultMemberPermissions.ENABLED)
                .addSubcommands(save, load, add, delete, list, view, removeTrack, export, importSub);
    }

    private SlashCommandData buildDeleteCommand() {
        return slash(CommandNames.CMD_DELETE,
                "\u522a\u9664\u8a0a\u606f",
                "\u5220\u9664\u6d88\u606f",
                "Delete messages")
                .setDefaultPermissions(DefaultMemberPermissions.enabledFor(Permission.MESSAGE_MANAGE))
                .addOptions(
                        option(OptionType.STRING, "type", true,
                                "\u522a\u9664\u985e\u578b",
                                "\u5220\u9664\u7c7b\u578b",
                                "Deletion type")
                                .addChoice(CommandOptions.CHANNEL, CommandOptions.CHANNEL)
                                .addChoice(CommandOptions.USER, CommandOptions.USER),
                        option(OptionType.CHANNEL, CommandOptions.CHANNEL, false,
                                "\u6587\u5b57\u983b\u9053",
                                "\u6587\u5b57\u9891\u9053",
                                "Text channel")
                                .setChannelTypes(ChannelType.TEXT),
                        option(OptionType.USER, CommandOptions.USER, false,
                                "\u76ee\u6a19\u4f7f\u7528\u8005",
                                "\u76ee\u6807\u7528\u6237",
                                "Target user"),
                        option(OptionType.STRING, "time", false,
                                "\u6642\u9593\u7bc4\u570d\uff0c\u4f8b\u5982 24h \u6216 13d23h59m59s\uff08\u4e0a\u9650 14d\uff0c\u9810\u8a2d 24h\uff09",
                                "\u65f6\u95f4\u8303\u56f4\uff0c\u4f8b\u5982 24h \u6216 13d23h59m59s\uff08\u4e0a\u9650 14d\uff0c\u9ed8\u8ba4 24h\uff09",
                                "Duration, e.g. 24h or 13d23h59m59s (max 14d, default 24h)"),
                        option(OptionType.INTEGER, "amount", false,
                                "\u8a0a\u606f\u6578\u91cf\uff081\u201399\uff09",
                                "\u6d88\u606f\u6570\u91cf\uff081\u201399\uff09",
                                "Number of messages (1 to 99)").setRequiredRange(1, 99)
                );
    }

    private SlashCommandData buildWarningsCommand() {
        return slash(CommandNames.CMD_WARNINGS,
                "\u7ba1\u7406\u8b66\u544a\u6b21\u6578",
                "\u7ba1\u7406\u8b66\u544a\u6b21\u6570",
                "Manage warning counts")
                .setDefaultPermissions(DefaultMemberPermissions.enabledFor(Permission.MODERATE_MEMBERS))
                .addOptions(
                        option(OptionType.STRING, CommandOptions.ACTION, true,
                                "\u8b66\u544a\u7ba1\u7406\u64cd\u4f5c",
                                "\u8b66\u544a\u7ba1\u7406\u64cd\u4f5c",
                                "Warning management action")
                                .addChoice("add", "add")
                                .addChoice("remove", "remove")
                                .addChoice("view", "view")
                                .addChoice("clear", "clear"),
                        option(OptionType.USER, CommandOptions.USER, false,
                                "\u76ee\u6a19\u4f7f\u7528\u8005",
                                "\u76ee\u6807\u7528\u6237",
                                "Target user"),
                        option(OptionType.INTEGER, "amount", false,
                                "\u8b66\u544a\u6578\u91cf",
                                "\u8b66\u544a\u6570\u91cf",
                                "Number of warnings").setRequiredRange(1, 50)
                );
    }

    private SlashCommandData buildAntiDuplicateCommand() {
        return slash(CommandNames.CMD_ANTI_DUPLICATE,
                "\u91cd\u8907\u8a0a\u606f\u5075\u6e2c\u8a2d\u5b9a",
                "\u91cd\u590d\u6d88\u606f\u68c0\u6d4b\u8bbe\u7f6e",
                "Configure duplicate message detection")
                .setDefaultPermissions(DefaultMemberPermissions.enabledFor(Permission.MANAGE_SERVER))
                .addOptions(
                        option(OptionType.STRING, CommandOptions.ACTION, true,
                                "\u555f\u7528\u5075\u6e2c\u6216\u67e5\u770b\u72c0\u614b",
                                "\u5f00\u542f\u68c0\u6d4b\u6216\u67e5\u770b\u72b6\u6001",
                                "Enable detection or check its status")
                                .addChoice("enable", "enable")
                                .addChoice("status", "status"),
                        option(OptionType.BOOLEAN, CommandOptions.VALUE, false,
                                "\u662f\u5426\u555f\u7528\u5075\u6e2c",
                                "\u662f\u5426\u542f\u7528\u68c0\u6d4b",
                                "Whether detection is enabled")
                );
    }

    private SlashCommandData buildMinecraftStatusCommand() {
        OptionData addressOption = option(OptionType.STRING, "address", true,
                "\u4f3a\u670d\u5668\u4f4d\u5740\uff08\u4e0d\u542b http:// \u6216 https://\uff09",
                "\u670d\u52a1\u5668\u5730\u5740\uff08\u4e0d\u542b http:// \u6216 https://\uff09",
                "Server address without http:// or https://");
        OptionData typeOption = option(OptionType.STRING, "type", false,
                "\u4f3a\u670d\u5668\u7248\u672c",
                "\u670d\u52a1\u5668\u7248\u672c",
                "Server edition")
                .addChoice("JAVA", "JAVA")
                .addChoice("BEDROCK", "BEDROCK");
        return slash(CommandNames.CMD_MINECRAFT_STATUS,
                "\u67e5\u8a62 Minecraft \u4f3a\u670d\u5668\u72c0\u614b",
                "\u67e5\u8be2 Minecraft \u670d\u52a1\u5668\u72b6\u6001",
                "Check the status of a Minecraft server")
                .setDefaultPermissions(DefaultMemberPermissions.ENABLED)
                .addOptions(addressOption, typeOption);
    }

    private static SlashCommandData slash(String name, String zhTw, String zhCn, String en) {
        return Commands.slash(name, zhTw).setDescriptionLocalizations(descriptionLocalizations(zhCn, en));
    }

    private static SubcommandData subcommand(String name, String zhTw, String zhCn, String en) {
        return new SubcommandData(name, zhTw).setDescriptionLocalizations(descriptionLocalizations(zhCn, en));
    }

    private static OptionData option(OptionType type, String name, boolean required, String zhTw, String zhCn, String en) {
        return new OptionData(type, name, zhTw, required).setDescriptionLocalizations(descriptionLocalizations(zhCn, en));
    }

    private static Map<DiscordLocale, String> descriptionLocalizations(String zhCn, String en) {
        return Map.of(
                DiscordLocale.CHINESE_CHINA, zhCn,
                DiscordLocale.ENGLISH_US, en,
                DiscordLocale.ENGLISH_UK, en
        );
    }
}
