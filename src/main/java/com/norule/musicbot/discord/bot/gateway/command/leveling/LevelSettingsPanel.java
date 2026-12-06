package com.norule.musicbot.discord.bot.gateway.command.leveling;

import com.norule.musicbot.discord.bot.service.leveling.DiscordLevelNotification;
import com.norule.musicbot.discord.bot.service.roles.DiscordRolePermissions;
import com.norule.musicbot.discord.bot.service.roles.RoleAssignmentFailure;
import com.norule.musicbot.domain.leveling.LevelOptions;
import com.norule.musicbot.domain.leveling.LevelRepository;
import com.norule.musicbot.domain.leveling.LevelSettings;
import com.norule.musicbot.domain.roles.RoleAssignmentReason;
import com.norule.musicbot.i18n.I18nService;
import com.norule.musicbot.service.leveling.LevelingService;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.events.interaction.ModalInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.StringSelectInteractionEvent;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.interactions.InteractionHook;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.ConcurrentModificationException;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import static com.norule.musicbot.discord.bot.gateway.command.leveling.LevelSettingsView.Page;
import static com.norule.musicbot.discord.bot.gateway.component.ComponentIds.LEVEL_SETTINGS_PREFIX;

final class LevelSettingsPanel {
    private static final Logger LOGGER = LoggerFactory.getLogger(LevelSettingsPanel.class);
    private static final int MAX_PANELS = 512;
    private static final long PANEL_SECONDS = 600;
    private static final long CONFIRM_SECONDS = 90;
    private final ConcurrentHashMap<String, Screen> screens = new ConcurrentHashMap<>();
    private final DiscordRolePermissions rolePermissions = new DiscordRolePermissions();
    private final Supplier<I18nService> i18n;
    private Supplier<String> dashboardBase = () -> "";
    private final Executor requests;

    LevelSettingsPanel(Supplier<I18nService> i18n, Executor requests) {
        this.i18n = i18n;
        this.requests = requests;
    }

    void initializeDashboard(Supplier<String> dashboardBase) {
        this.dashboardBase = dashboardBase;
    }

    void open(LevelingService service, Member actor, InteractionHook hook, String lang) {
        if (!manager(actor)) {
            hook.editOriginal(text(lang, "denied")).queue();
            return;
        }
        show(service, new Context(actor, 0, lang), hook, null, Page.HOME, 0, "", null);
    }

    boolean button(LevelingService service, ButtonInteractionEvent event, String lang) {
        String id = event.getComponentId();
        if (!id.startsWith(LEVEL_SETTINGS_PREFIX)) return false;
        if (service == null || !manager(event.getMember())) {
            event.reply(text(lang, "denied")).setEphemeral(true).queue();
            return true;
        }
        String[] command = parts(id);
        Screen screen = screen(command, event.getMember(), event.getMessageIdLong());
        if (screen == null) {
            event.reply(text(lang, "expired")).setEphemeral(true).queue();
            return true;
        }
        if (command.length == 3 && command[1].equals("form") && screen.pending == null) {
            var form = LevelSettingsForm.valueOf(command[2]);
            if (!screen.page.allows(form) || screen.busy.get()) {
                event.reply(text(lang, "expired")).setEphemeral(true).queue();
            } else {
                event.replyModal(form.modal(LEVEL_SETTINGS_PREFIX + screen.token + ":modal:" + form.name(),
                        screen.version.settings(), key -> text(lang, key))).queue();
            }
            return true;
        }
        Context context = new Context(event.getMember(), event.getChannel().getIdLong(), lang);
        event.deferEdit().queue(hook -> run(screen, context, hook, () -> {
            if (screen.pending != null) {
                String status = "";
                boolean confirm = command[1].equals("confirm");
                if (confirm) {
                    if (screen.confirmAttempted) {
                        feedback(hook, lang, "expired");
                        return;
                    }
                    screen.confirmAttempted = true;
                    status = screen.pending.change().apply(service, context);
                } else if (!command[1].equals("cancel")) {
                    throw new IllegalArgumentException("Unexpected confirmation action");
                }
                try {
                    show(service, context, hook, screen, screen.page, screen.index, status, null);
                } catch (ErrorResponseException failure) {
                    if (!confirm) throw failure;
                    LOGGER.warn("Discord could not refresh the saved leveling panel guild={} reason={}", context.guildId(),
                            failure.getErrorResponse());
                    feedback(hook, lang, "saved_refresh_failed");
                }
                return;
            }
            switch (command[1]) {
                case "reset" -> stageSettings(service, context, hook, screen, LevelSettings.DEFAULT, "confirm_defaults", "");
                case "test" -> testPrompt(service, context, hook, screen);
                case "home" -> show(service, context, hook, screen, Page.HOME, 0, "", null);
                case "refresh" -> show(service, context, hook, screen, screen.page, screen.index, "", null);
                case "list" -> show(service, context, hook, screen, screen.page, Integer.parseInt(command[2]), "", null);
                default -> throw new IllegalArgumentException("Unknown leveling panel action");
            }
        }));
        return true;
    }

