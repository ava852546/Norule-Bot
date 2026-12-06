package com.norule.musicbot.discord.bot.gateway.command.settings;

import com.norule.musicbot.ModerationService;
import com.norule.musicbot.config.GuildSettingsService;
import com.norule.musicbot.discord.bot.app.MusicCommandService;
import com.norule.musicbot.discord.bot.gateway.DeferredInteractionResponse;
import com.norule.musicbot.discord.bot.service.wordchain.WordChainStateRepository.WordChainWriteException;
import com.norule.musicbot.domain.wordchain.WordChainStatusSnapshot;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.components.label.Label;
import net.dv8tion.jda.api.components.textinput.TextInput;
import net.dv8tion.jda.api.components.textinput.TextInputStyle;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.events.interaction.ModalInteractionEvent;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.EntitySelectInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.GenericComponentInteractionCreateEvent;
import net.dv8tion.jda.api.events.interaction.component.StringSelectInteractionEvent;
import net.dv8tion.jda.api.interactions.InteractionHook;
import net.dv8tion.jda.api.interactions.callbacks.IMessageEditCallback;
import net.dv8tion.jda.api.interactions.callbacks.IReplyCallback;
import net.dv8tion.jda.api.modals.Modal;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.EnumSet;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static com.norule.musicbot.discord.bot.gateway.component.ComponentIds.SETTINGS_PANEL_PREFIX;
import static com.norule.musicbot.discord.bot.gateway.component.ComponentIds.SETTINGS_PREFIX;

final class SettingsPanel {
    private static final Logger LOGGER = LoggerFactory.getLogger(SettingsPanel.class);
    private static final int MAX_SESSIONS = 1024;
    private static final String PANEL = "settings.panel.";
    private static final Map<String, SettingsPage> PAGES = EnumSet.allOf(SettingsPage.class).stream()
            .collect(java.util.stream.Collectors.toUnmodifiableMap(Enum::name, page -> page));
    private static final Map<String, SettingsForm> FORMS = EnumSet.allOf(SettingsForm.class).stream()
            .collect(java.util.stream.Collectors.toUnmodifiableMap(Enum::name, form -> form));

    private final MusicCommandService owner;
    private final SettingsView view;
    private final SettingsChanges changes;
    private final Map<String, SettingsSession> sessions = new ConcurrentHashMap<>();

    SettingsPanel(MusicCommandService owner) {
        this.owner = owner;
        this.view = new SettingsView(owner::i18nService, owner.moderationService(),
                () -> owner.runtimeConfigSnapshot().getDefaultNotifications());
        this.changes = new SettingsChanges(owner, view);
    }

    void initializeDashboard(Supplier<String> dashboardBase) {
        view.initializeDashboard(dashboardBase);
    }

    void cleanupExpiredRequests(Instant now) {
        Instant cutoff = now == null ? Instant.now() : now;
        sessions.values().removeIf(session -> session.expired(cutoff));
    }

    void open(SlashCommandInteractionEvent event, String lang) {
        if (event.getGuild() == null) {
            reply(event, lang, "general.only_guild");
            return;
        }
        if (!canManage(event)) {
            missingPermission(event, lang);
            return;
        }
        var session = new SettingsSession(UUID.randomUUID().toString().replace("-", ""),
                event.getGuild().getIdLong(), event.getUser().getIdLong(), Instant.now());
        synchronized (sessions) {
            cleanupExpiredRequests(session.createdAt);
            if (sessions.size() >= MAX_SESSIONS) {
                reply(event, lang, PANEL + "capacity");
                return;
            }
            sessions.put(session.token, session);
        }
        event.deferReply(true).deadline(ackDeadline(event)).queue(hook -> {
            try {
                show(session, session.screen, event, lang, hook, null, true);
            } catch (RuntimeException failure) {
                sessions.remove(session.token, session);
                feedback(hook, unexpected(event, lang, failure));
            }
        }, failure -> sessions.remove(session.token, session));
    }

    boolean component(GenericComponentInteractionCreateEvent event, String lang) {
        return route(event, event.getComponentId(), event.getMessage(), lang);
    }

    boolean modal(ModalInteractionEvent event, String lang) {
        return route(event, event.getModalId(), event.getMessage(), lang);
    }

