package com.norule.musicbot.discord.bot.gateway.command.leveling;

import com.norule.musicbot.discord.bot.gateway.command.CommandNames;
import com.norule.musicbot.discord.bot.gateway.command.CommandOptions;
import com.norule.musicbot.discord.bot.gateway.component.ComponentIds;
import com.norule.musicbot.discord.bot.service.roles.DiscordRolePermissions;
import com.norule.musicbot.discord.bot.service.roles.RoleAssignmentFailure;
import com.norule.musicbot.domain.leveling.LevelOptions.RankStyle;
import com.norule.musicbot.domain.leveling.LevelRepository;
import com.norule.musicbot.domain.leveling.LevelRepository.Ranking;
import com.norule.musicbot.domain.roles.RoleAssignmentReason;
import com.norule.musicbot.i18n.I18nService;
import com.norule.musicbot.service.leveling.LevelingService;
import com.norule.musicbot.service.leveling.LevelingService.Period;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.components.actionrow.ActionRow;
import net.dv8tion.jda.api.components.buttons.Button;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.events.interaction.ModalInteractionEvent;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.StringSelectInteractionEvent;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.interactions.InteractionHook;
import net.dv8tion.jda.api.interactions.commands.OptionMapping;
import net.dv8tion.jda.api.utils.FileUpload;
import net.dv8tion.jda.api.utils.ImageFormat;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.ConcurrentModificationException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