    boolean select(LevelingService service, StringSelectInteractionEvent event, String lang) {
        String id = event.getComponentId();
        if (!id.startsWith(LEVEL_SETTINGS_PREFIX)) return false;
        if (service == null || !manager(event.getMember())) {
            event.reply(text(lang, "denied")).setEphemeral(true).queue();
            return true;
        }
        String[] command = parts(id);
        Screen screen = screen(command, event.getMember(), event.getMessageIdLong());
        if (screen == null || screen.pending != null || !command[1].equals("page") || event.getValues().size() != 1) {
            event.reply(text(lang, "expired")).setEphemeral(true).queue();
            return true;
        }
        Context context = new Context(event.getMember(), event.getChannel().getIdLong(), lang);
        event.deferEdit().queue(hook -> run(screen, context, hook, () -> show(service, context, hook, screen,
                Page.valueOf(event.getValues().getFirst()), 0, "", null)));
        return true;
    }

    boolean modal(LevelingService service, ModalInteractionEvent event, String lang) {
        if (!event.getModalId().startsWith(LEVEL_SETTINGS_PREFIX)) return false;
        if (service == null || !manager(event.getMember())) {
            event.reply(text(lang, "denied")).setEphemeral(true).queue();
            return true;
        }
        String[] command = parts(event.getModalId());
        Screen screen = event.getMessage() == null ? null : screen(command, event.getMember(), event.getMessage().getIdLong());
        if (screen == null || screen.pending != null || command.length != 3 || !command[1].equals("modal")) {
            event.reply(text(lang, "expired")).setEphemeral(true).queue();
            return true;
        }
        Context context = new Context(event.getMember(), event.getChannel().getIdLong(), lang);
        event.deferEdit().queue(hook -> run(screen, context, hook, () -> {
            var form = LevelSettingsForm.valueOf(command[2]);
            if (!screen.page.allows(form)) throw new IllegalArgumentException("Unexpected leveling form");
            applyForm(service, context, hook, screen, form, new LevelSettingsForm.Values(event));
        }));
        return true;
    }