    private <T extends IReplyCallback & IMessageEditCallback> boolean route(T event, String id, Message message, String lang) {
        if (!id.startsWith(SETTINGS_PREFIX)) return false;
        if (!canManage(event)) {
            missingPermission(event, lang);
            return true;
        }
        if (!id.startsWith(SETTINGS_PANEL_PREFIX)) {
            reply(event, lang, PANEL + "expired");
            return true;
        }
        String[] parts = id.substring(SETTINGS_PANEL_PREFIX.length()).split(":", 3);
        SettingsSession session = parts.length == 3 ? sessions.get(parts[0]) : null;
        if (session == null) {
            reply(event, lang, PANEL + "expired");
            return true;
        }
        var admission = session.claim(Instant.now(), event.getGuild().getIdLong(), event.getUser().getIdLong(),
                message == null ? 0 : message.getIdLong(), parts[1], event.getIdLong(), event.isAcknowledged());
        if (admission != SettingsSession.Admission.ACCEPTED) {
            switch (admission) {
                case EXPIRED -> reply(event, lang, PANEL + "expired");
                case WRONG_ACTOR -> reply(event, lang, "delete.only_requester");
                case STALE -> reply(event, lang, PANEL + "stale");
                case BUSY -> reply(event, lang, PANEL + "busy");
                case DUPLICATE -> { }
                default -> throw new IllegalStateException("Unexpected admission " + admission);
            }
            return true;
        }
        try {
            String action = parts[2];
            switch (event) {
                case ButtonInteractionEvent button -> button(button, session, action, lang);
                case StringSelectInteractionEvent select -> select(select, session, action, lang);
                case EntitySelectInteractionEvent select -> entity(select, session, action, lang);
                case ModalInteractionEvent modal -> submit(modal, session, action, lang);
                default -> reject(event, session, lang, PANEL + "invalid");
            }
        } catch (RuntimeException failure) {
            release(session);
            if (!event.isAcknowledged()) event.reply(unexpected(event, lang, failure)).setEphemeral(true).queue();
        }
        return true;
    }

    private void button(ButtonInteractionEvent event, SettingsSession session, String action, String lang) {
        var screen = session.screen;
        if (action.startsWith("open:") && screen.form() == null) {
            SettingsForm form = FORMS.get(action.substring("open:".length()));
            if (form != null && screen.page().forms.contains(form)) {
                openEditor(event, session, form, lang);
                return;
            }
        }
        switch (action) {
            case "home" -> navigate(event, session, SettingsPage.OVERVIEW, 0, lang);
            case "refresh", "cancel" -> navigate(event, session, screen.page(), screen.index(), lang);
            case "prev", "next" -> {
                if (screen.form() != null) reject(event, session, lang, PANEL + "invalid");
                else navigate(event, session, screen.page(), screen.index() + ("next".equals(action) ? 1 : -1), lang);
            }
            case "enable", "disable" -> {
                if (screen.form() == null || screen.form().kind != SettingsForm.Kind.BOOLEAN) {
                    reject(event, session, lang, PANEL + "invalid");
                    return;
                }
                save(event, session, lang, () -> changes.toggle(event.getGuild(), screen.form(), "enable".equals(action),
                        screen.version(), lang));
            }
            case "confirm" -> {
                if (screen.confirmation() == null || screen.form() == null) {
                    reject(event, session, lang, PANEL + "invalid");
                    return;
                }
                save(event, session, lang, () -> changes.confirm(session.guildId, screen.form(), screen.confirmation(), screen.version(), lang));
            }
            default -> reject(event, session, lang, PANEL + "invalid");
        }
    }

    private void openEditor(ButtonInteractionEvent event, SettingsSession session, SettingsForm form, String lang) {
        var screen = session.screen;
        if (form.kind == SettingsForm.Kind.RELOAD) {
            save(event, session, lang, () -> {
                owner.settingsService().reload(session.guildId);
                owner.moderationService().reload(session.guildId);
                return CompletableFuture.completedFuture(view.text(owner.lang(session.guildId), "settings.reload_done"));
            });
        } else if (form.opensModal()) {
            openModal(event, session, form, lang);
        } else {
            transition(event, session, lang, () -> new SettingsSession.Screen(screen.revision() + 1,
                    screen.page(), screen.index(), form, form.kind == SettingsForm.Kind.CONFIRM ? form.name() : null,
                    owner.settingsService().getSettings(session.guildId)));
        }
    }