public final class LevelCommandHandler implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(LevelCommandHandler.class);
    private static final int PAGE_SIZE = 10;
    private final Supplier<I18nService> i18n;
    private final RankCardRenderer cards = new RankCardRenderer();
    private final DiscordRolePermissions rolePermissions = new DiscordRolePermissions();
    private final ConcurrentHashMap<String, PendingReset> confirmations = new ConcurrentHashMap<>();
    private final ThreadPoolExecutor requests = workers("leveling-command", 2, 64);
    private final ThreadPoolExecutor images = workers("leveling-rank-card", 2, 16);
    private final LevelSettingsPanel settingsPanel;
    private volatile LevelingService leveling;

    public LevelCommandHandler(Supplier<I18nService> i18n) {
        this.i18n = i18n;
        this.settingsPanel = new LevelSettingsPanel(i18n, requests);
    }

    public void initialize(LevelingService service, Supplier<String> dashboardBase) {
        settingsPanel.initializeDashboard(dashboardBase);
        leveling = service;
    }

    public void slash(SlashCommandInteractionEvent event, String lang) {
        LevelingService service = leveling;
        boolean manager = isAdminCommand(event);
        if (event.getGuild() == null || service == null
                || (manager && !isRoleCommand(event) && !isManager(event.getMember()))) {
            event.reply(service == null ? unavailable(lang) : denied(lang)).setEphemeral(true).queue();
            return;
        }
        event.deferReply(true).queue(hook -> submit(hook, lang, () -> handle(service, event, lang, hook)));
    }

    private void handle(LevelingService service, SlashCommandInteractionEvent event, String lang, InteractionHook hook) {
        long guild = event.getGuild().getIdLong();
        long actor = event.getUser().getIdLong();
        String sub = event.getSubcommandName();
        switch (event.getName()) {
            case CommandNames.CMD_RANK -> rank(service, memberOption(event, false), lang, hook);
            case CommandNames.CMD_LEVEL_LEADERBOARD -> {
                var type = event.getOption(CommandOptions.TYPE, Ranking.TOTAL, option -> Ranking.valueOf(option.getAsString()));
                var period = event.getOption(CommandOptions.PERIOD, Period.ALL, option -> Period.valueOf(option.getAsString()));
                long target = event.getOption(CommandOptions.USER) == null ? 0 : memberOption(event, true).getIdLong();
                board(service, guild, actor, type, period, 1, target, lang, hook);
            }
            case CommandNames.CMD_LEVEL -> {
                switch (sub) {
                    case CommandNames.LEVEL_ENABLE, CommandNames.LEVEL_DISABLE -> {
                        var version = service.settings(guild);
                        boolean enable = CommandNames.LEVEL_ENABLE.equals(sub);
                        service.saveSettings(guild, actor, version.revision(), version.settings().withEnabled(enable));
                        reply(hook, enable ? text(lang, "enabled", "Leveling enabled.") : text(lang, "disabled", "Leveling disabled."));
                    }
                    case CommandNames.LEVEL_INFO -> info(service, event.getMember(), 0, lang, hook);
                    case CommandNames.LEVEL_SETTINGS -> settingsPanel.open(service, event.getMember(), hook, lang);
                    case CommandNames.LEVEL_REWARDS -> showRewards(service, guild, lang, hook);
                    case CommandNames.LEVEL_REWARD_ADD, CommandNames.LEVEL_REWARD_REMOVE -> {
                        var version = service.settings(guild);
                        var expected = service.rewards(guild);
                        long role = event.getOption(CommandOptions.ROLE).getAsLong();
                        boolean add = CommandNames.LEVEL_REWARD_ADD.equals(sub);
                        rolePermissions.editReward(event.getGuild(), event.getMember(), role, add);
                        var reward = new LevelRepository.Reward(event.getOption(CommandOptions.LEVEL).getAsInt(), role);
                        try {
                            service.updateReward(guild, actor, version.revision(), expected, reward, add);
                        } catch (ConcurrentModificationException stale) {
                            throw new RoleAssignmentFailure(RoleAssignmentReason.SETTINGS_CHANGED, role, event.getGuild().getRoleById(role));
                        }
                        reply(hook, text(lang, "saved", "Saved."));
                    }
                    case CommandNames.LEVEL_SYNC_ROLES -> {
                        rolePermissions.manager(event.getMember());
                        Member member = memberOption(event, true);
                        rolePermissions.recipient(event.getGuild(), member, null);
                        service.syncRoles(guild, member.getIdLong());
                        reply(hook, text(lang, "sync_queued", "Reward sync queued."));
                    }
                    case CommandNames.LEVEL_EXPORT -> export(service, guild, hook, lang);
                    default -> reply(hook, unavailable(lang));
                }
            }
            case CommandNames.CMD_XP -> {
                if (CommandNames.XP_RESET_ALL.equals(sub)) {
                    confirmReset(hook, guild, actor, service.settings(guild).revision(), lang);
                } else {
                    var operation = LevelRepository.Adjustment.valueOf(sub.toUpperCase(Locale.ROOT));
                    long amount = event.getOption(CommandOptions.AMOUNT, 0L, OptionMapping::getAsLong);
                    Member member = memberOption(event, true);
                    var profile = service.adjust(guild, actor, member.getIdLong(), operation, amount, event.getId());
                    reply(hook, t(lang, "adjusted", "<@{user}> now has {xp} XP (Lv. {level}).",
                            Map.of("user", member.getId(), "xp", profile.totalXp(), "level", profile.level())));
                }
            }
            default -> reply(hook, unavailable(lang));
        }
    }

    public boolean button(ButtonInteractionEvent event, String lang) {
        String id = event.getComponentId();
        if (settingsPanel.button(leveling, event, lang)) return true;
        if (id.startsWith(ComponentIds.LEVEL_INFO_PREFIX)) return infoButton(event, lang);
        if (id.startsWith(ComponentIds.LEVEL_BOARD_PREFIX)) {
            String[] parts = id.substring(ComponentIds.LEVEL_BOARD_PREFIX.length()).split(":");
            if (parts.length != 5 || !event.getUser().getId().equals(parts[0]) || leveling == null) {
                event.reply(denied(lang)).setEphemeral(true).queue();
                return true;
            }
            LevelingService service = leveling;
            long actor = event.getUser().getIdLong();
            boolean ownRank = "rank".equals(parts[3]);
            event.deferEdit().queue(hook -> submit(hook, lang, () -> board(service, event.getGuild().getIdLong(),
                    actor, Ranking.valueOf(parts[1]), Period.valueOf(parts[2]), ownRank ? 1 : Integer.parseInt(parts[4]),
                    ownRank ? actor : 0, lang, hook)));
            return true;
        }
        if (id.startsWith(ComponentIds.LEVEL_RESET_PREFIX)) {
            String token = id.substring(ComponentIds.LEVEL_RESET_PREFIX.length());
            PendingReset request = confirmations.get(token);
            if (request == null || !request.expiresAt().isAfter(Instant.now()) || leveling == null
                    || event.getGuild() == null || request.guildId() != event.getGuild().getIdLong() || request.actorId() != event.getUser().getIdLong()
                    || !isManager(event.getMember()) || !confirmations.remove(token, request)) {
                event.reply(denied(lang)).setEphemeral(true).queue();
                return true;
            }
            LevelingService service = leveling;
            event.deferEdit().queue(hook -> submit(hook, lang, () -> {
                service.resetGuild(request.guildId(), request.actorId(), request.revision(), token);
                reply(hook, text(lang, "reset_done", "Server XP and period statistics were reset."));
            }));
            return true;
        }
        return false;
    }

    private void confirmReset(InteractionHook hook, long guildId, long actorId, long revision, String lang) {
        if (revision == 0) throw new IllegalArgumentException("Leveling has no stored settings");
        String token = UUID.randomUUID().toString();
        synchronized (confirmations) {
            cleanupExpiredRequests(Instant.now());
            if (confirmations.size() >= 512) throw new RejectedExecutionException("Leveling reset confirmation queue full");
            confirmations.put(token, new PendingReset(guildId, actorId, revision, Instant.now().plusSeconds(90)));
        }
        hook.editOriginal(text(lang, "reset_warning", "This permanently clears all XP and period statistics for this server. Confirm within 90 seconds."))
                .setComponents(ActionRow.of(Button.danger(ComponentIds.LEVEL_RESET_PREFIX + token, text(lang, "confirm", "Confirm reset")))).queue();
    }

    public void cleanupExpiredRequests(Instant now) {
        confirmations.values().removeIf(request -> !request.expiresAt().isAfter(now));
        settingsPanel.cleanupExpiredRequests(now);
    }

    public boolean select(StringSelectInteractionEvent event, String lang) {
        return settingsPanel.select(leveling, event, lang);
    }

    public boolean modal(ModalInteractionEvent event, String lang) {
        return settingsPanel.modal(leveling, event, lang);
    }

    private boolean infoButton(ButtonInteractionEvent event, String lang) {
        String[] parts = event.getComponentId().substring(ComponentIds.LEVEL_INFO_PREFIX.length()).split(":", 3);
        LevelingService service = leveling;
        if (parts.length != 3 || event.getGuild() == null || event.getMember() == null || service == null
                || !event.getGuild().getId().equals(parts[0]) || !event.getUser().getId().equals(parts[1])) {
            event.reply(denied(lang)).setEphemeral(true).queue();
            return true;
        }
        Member member = event.getMember();
        long guildId = event.getGuild().getIdLong();
        String action = parts[2];
        if (action.startsWith("page:")) {
            event.deferEdit().queue(hook -> submit(hook, lang, () -> info(service, member, Integer.parseInt(action.substring(5)), lang, hook)));
        } else {
            event.deferReply(true).queue(hook -> submit(hook, lang, () -> {
                switch (action) {
                    case "rank" -> rank(service, member, lang, hook);
                    case "board" -> board(service, guildId, member.getIdLong(), Ranking.TOTAL, Period.ALL, 1, 0, lang, hook);
                    case "rewards" -> showRewards(service, guildId, lang, hook);
                    default -> reply(hook, unavailable(lang));
                }
            }));
        }
        return true;
    }

    private void info(LevelingService service, Member member, int page, String lang, InteractionHook hook) {
        long guildId = member.getGuild().getIdLong();
        var settings = service.settings(guildId).settings();
        var textXp = settings.text();
        var voiceXp = settings.voice();
        var formula = settings.formula();
        String prefix = ComponentIds.LEVEL_INFO_PREFIX + guildId + ":" + member.getId() + ":";
        int size = 8;
        int last = (formula.maximumLevel() - 1) / size;
        int current = Math.clamp(page, 0, last);
        String thresholds = IntStream.rangeClosed(current * size + 1, Math.min((current + 1) * size, formula.maximumLevel()))
                .mapToObj(level -> "Lv. " + level + " · " + formula.threshold(level) + " XP").collect(Collectors.joining("\n"));
        var rewards = service.rewards(guildId);
        String rewardsPreview = rewards.stream().limit(5).map(LevelSettingsView::reward).collect(Collectors.joining("\n"));
        if (rewards.isEmpty()) rewardsPreview = text(lang, "empty_rewards", "No level rewards configured.");
        if (rewards.size() > 5) rewardsPreview += "\n… (" + rewards.size() + ")";
        var embed = new EmbedBuilder().setColor(LevelSettingsView.COLOR).setTitle(settingsPanel.text(lang, "info"))
                .setDescription(settings.enabled() ? text(lang, "enabled", "Leveling enabled.") : text(lang, "disabled", "Leveling disabled."))
                .addField(settingsPanel.text(lang, "info_text_xp"), t(lang, "panel.info_text",
                        "{min}–{max} XP per qualifying message of at least {length} characters, once every {seconds}s.",
                        Map.of("min", textXp.minimumXp(), "max", textXp.maximumXp(), "length", textXp.minimumLength(),
                                "seconds", textXp.cooldownSeconds())), true)
                .addField(settingsPanel.text(lang, "page_voice_xp"), t(lang, "panel.info_voice",
                        "{xp} XP/min with at least {humans} eligible members.",
                        Map.of("xp", voiceXp.xpPerMinute(), "humans", voiceXp.minimumHumans())), true)
                .addField(settingsPanel.text(lang, "daily_limits"), t(lang, "panel.info_caps",
                        "Text {text} XP · Voice {voice} XP · {zone}",
                        Map.of("text", textXp.dailyCap(), "voice", voiceXp.dailyCap(), "zone", settings.zone().getId())), false)
                .addField(settingsPanel.text(lang, "thresholds") + " · " + (current + 1) + "/" + (last + 1), thresholds, true)
                .addField(settingsPanel.text(lang, "maximum_level"), Integer.toString(formula.maximumLevel()), true)
                .addField(settingsPanel.text(lang, "page_rewards"), rewardsPreview, false)
                .addField(settingsPanel.text(lang, "member_commands"), "`/rank` · `/leaderboard` · `/level rewards`", false);
        var buttons = ActionRow.of(Button.primary(prefix + "rank", settingsPanel.text(lang, "my_level")),
                Button.secondary(prefix + "board", text(lang, "leaderboard", "XP leaderboard")),
                Button.secondary(prefix + "rewards", text(lang, "rewards", "Level rewards")));
        var pagination = ActionRow.of(
                Button.secondary(prefix + "page:" + (current - 1), text(lang, "previous", "Previous")).withDisabled(current == 0),
                Button.secondary(prefix + "page:" + (current + 1), text(lang, "next", "Next")).withDisabled(current == last));
        hook.editOriginalEmbeds(embed.build()).setComponents(last == 0 ? List.of(buttons) : List.of(buttons, pagination))
                .setAllowedMentions(List.of()).queue();
    }

    private void showRewards(LevelingService service, long guild, String lang, InteractionHook hook) {
        List<LevelRepository.Reward> rewards = service.rewards(guild);
        if (rewards.isEmpty()) {
            reply(hook, text(lang, "empty_rewards", "No level rewards configured."));
            return;
        }
        StringBuilder lines = new StringBuilder();
        for (var reward : rewards) {
            lines.append("Lv. ").append(reward.level()).append("  <@&").append(reward.roleId()).append(">\n");
        }
        hook.editOriginalEmbeds(new EmbedBuilder().setColor(LevelSettingsView.COLOR).setTitle(text(lang, "rewards", "Level rewards"))
                .setDescription(lines.toString()).build()).setAllowedMentions(List.of()).queue();
    }

    private void board(LevelingService service, long guild, long actor, Ranking type, Period period, int page,
                       long target, String lang, InteractionHook hook) {
        var result = service.leaderboard(guild, type, period, page, PAGE_SIZE, target);
        int last = (int) Math.max(1L, (result.total() + result.pageSize() - 1) / result.pageSize());
        StringBuilder description = new StringBuilder();
        long position = (result.page() - 1L) * PAGE_SIZE;
        for (var row : result.members()) {
            description.append("**").append(++position).append(".** <@").append(row.userId()).append(">  ·  ")
                    .append(row.xp()).append(" XP  ·  Lv. ").append(row.level()).append('\n');
        }
        if (description.isEmpty()) description.append(text(lang, "empty", "No XP has been recorded for this view."));
        var embed = new EmbedBuilder().setColor(0x2B9D8F).setTitle(text(lang, "leaderboard", "XP leaderboard"))
                .setDescription(description).setFooter(text(lang, "type_" + type.name().toLowerCase(Locale.ROOT), type.name())
                        + " · " + text(lang, "period_" + period.name().toLowerCase(Locale.ROOT), period.name()) + " · " + result.page() + "/" + last);
        if (target != 0) {
            embed.addField(text(lang, "rank", "Rank"), result.targetRank() > 0 ? "<@" + target + "> · #" + result.targetRank()
                    : text(lang, "unranked", "This member has no rank in this view."), false);
        }
        String prefix = ComponentIds.LEVEL_BOARD_PREFIX + actor + ":" + type + ":" + period + ":";
        hook.editOriginalEmbeds(embed.build()).setAllowedMentions(List.of()).setComponents(ActionRow.of(
                Button.secondary(prefix + "first:1", text(lang, "first", "First")).withDisabled(result.page() == 1),
                Button.secondary(prefix + "previous:" + Math.max(1, result.page() - 1), text(lang, "previous", "Previous")).withDisabled(result.page() == 1),
                Button.secondary(prefix + "next:" + Math.min(last, result.page() + 1), text(lang, "next", "Next")).withDisabled(result.page() == last),
                Button.secondary(prefix + "last:" + last, text(lang, "last", "Last")).withDisabled(result.page() == last),
                Button.primary(prefix + "rank:0", text(lang, "my_rank", "My rank"))))
                .queue();
    }

    private void rank(LevelingService service, Member member, String lang, InteractionHook hook) {
        if (member == null || member.getUser().isBot()) throw new IllegalArgumentException("Invalid member");
        var snapshot = service.rankSnapshot(member.getGuild().getIdLong(), member.getIdLong());
        var view = rankView(snapshot, member.getEffectiveName(), member.getUser().getName(),
                member.getEffectiveAvatar(ImageFormat.PNG).getUrl(128), member.getGuild().getName(), lang);
        try {
            images.execute(() -> sendRankCard(hook, view, snapshot.style()));
        } catch (RejectedExecutionException busy) {
            LOGGER.debug("Rank card renderer is busy or closed; sending embed");
            hook.editOriginal(view.fallbackReply()).queue();
        }
    }

    RankCardView rankView(LevelRepository.RankSnapshot snapshot, String displayName, String username, String avatarUrl,
                          String guildName, String lang) {
        var profile = snapshot.member().profile();
        var progress = snapshot.progress();
        String progressText = progress.maxLevel() ? text(lang, "max_level", "MAX LEVEL")
                : t(lang, "progress", "Next level · {current} / {next} XP", Map.of("current", progress.earned(), "next", progress.required()));
        String remaining = progress.maxLevel() ? ""
                : t(lang, "rank_remaining_xp", "{xp} XP to next level", Map.of("xp", progress.remaining()));
        String rank = snapshot.member().rank() == 0 ? "—" : "#" + snapshot.member().rank();
        var metrics = List.of(new RankCardRenderer.Metric(text(lang, "level", "Level"), "Lv. " + profile.level()),
                new RankCardRenderer.Metric(text(lang, "rank", "Rank"), rank),
                new RankCardRenderer.Metric(text(lang, "total_xp", "Total XP"), profile.totalXp() + " XP"));
        var sources = new ArrayList<RankCardRenderer.Metric>(3);
        sources.add(new RankCardRenderer.Metric(text(lang, "rank_text_xp", "Text XP"), profile.textXp() + " XP"));
        sources.add(new RankCardRenderer.Metric(text(lang, "rank_voice_xp", "Voice XP"), profile.voiceXp() + " XP"));
        if (profile.manualXp() != 0) {
            String adjustment = (profile.manualXp() > 0 ? "+" : "") + profile.manualXp() + " XP";
            sources.add(new RankCardRenderer.Metric(text(lang, "rank_manual_xp", "Admin adjustment"), adjustment));
        }
        var progressView = new RankCardRenderer.Progress(progressText, remaining, progress.percent());
        var card = new RankCardRenderer.Card(displayName, "@" + username, metrics, progressView, List.copyOf(sources));
        return new RankCardView(card, avatarUrl, guildName);
    }

    void sendRankCard(InteractionHook hook, RankCardView view, RankStyle style) {
        try {
            var avatar = RankCardImages.download(view.avatarUrl(), 512);
            var artwork = RankCardImages.download(style.image(), 4096);
            byte[] png = cards.render(view.card(), avatar, artwork, style);
            hook.editOriginal(view.imageReply(png)).queue(ignored -> {}, failure -> {
                String reason = failure instanceof ErrorResponseException discord
                        ? discord.getErrorResponse().name() : failure.getClass().getSimpleName();
                LOGGER.warn("Rank card upload failed ({}); sending embed", reason);
                hook.editOriginal(view.fallbackReply()).queue();
            });
        } catch (IOException | RuntimeException | LinkageError | InternalError failure) {
            LOGGER.warn("Rank card generation failed; sending embed", failure);
            hook.editOriginal(view.fallbackReply()).queue();
        }
    }

    private void export(LevelingService service, long guild, InteractionHook hook, String lang) {
        byte[] csv = service.exportCsv(guild, 6_000_000).getBytes(StandardCharsets.UTF_8);
        hook.editOriginal(text(lang, "exported", "Leveling data export"))
                .setFiles(FileUpload.fromData(csv, "leveling-" + guild + ".csv")).queue();
    }

    private void submit(InteractionHook hook, String lang, Runnable action) {
        try {
            requests.execute(() -> {
                try {
                    action.run();
                } catch (RoleAssignmentFailure failure) {
                    reply(hook, failure.text(i18n.get(), lang, true));
                } catch (IllegalArgumentException invalid) {
                    reply(hook, text(lang, "invalid", "The member, settings or requested operation could not be accepted."));
                } catch (ConcurrentModificationException stale) {
                    reply(hook, text(lang, "stale", "Settings changed. Run the command again."));
                } catch (ErrorResponseException failure) {
                    LOGGER.warn("Discord rejected leveling interaction reason={}", failure.getErrorResponse());
                    reply(hook, new RoleAssignmentFailure(RoleAssignmentReason.DISCORD_API, 0, null)
                            .text(i18n.get(), lang, true));
                } catch (RuntimeException failure) {
                    LOGGER.warn("Leveling interaction failed", failure);
                    reply(hook, unavailable(lang));
                }
            });
        } catch (RejectedExecutionException busy) {
            reply(hook, unavailable(lang));
        }
    }

    private static void reply(InteractionHook hook, String message) {
        hook.editOriginal(message).setComponents(List.of()).setEmbeds(List.of()).setAllowedMentions(List.of()).queue();
    }

    private String text(String lang, String key, String fallback) {
        return t(lang, key, fallback, Map.of());
    }

    private String t(String lang, String key, String fallback, Map<String, ?> values) {
        String fullKey = "leveling." + key;
        String message = i18n.get().t(lang, fullKey);
        if (message.equals(fullKey)) message = fallback;
        for (var value : values.entrySet()) message = message.replace("{" + value.getKey() + "}", value.getValue().toString());
        return message;
    }

    private String denied(String lang) {
        return text(lang, "denied", "You do not have permission for this action, or it expired.");
    }

    private String unavailable(String lang) {
        return text(lang, "unavailable", "Leveling is unavailable. Try again shortly.");
    }

    private static Member memberOption(SlashCommandInteractionEvent event, boolean required) {
        OptionMapping option = event.getOption(CommandOptions.USER);
        Member result = option == null && !required ? event.getMember() : option == null ? null : option.getAsMember();
        if (result == null || result.getUser().isBot()) throw new IllegalArgumentException("Invalid member");
        return result;
    }

    private static boolean isAdminCommand(SlashCommandInteractionEvent event) {
        String sub = event.getSubcommandName();
        return CommandNames.CMD_XP.equals(event.getName()) || (CommandNames.CMD_LEVEL.equals(event.getName())
                && !CommandNames.LEVEL_INFO.equals(sub) && !CommandNames.LEVEL_REWARDS.equals(sub));
    }

    private static boolean isRoleCommand(SlashCommandInteractionEvent event) {
        String sub = event.getSubcommandName();
        return CommandNames.CMD_LEVEL.equals(event.getName()) && (CommandNames.LEVEL_REWARD_ADD.equals(sub)
                || CommandNames.LEVEL_REWARD_REMOVE.equals(sub) || CommandNames.LEVEL_SYNC_ROLES.equals(sub));
    }

    private static boolean isManager(Member member) {
        return DiscordRolePermissions.canManageSettings(member);
    }

    private static ThreadPoolExecutor workers(String name, int threads, int capacity) {
        return new ThreadPoolExecutor(threads, threads, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(capacity),
                Thread.ofPlatform().daemon().name(name + "-", 1)::unstarted);
    }

    @Override
    public void close() {
        requests.shutdownNow();
        images.shutdownNow();
        confirmations.clear();
        settingsPanel.close();
    }

    private record PendingReset(long guildId, long actorId, long revision, Instant expiresAt) {}
}