    private void applyForm(LevelingService service, Context context, InteractionHook hook, Screen screen,
                           LevelSettingsForm form, LevelSettingsForm.Values values) {
        if (form == LevelSettingsForm.REWARD) {
            var operation = values.choice("operation", LevelSettingsForm.RewardOperation.class);
            if (operation == LevelSettingsForm.RewardOperation.ENABLE || operation == LevelSettingsForm.RewardOperation.DISABLE) {
                showRewardToggle(service, context, hook, screen, values.id("role_id"),
                        operation == LevelSettingsForm.RewardOperation.ENABLE);
                return;
            }
            boolean add = operation == LevelSettingsForm.RewardOperation.ADD;
            var reward = new LevelRepository.Reward(values.integer("level"), values.id("role_id"));
            var expected = screen.rules.stream().map(LevelRepository.RewardRule::reward).toList();
            if (service.settings(context.guildId()).revision() != screen.version.revision()
                    || !service.rewards(context.guildId()).equals(expected)) {
                throw new RoleAssignmentFailure(RoleAssignmentReason.SETTINGS_CHANGED, reward.roleId(),
                        context.guild().getRoleById(reward.roleId()));
            }
            rolePermissions.editReward(context.guild(), context.actor(), reward.roleId(), add);
            if (!add && !expected.contains(reward)) throw new IllegalArgumentException("Unknown reward");
            Pending pending = new Pending(text(context.lang(), add ? "confirm_reward_add" : "confirm_reward_remove")
                    + "\n" + LevelSettingsView.reward(reward), (current, actor) -> {
                        rolePermissions.editReward(actor.guild(), actor.actor(), reward.roleId(), add);
                        current.updateReward(actor.guildId(), actor.actor().getIdLong(), screen.version.revision(), expected, reward, add);
                        return text(actor.lang(), "saved");
                    });
            show(service, context, hook, screen, screen.page, screen.index, "", pending);
            return;
        }
        requireCurrent(service, context, screen);
        LevelSettings before = screen.version.settings();
        LevelSettings next = form.apply(before, values);
        validateSettings(context, before, next);
        if (!next.equals(before) && (form == LevelSettingsForm.FORMULA || form == LevelSettingsForm.REWARD_MODE
                || next.enabled() != before.enabled() || form == LevelSettingsForm.DESTINATION || form == LevelSettingsForm.MULTIPLIER_ADD
                || form == LevelSettingsForm.MULTIPLIER_REMOVE || form == LevelSettingsForm.MULTIPLIER_CAP)) {
            String details = switch (form) {
                case MULTIPLIER_ADD -> new LevelSettingsView(key -> text(context.lang(), key))
                        .multiplier(next.options().multipliers().size() - 1, next.options().multipliers().getLast());
                case MULTIPLIER_REMOVE -> {
                    int index = values.integer("index") - 1;
                    yield new LevelSettingsView(key -> text(context.lang(), key)).multiplier(index, before.options().multipliers().get(index));
                }
                default -> form.fields(next).stream().map(field -> text(context.lang(), field.key()) + " · "
                        + field.display(key -> text(context.lang(), key))).collect(java.util.stream.Collectors.joining("\n"));
            };
            stageSettings(service, context, hook, screen, next, "confirm_changes", details);
        } else {
            save(service, context, screen, next);
            show(service, context, hook, screen, screen.page, screen.index, text(context.lang(), "saved"), null);
        }
    }

    private void showRewardToggle(LevelingService service, Context context, InteractionHook hook, Screen screen, long roleId,
                                  boolean enabled) {
        var rule = screen.rules.stream().filter(item -> item.reward().roleId() == roleId).findFirst().orElseThrow(() ->
                new IllegalArgumentException("Unknown reward"));
        requireCurrent(service, context, screen);
        rolePermissions.editReward(context.guild(), context.actor(), roleId, enabled);
        Pending pending = new Pending(text(context.lang(), enabled ? "confirm_reward_enable" : "confirm_reward_disable")
                + "\n" + LevelSettingsView.reward(rule.reward()), (current, actor) -> {
                    rolePermissions.editReward(actor.guild(), actor.actor(), roleId, enabled);
                    current.setRewardEnabled(actor.guildId(), actor.actor().getIdLong(), screen.version.revision(), rule, enabled);
                    return text(actor.lang(), "saved");
                });
        show(service, context, hook, screen, screen.page, screen.index, "", pending);
    }

    private void stageSettings(LevelingService service, Context context, InteractionHook hook, Screen screen,
                               LevelSettings next, String prompt, String details) {
        requireCurrent(service, context, screen);
        LevelSettings before = screen.version.settings();
        validateSettings(context, before, next);
        String confirmation = text(context.lang(), prompt);
        if (!details.isBlank()) confirmation += "\n\n" + details;
        if (!before.formula().equals(next.formula())) {
            var impact = service.previewFormula(context.guildId(), next.formula());
            confirmation += "\n" + text(context.lang(), "formula_impact").replace("{members}", Long.toString(impact.members()))
                    .replace("{increases}", Long.toString(impact.increases())).replace("{decreases}", Long.toString(impact.decreases()));
        }
        Pending pending = new Pending(confirmation, (current, actor) -> {
            save(current, actor, screen, next);
            return text(actor.lang(), "saved");
        });
        show(service, context, hook, screen, screen.page, screen.index, "", pending);
    }