    private void select(StringSelectInteractionEvent event, SettingsSession session, String action, String lang) {
        var screen = session.screen;
        String value = event.getValues().size() == 1 ? event.getValues().getFirst() : "";
        SettingsPage page = PAGES.get(value);
        if ("page".equals(action) && screen.form() == null && page != null) {
            navigate(event, session, page, page == screen.page() ? screen.index() : 0, lang);
            return;
        }
        if ("stored-filter".equals(action) && (screen.form() == SettingsForm.REMOVE_CHANNEL
                || screen.form() == SettingsForm.REMOVE_ROLE)) {
            save(event, session, lang, () -> {
                try {
                    return changes.filter(session.guildId, screen.form(), Long.parseUnsignedLong(value), lang);
                } catch (NumberFormatException invalid) {
                    throw new SettingsChanges.Rejected(view.text(lang, PANEL + "invalid"));
                }
            });
            return;
        }
        if (!"value".equals(action) || screen.form() == null || screen.confirmation() != null) {
            reject(event, session, lang, PANEL + "invalid");
            return;
        }
        SettingsForm selected = FORMS.get(value);
        if (screen.form() == SettingsForm.MODULE && selected != null && SettingsView.MODULES.contains(selected)) {
            transition(event, session, lang, () -> new SettingsSession.Screen(screen.revision() + 1, screen.page(),
                    screen.index(), selected, null, owner.settingsService().getSettings(session.guildId)));
        } else if (screen.form() == SettingsForm.RESET && SettingsView.RESETS.contains(value)) {
            transition(event, session, lang, () -> new SettingsSession.Screen(screen.revision() + 1, screen.page(),
                    screen.index(), screen.form(), value, owner.settingsService().getSettings(session.guildId)));
        } else {
            save(event, session, lang, () -> changes.choice(session.guildId, screen.form(), value, screen.version(), lang));
        }
    }

    private void entity(EntitySelectInteractionEvent event, SettingsSession session, String action, String lang) {
        var screen = session.screen;
        SettingsForm form = screen.form();
        if (!"entity".equals(action) || form == null || !form.isEntity() || screen.confirmation() != null
                || event.getValues().size() != 1) {
            reject(event, session, lang, PANEL + "invalid");
            return;
        }
        switch (form.kind) {
            case USER -> {
                var users = event.getMentions().getUsers();
                if (users.size() != 1) reject(event, session, lang, "settings.log_settings.user_required");
                else save(event, session, lang, () -> changes.filter(session.guildId, form, users.getFirst().getIdLong(), lang));
            }
            case ROLE -> {
                var roles = event.getMentions().getRoles();
                if (roles.size() != 1 || event.getGuild().getRoleById(roles.getFirst().getIdLong()) == null) {
                    reject(event, session, lang, PANEL + "unavailable_role");
                } else {
                    save(event, session, lang, () -> changes.filter(session.guildId, form, roles.getFirst().getIdLong(), lang));
                }
            }
            default -> {
                var channels = event.getMentions().getChannels();
                if (channels.size() != 1 || !form.acceptsChannel(channels.getFirst().getType())) {
                    reject(event, session, lang, PANEL + "unavailable_channel");
                } else {
                    save(event, session, lang, () -> changes.channel(event.getGuild(), form,
                            channels.getFirst().getIdLong(), screen.version(), lang));
                }
            }
        }
    }