    private void save(LevelingService service, Context context, Screen screen, LevelSettings next) {
        requireCurrent(service, context, screen);
        validateSettings(context, screen.version.settings(), next);
        service.saveSettings(context.guildId(), context.actor().getIdLong(), screen.version.revision(), next);
    }

    private void testPrompt(LevelingService service, Context context, InteractionHook hook, Screen screen) {
        requireCurrent(service, context, screen);
        var notice = screen.version.settings().notification();
        if (notice.destination() == LevelSettings.Destination.OFF) {
            show(service, context, hook, screen, screen.page, screen.index, text(context.lang(), "test_off"), null);
            return;
        }
        String target = switch (notice.destination()) {
            case ORIGINAL -> "<#" + context.channelId() + ">";
            case CHANNEL -> "<#" + notice.channelId() + ">";
            case OFF -> throw new IllegalStateException("Notification disabled");
        };
        Pending pending = new Pending(text(context.lang(), "confirm_test").replace("{target}", target),
                (current, actor) -> sendTest(current, actor, screen));
        show(service, context, hook, screen, screen.page, screen.index, "", pending);
    }

    private String sendTest(LevelingService service, Context context, Screen screen) {
        requireCurrent(service, context, screen);
        var settings = screen.version.settings();
        var notice = settings.notification();
        long target = notice.destination() == LevelSettings.Destination.CHANNEL ? notice.channelId() : context.channelId();
        try {
            if (!DiscordLevelNotification.guildChannel(context.guild(), target).canTalk(context.actor())) {
                throw new DiscordLevelNotification.DeliveryFailure(LevelRepository.NoticeReason.DISCORD_PERMISSION);
            }
            var sample = DiscordLevelNotification.sample(notice, context.actor(), settings.formula(), i18n.get(), context.lang());
            String eventId = "leveling-test:" + context.guildId() + ":" + screen.token;
            var sent = DiscordLevelNotification.send(context.guild(), notice, target, sample,
                    eventId, () -> manager(context.actor()))
                    .get(12, TimeUnit.SECONDS);
            DiscordLevelNotification.deleteLater(sent, notice, eventId);
            return text(context.lang(), "test_sent");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return text(context.lang(), "failed");
        } catch (java.util.concurrent.TimeoutException | java.util.concurrent.ExecutionException | RuntimeException failure) {
            String reason = DiscordLevelNotification.failureReason(failure).name().toLowerCase(Locale.ROOT);
            return text(context.lang(), "test_failed").replace("{reason}", text(context.lang(), "notice_reason_" + reason));
        }
    }

    private void validateSettings(Context context, LevelSettings before, LevelSettings next) {
        var notice = next.notification();
        if (!notice.equals(before.notification()) && notice.destination() == LevelSettings.Destination.CHANNEL) {
            DiscordLevelNotification.checkChannel(DiscordLevelNotification.guildChannel(context.guild(), notice.channelId()), notice.embed());
        }
        if (before.rewardMode() != next.rewardMode()) rolePermissions.manager(context.actor());
        for (long id : next.excludedChannels()) {
            if (!before.excludedChannels().contains(id) && !ownChannel(context.guild(), id)) {
                throw new IllegalArgumentException("Unknown channel");
            }
        }
        for (long id : next.excludedRoles()) {
            if (!before.excludedRoles().contains(id) && context.guild().getRoleById(id) == null) {
                throw new IllegalArgumentException("Unknown role");
            }
        }
        for (var multiplier : next.options().multipliers()) {
            if (!before.options().multipliers().contains(multiplier)) validateMultiplier(context.guild(), multiplier);
        }
    }

    private static boolean ownChannel(Guild guild, long id) {
        return guild.getGuildChannelById(id) != null || guild.getThreadChannelById(id) != null;
    }

    private static void validateMultiplier(Guild guild, LevelOptions.Multiplier multiplier) {
        boolean valid = switch (multiplier.scope()) {
            case ROLE -> guild.getRoleById(multiplier.target()) != null;
            case CHANNEL -> ownChannel(guild, multiplier.target());
            case VOICE_CHANNEL -> guild.getVoiceChannelById(multiplier.target()) != null || guild.getStageChannelById(multiplier.target()) != null;
            default -> true;
        };
        if (!valid) throw new IllegalArgumentException("Unknown multiplier target");
    }

    private static void requireCurrent(LevelingService service, Context context, Screen screen) {
        if (service.settings(context.guildId()).revision() != screen.version.revision()) throw new ConcurrentModificationException();
    }

    private void show(LevelingService service, Context context, InteractionHook hook, Screen previous, Page page, int index,
                      String status, Pending pending) {
        Screen next = new Screen(UUID.randomUUID().toString(), context.guildId(), context.actor().getIdLong(),
                page, index, pending == null ? service.settings(context.guildId()) : previous.version,
                pending == null ? service.rewardRules(context.guildId()) : previous.rules,
                Instant.now().plusSeconds(pending == null ? PANEL_SECONDS : CONFIRM_SECONDS), pending);
        if (previous != null) next.messageId = previous.messageId;
        var notices = page == Page.NOTIFICATIONS && pending == null ? service.recentNotices(context.guildId())
                : List.<LevelRepository.NoticeResult>of();
        var rules = page == Page.REWARDS && pending == null ? next.rules.stream()
                .map(rule -> rolePermissions.inspectReward(context.guild(), rule)).toList() : next.rules;
        var panel = new LevelSettingsView(key -> text(context.lang(), key))
                .render(next.token, page, index, next.version, rules, notices, dashboard(context.guildId()),
                        status, pending == null ? null : pending.prompt());
        synchronized (screens) {
            cleanupExpiredRequests(Instant.now());
            if (previous == null && screens.size() >= MAX_PANELS) throw new RejectedExecutionException("Leveling panel limit reached");
            screens.put(next.token, next);
        }
        try {
            next.messageId = hook.editOriginal("").setEmbeds(panel.embed()).setComponents(panel.rows())
                    .setAllowedMentions(List.of()).timeout(8, TimeUnit.SECONDS).complete().getIdLong();
            if (previous != null) screens.remove(previous.token, previous);
        } catch (RuntimeException failure) {
            screens.remove(next.token, next);
            throw failure;
        }
    }

    private void run(Screen screen, Context context, InteractionHook hook, Runnable action) {
        try {
            requests.execute(() -> {
                if (screens.get(screen.token) != screen || !screen.expiresAt.isAfter(Instant.now())
                        || !screen.busy.compareAndSet(false, true)) {
                    feedback(hook, context.lang(), "expired");
                    return;
                }
                try {
                    if (!manager(context.actor())) {
                        feedback(hook, context.lang(), "denied");
                    } else {
                        action.run();
                    }
                } catch (ConcurrentModificationException stale) {
                    if (screen.pending != null) {
                        // The confirmation must not become usable again with a newer revision.
                        feedback(hook, context.lang(), "stale_confirmation");
                    } else {
                        feedback(hook, context.lang(), "stale");
                    }
                } catch (RoleAssignmentFailure failure) {
                    // These checks run before a write. The same confirmation can be retried after a permission fix.
                    if (failure.reason() != RoleAssignmentReason.SETTINGS_CHANGED) screen.confirmAttempted = false;
                    roleFeedback(hook, context.lang(), failure);
                } catch (LevelSettings.VoiceNumber.Invalid invalid) {
                    var field = invalid.field();
                    String template = text(context.lang(), invalid.invalidInteger() ? "voice_invalid_integer"
                            : field == LevelSettings.VoiceNumber.SETTLEMENT_SECONDS ? "voice_invalid_seconds" : "voice_invalid_range");
                    String message = LevelSettingsForm.voiceRange(template, field)
                            .replace("{field}", text(context.lang(), LevelSettingsForm.voiceKey(field)));
                    hook.sendMessage(message + "\n" + text(context.lang(), "voice_edit_again"))
                            .setEphemeral(true).setAllowedMentions(List.of()).queue();
                } catch (DiscordLevelNotification.DeliveryFailure failure) {
                    feedback(hook, context.lang(), "notice_reason_" + failure.reason().name().toLowerCase(Locale.ROOT));
                } catch (ErrorResponseException failure) {
                    LOGGER.warn("Discord rejected leveling settings interaction guild={} reason={}", context.guildId(),
                            failure.getErrorResponse());
                    roleFeedback(hook, context.lang(), new RoleAssignmentFailure(RoleAssignmentReason.DISCORD_API, 0, null));
                } catch (IllegalArgumentException | DateTimeException invalid) {
                    feedback(hook, context.lang(), "invalid");
                } catch (RuntimeException failure) {
                    LOGGER.warn("Leveling settings operation failed in guild {}", context.guildId());
                    feedback(hook, context.lang(), "failed");
                } finally {
                    screen.busy.set(false);
                }
            });
        } catch (RejectedExecutionException busy) {
            feedback(hook, context.lang(), "failed");
        }
    }