    private void openModal(ButtonInteractionEvent event, SettingsSession session, SettingsForm form, String lang) {
        var version = owner.settingsService().getSettings(session.guildId);
        var ticket = new SettingsSession.ModalTicket(++session.nextModal, form, version);
        String modalId = SettingsView.idPrefix(session, session.screen.revision()) + "modal:" + ticket.number();
        Modal.Builder modal = Modal.create(modalId, SettingsView.limit(view.text(lang, form.label), 45));
        if (form.kind == SettingsForm.Kind.TEMPLATE) {
            var notifications = version.getNotifications();
            var input = TextInput.create("value", TextInputStyle.PARAGRAPH).setMaxLength(1000);
            String template = SettingsChanges.templateValue(form, notifications);
            if (template != null && !template.isBlank() && template.length() <= 1000) input.setValue(template);
            String guide = SettingsChanges.isMemberTemplate(form)
                    ? view.text(lang, "settings.template_member_placeholders_short") : "{user} {channel} {from} {to}";
            modal.addComponents(Label.of(view.text(lang, "settings.template_modal_label"), input.setPlaceholder(guide).build()));
            if (SettingsChanges.isMemberTemplate(form)) {
                int color = form == SettingsForm.JOIN_TEMPLATE ? notifications.getMemberJoinColor() : notifications.getMemberLeaveColor();
                modal.addComponents(Label.of(view.text(lang, "settings.template_modal_color_label"),
                        TextInput.create("color", TextInputStyle.SHORT).setRequired(false)
                                .setMaxLength(9).setPlaceholder(SettingsView.color(color)).build()));
            }
        } else if (form == SettingsForm.ROOM_LIMIT) {
            modal.addComponents(Label.of(view.text(lang, PANEL + "limit_label"), TextInput.create("value", TextInputStyle.SHORT)
                    .setMaxLength(2).setValue(Integer.toString(version.getPrivateRoom().getUserLimit())).build()));
        } else {
            modal.addComponents(Label.of(view.text(lang, "settings.log_settings.prefix"), TextInput.create("value", TextInputStyle.SHORT)
                    .setMaxLength(50).setPlaceholder(view.text(lang, "settings.log_settings.prefix_placeholder")).build()));
        }
        session.modal = ticket;
        event.replyModal(modal.build()).deadline(ackDeadline(event)).queue(ignored -> release(session), failure -> {
            session.modal = null;
            release(session);
        });
    }

    private void submit(ModalInteractionEvent event, SettingsSession session, String action, String lang) {
        var ticket = session.modal;
        if (ticket == null || !action.equals("modal:" + ticket.number())) {
            reject(event, session, lang, PANEL + "stale");
            return;
        }
        session.modal = null;
        var value = event.getValue("value");
        var color = event.getValue("color");
        save(event, session, lang, () -> changes.text(event.getGuild(), ticket.form(),
                value == null ? "" : value.getAsString(), color == null ? "" : color.getAsString(), ticket.version(), lang));
    }

    private <T extends IMessageEditCallback & IReplyCallback> void navigate(T event, SettingsSession session,
                                                                              SettingsPage page, int index, String lang) {
        transition(event, session, lang, () -> new SettingsSession.Screen(session.screen.revision() + 1, page, index, null, null, null));
    }

    private <T extends IMessageEditCallback & IReplyCallback> void transition(T event, SettingsSession session, String lang,
                                                                              Supplier<SettingsSession.Screen> next) {
        acknowledge(event, session, lang, hook -> show(session, next.get(), event, lang, hook, null, false));
    }

    private <T extends IMessageEditCallback & IReplyCallback> void save(T event, SettingsSession session, String lang,
                                                                        Supplier<CompletableFuture<String>> save) {
        var previous = session.screen;
        var next = new SettingsSession.Screen(previous.revision() + 1, previous.page(), previous.index(), null, null, null);
        acknowledge(event, session, lang, hook -> {
            CompletableFuture<String> work;
            try {
                work = save.get();
            } catch (RuntimeException failure) {
                work = CompletableFuture.failedFuture(failure);
            }
            work.whenComplete((notice, failure) -> {
                try {
                    String message = failure == null ? notice : failureMessage(event, lang, failure);
                    show(session, next, event, lang, hook, message, false);
                } catch (RuntimeException renderFailure) {
                    release(session);
                    feedback(hook, unexpected(event, lang, renderFailure));
                }
            });
        });
    }

    private <T extends IMessageEditCallback & IReplyCallback> void acknowledge(T event, SettingsSession session, String lang,
                                                                              java.util.function.Consumer<InteractionHook> work) {
        event.deferEdit().deadline(ackDeadline(event)).queue(hook -> {
            try {
                owner.scheduler().execute(() -> {
                    try {
                        if (session.expired(Instant.now())) throw new SettingsChanges.Rejected(view.text(lang, PANEL + "expired"));
                        if (!canManage(event)) throw new SettingsChanges.Rejected(permissionMessage(lang));
                        work.accept(hook);
                    } catch (RuntimeException failure) {
                        release(session);
                        feedback(hook, failureMessage(event, lang, failure));
                    }
                });
            } catch (RuntimeException failure) {
                release(session);
                feedback(hook, unexpected(event, lang, failure));
            }
        }, failure -> release(session));
    }