    private Screen screen(String[] command, Member actor, long messageId) {
        if (command.length < 2) return null;
        Screen screen = screens.get(command[0]);
        return screen != null && screen.guildId == actor.getGuild().getIdLong() && screen.actorId == actor.getIdLong()
                && screen.messageId == messageId && screen.expiresAt.isAfter(Instant.now()) ? screen : null;
    }

    private static String[] parts(String id) {
        return id.substring(LEVEL_SETTINGS_PREFIX.length()).split(":", 3);
    }

    private String dashboard(long guildId) {
        String base = dashboardBase.get();
        if (base == null || base.isBlank()) return "";
        try {
            URI url = URI.create(base.strip());
            if (url.getHost() == null || url.getUserInfo() != null || url.getQuery() != null || url.getFragment() != null
                    || !("https".equalsIgnoreCase(url.getScheme()) || "http".equalsIgnoreCase(url.getScheme()))) return "";
            String link = base.strip().replaceFirst("/+$", "") + "/?guild=" + guildId + "#leveling";
            return link.length() <= 512 ? link : "";
        } catch (IllegalArgumentException invalid) {
            return "";
        }
    }

    String text(String lang, String key) {
        String fullKey = key.startsWith("role_assignment.") ? key : "leveling.panel." + key;
        String translated = i18n.get().t(lang, fullKey);
        return translated.isBlank() || translated.equals(fullKey) ? "—" : translated;
    }

    private void feedback(InteractionHook hook, String lang, String key) {
        hook.sendMessage(text(lang, key)).setEphemeral(true).setAllowedMentions(List.of()).queue();
    }

    private void roleFeedback(InteractionHook hook, String lang, RoleAssignmentFailure failure) {
        hook.sendMessage(failure.text(i18n.get(), lang, true)).setEphemeral(true).setAllowedMentions(List.of()).queue();
    }

    void cleanupExpiredRequests(Instant now) {
        screens.values().removeIf(screen -> !screen.expiresAt.isAfter(now) && !screen.busy.get());
    }

    void close() {
        screens.clear();
    }

    static boolean manager(Member actor) {
        return DiscordRolePermissions.canManageSettings(actor);
    }

    private record Context(Member actor, long channelId, String lang) {
        Guild guild() { return actor.getGuild(); }
        long guildId() { return guild().getIdLong(); }
    }

    @FunctionalInterface
    private interface Change {
        String apply(LevelingService service, Context context);
    }

    private record Pending(String prompt, Change change) {}

    private static final class Screen {
        private final String token;
        private final long guildId;
        private final long actorId;
        private final Page page;
        private final int index;
        private final LevelRepository.SettingsVersion version;
        private final List<LevelRepository.RewardRule> rules;
        private final Instant expiresAt;
        private final Pending pending;
        private final AtomicBoolean busy = new AtomicBoolean();
        private volatile long messageId;
        // Accessed by the worker holding busy.
        private boolean confirmAttempted;

        private Screen(String token, long guildId, long actorId, Page page, int index, LevelRepository.SettingsVersion version,
                       List<LevelRepository.RewardRule> rules, Instant expiresAt, Pending pending) {
            this.token = token;
            this.guildId = guildId;
            this.actorId = actorId;
            this.page = page;
            this.index = index;
            this.version = version;
            this.rules = rules;
            this.expiresAt = expiresAt;
            this.pending = pending;
        }
    }
}