    private void show(SettingsSession session, SettingsSession.Screen next, IReplyCallback event, String requestLanguage, InteractionHook hook,
                      String notice, boolean opening) {
        CompletableFuture<WordChainStatusSnapshot> status = next.page() == SettingsPage.WORD_CHAIN
                ? changes.wordStatus(session.guildId).copy().orTimeout(5, TimeUnit.SECONDS)
                : CompletableFuture.completedFuture(null);
        status.whenComplete((word, failure) -> {
            try {
                if (failure != null) LOGGER.warn("Could not read word chain settings for guild {}", session.guildId);
                var settings = owner.settingsService().getSettings(session.guildId);
                String lang = settings.getLanguage();
                var rendered = view.render(session, next, event.getGuild(), settings, word, lang, notice);
                hook.editOriginalEmbeds(rendered.embed()).setComponents(rendered.rows())
                        .setAllowedMentions(java.util.List.of()).deadline(System.currentTimeMillis() + 10_000)
                        .queue(message -> {
                            synchronized (session) {
                                session.messageId = message.getIdLong();
                                session.screen = new SettingsSession.Screen(next.revision(), next.page(), rendered.index(),
                                        next.form(), next.confirmation(), next.version());
                                session.modal = null;
                                session.busy = false;
                            }
                        }, error -> {
                            if (opening) sessions.remove(session.token, session);
                            release(session);
                            LOGGER.warn("Could not update settings panel: guildId={} id={} reason={}", session.guildId,
                                    event.getId(), DeferredInteractionResponse.failureReason(error, false));
                            feedback(hook, errorReference(event, lang));
                        });
            } catch (RuntimeException error) {
                if (opening) sessions.remove(session.token, session);
                release(session);
                feedback(hook, unexpected(event, requestLanguage, error));
            }
        });
    }

    private boolean canManage(IReplyCallback event) {
        Guild guild = event.getGuild();
        if (guild == null) return false;
        var latest = guild.getMemberById(event.getUser().getIdLong());
        return owner.has(event.getMember(), Permission.MANAGE_SERVER)
                && (latest == null || owner.has(latest, Permission.MANAGE_SERVER));
    }

    private void missingPermission(IReplyCallback event, String lang) {
        event.reply(permissionMessage(lang)).setEphemeral(true).queue();
    }

    private String permissionMessage(String lang) {
        return view.translate(lang, "general.missing_permissions", Map.of("permissions", view.text(lang, PANEL + "manage_server")));
    }

    private void reject(IReplyCallback event, SettingsSession session, String lang, String key) {
        release(session);
        reply(event, lang, key);
    }

    private void reply(IReplyCallback event, String lang, String key) {
        event.reply(view.text(lang, key)).setEphemeral(true).queue();
    }

    private String failureMessage(IReplyCallback event, String lang, Throwable error) {
        Throwable cause = error instanceof CompletionException && error.getCause() != null ? error.getCause() : error;
        if (cause instanceof SettingsChanges.Rejected rejected) return rejected.getMessage();
        if (cause instanceof GuildSettingsService.SettingsWriteException
                || cause instanceof ModerationService.NumberChainWriteException || cause instanceof WordChainWriteException) {
            LOGGER.warn("Could not persist settings for interaction {}", event.getId());
            return view.text(lang, PANEL + "write_failed");
        }
        return unexpected(event, lang, cause);
    }

    private String unexpected(IReplyCallback event, String lang, Throwable failure) {
        LOGGER.error("Settings interaction failed: id={}", event.getId(), failure);
        return errorReference(event, lang);
    }

    private String errorReference(IReplyCallback event, String lang) {
        return view.translate(lang, PANEL + "failed", Map.of("id", event.getId()));
    }

    private static void feedback(InteractionHook hook, String message) {
        if (hook.isExpired()) return;
        hook.sendMessage(message).setEphemeral(true).setAllowedMentions(java.util.List.of())
                .deadline(Math.min(hook.getExpirationTimestamp(), System.currentTimeMillis() + 10_000))
                .queue(ignored -> {}, ignored -> {});
    }

    private static void release(SettingsSession session) {
        synchronized (session) {
            session.busy = false;
        }
    }

    private static long ackDeadline(IReplyCallback event) {
        return event.getTimeCreated().toInstant().toEpochMilli() + 2800;
    }
}
