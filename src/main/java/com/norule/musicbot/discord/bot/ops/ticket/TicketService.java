package com.norule.musicbot.discord.bot.ops.ticket;

import com.norule.musicbot.config.domain.GuildDomainConfigAdapter;
import com.norule.musicbot.config.domain.TicketConfig;
import com.norule.musicbot.discord.bot.gateway.command.CommandNames;
import com.norule.musicbot.discord.bot.gateway.command.CommandOptions;
import com.norule.musicbot.domain.discord.DiscordEmbedSanitizer;
import com.norule.musicbot.i18n.*;

import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.IMentionable;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.PermissionOverride;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.ChannelType;
import net.dv8tion.jda.api.entities.channel.concrete.Category;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.events.interaction.ModalInteractionEvent;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.EntitySelectInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.StringSelectInteractionEvent;
import net.dv8tion.jda.api.events.message.MessageReceivedEvent;
import net.dv8tion.jda.api.events.session.ReadyEvent;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.exceptions.PermissionException;
import net.dv8tion.jda.api.components.actionrow.ActionRow;
import net.dv8tion.jda.api.components.buttons.Button;
import net.dv8tion.jda.api.components.selections.EntitySelectMenu;
import net.dv8tion.jda.api.components.selections.SelectOption;
import net.dv8tion.jda.api.components.selections.StringSelectMenu;
import net.dv8tion.jda.api.components.label.Label;
import net.dv8tion.jda.api.components.textinput.TextInput;
import net.dv8tion.jda.api.components.textinput.TextInputStyle;
import net.dv8tion.jda.api.managers.channel.concrete.TextChannelManager;
import net.dv8tion.jda.api.modals.Modal;
import net.dv8tion.jda.api.utils.FileUpload;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.awt.Color;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

public class TicketService {
    private static final Logger LOG = LoggerFactory.getLogger(TicketService.class);
    private static final long VIEW_CHANNEL = Permission.VIEW_CHANNEL.getRawValue();
    private static final long TICKET_ACCESS = Permission.getRaw(
            Permission.VIEW_CHANNEL, Permission.MESSAGE_SEND, Permission.MESSAGE_HISTORY);
    private static final long OWNER_ACCESS = TICKET_ACCESS | Permission.getRaw(
            Permission.MESSAGE_ATTACH_FILES, Permission.MESSAGE_EMBED_LINKS, Permission.USE_APPLICATION_COMMANDS);
    private static final long SUPPORT_ACCESS = OWNER_ACCESS | Permission.MESSAGE_MANAGE.getRawValue();
    private static final long BOT_ACCESS = TICKET_ACCESS | Permission.getRaw(
            Permission.MESSAGE_ATTACH_FILES, Permission.MESSAGE_EMBED_LINKS, Permission.MANAGE_CHANNEL);
    private static final String OPEN_BUTTON_ID = "ticket_open";
    private static final String OPEN_BUTTON_OPTION_PREFIX = "ticket_open_option_";
    private static final String OPEN_PANEL_SELECT_ID = "ticket_open_panel_select";
    private static final String CLOSE_BUTTON_ID = "ticket_close";
    private static final String REOPEN_BUTTON_PREFIX = "ticket_reopen_";
    private static final String DELETE_BUTTON_PREFIX = "ticket_delete_";
    private static final String OPEN_SELECT_PREFIX = "ticket_open_select_";
    private static final String OPEN_MODAL_PREFIX = "ticket_open_modal_";
    private static final String CLOSE_MODAL_PREFIX = "ticket_close_modal_";
    private static final String PANEL_CHANNEL_SELECT_PREFIX = "ticket_panel_channel_";
    private static final String BLACKLIST_ADD_SELECT_PREFIX = "ticket_blacklist_add_";
    private static final String BLACKLIST_REMOVE_SELECT_PREFIX = "ticket_blacklist_remove_";
    private static final String ACTION_SELECT_PREFIX = "ticket_action_select_";
    private static final String LIMIT_MODAL_ID = "ticket_limit_modal";
    private static final String ACTION_ENABLE = "enable";
    private static final String ACTION_STATUS = "status";
    private static final String ACTION_PANEL = "panel";
    private static final String ACTION_CLOSE = "close";
    private static final String ACTION_LIMIT = "limit";
    private static final String ACTION_BLACKLIST_ADD = "blacklist-add";
    private static final String ACTION_BLACKLIST_REMOVE = "blacklist-remove";
    private static final String ACTION_BLACKLIST_LIST = "blacklist-list";
    private static final Set<String> LEGACY_DEFAULT_TICKET_LABELS = new HashSet<>(Arrays.asList(
            "general",
            "open ticket",
            "ticket",
            "ticket",
            "\u958b\u55ae",
            "\u958b\u55ae\u652f\u63f4"
    ));

    private record OpenRequest(long userId, long guildId, String optionId, long expiresAtMillis) {}
    private record ManageRequest(long userId, long guildId, long expiresAtMillis) {}
    private record TicketCategoryPair(Category openCategory, Category closedCategory) {}

    private final GuildDomainConfigAdapter configAdapter;
    private final com.norule.musicbot.TicketService ticketService;
    private final I18nService i18n;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor();
    private final Map<String, OpenRequest> openRequests = new ConcurrentHashMap<>();
    private final Map<String, ManageRequest> manageRequests = new ConcurrentHashMap<>();
    private final Map<Long, Set<Long>> addedTicketMembers = new ConcurrentHashMap<>();
    private volatile net.dv8tion.jda.api.JDA jda;

    public TicketService(GuildDomainConfigAdapter configAdapter,
                          com.norule.musicbot.TicketService ticketService,
                          I18nService i18n) {
        this.configAdapter = configAdapter;
        this.ticketService = ticketService;
        this.i18n = i18n;
    }

    private void submitWork(Runnable task) {
        try {
            worker.execute(task);
        } catch (RejectedExecutionException rejected) {
            if (!worker.isShutdown()) throw rejected;
        }
    }

    public synchronized void close() {
        worker.shutdownNow();
        jda = null;
        openRequests.clear();
        manageRequests.clear();
        addedTicketMembers.clear();
    }

    public synchronized void onReady(ReadyEvent event) {
        if (worker.isShutdown()) return;
        if (jda == null) {
            worker.scheduleAtFixedRate(this::cleanupExpiredRequests, 1, 1, TimeUnit.MINUTES);
            worker.scheduleAtFixedRate(this::autoCloseStaleTickets, 2, 10, TimeUnit.MINUTES);
        }
        this.jda = event.getJDA();
        // Existing ticket actions ensure their categories on demand. A login alone
        // must not create categories across every enabled guild.
    }

        public void onMessageReceived(MessageReceivedEvent event) {
        if (!event.isFromGuild() || event.getAuthor().isBot()) {
            return;
        }
        long guildId = event.getGuild().getIdLong();
        long channelId = event.getChannel().getIdLong();
        if (!ticketService.isTicketChannel(guildId, channelId)) {
            return;
        }
        ticketService.touchTicketMessage(guildId, channelId, event.getAuthor().getIdLong());
    }

    void onSlashCommandInteraction(SlashCommandInteractionEvent event, String commandName, String lang) {
        if (event.getGuild() == null) {
            return;
        }
        if (CommandNames.CMD_CLOSE.equals(commandName)) {
            openCloseModal(event, lang);
            return;
        }
        String sub = event.getSubcommandName();
        if ((sub == null || sub.isBlank()) && event.getOption(CommandOptions.ACTION) != null) {
            sub = event.getOption(CommandOptions.ACTION).getAsString();
        }
        if (sub == null || CommandNames.SUB_TICKET_MENU.equals(sub)) {
            openActionMenu(event, lang);
            return;
        }
        if (CommandNames.SUB_TICKET_ADD.equals(sub)) {
            handleAddMember(event, lang);
            return;
        }
        if (ACTION_ENABLE.equals(sub)) {
            if (!has(event.getMember(), Permission.MANAGE_SERVER)) {
                event.reply(i18n.t(lang, "general.missing_permissions", Map.of("permissions", Permission.MANAGE_SERVER.getName())))
                        .setEphemeral(true)
                        .queue();
                return;
            }
            boolean enabled = !configAdapter.getTicket(event.getGuild().getIdLong()).isEnabled();
            configAdapter.updateTicket(event.getGuild().getIdLong(), cfg -> cfg.withEnabled(enabled));
            event.reply(i18n.t(lang, "ticket.result_set_enabled", Map.of("status", boolText(lang, enabled))))
                    .setEphemeral(true)
                    .queue();
            return;
        }
        if (ACTION_STATUS.equals(sub)) {
            if (!has(event.getMember(), Permission.MANAGE_SERVER)) {
                event.reply(i18n.t(lang, "general.missing_permissions", Map.of("permissions", Permission.MANAGE_SERVER.getName())))
                        .setEphemeral(true)
                        .queue();
                return;
            }
            event.deferReply(true).queue(
                    hook -> {
                        TicketConfig cfg = configAdapter.getTicket(event.getGuild().getIdLong());
                        String panelChannel = cfg.getPanelChannelId() == null
                                ? i18n.t(lang, "settings.info_channels_none")
                                : "<#" + cfg.getPanelChannelId() + ">";
                        hook.sendMessage(i18n.t(lang, "ticket.result_status", Map.of(
                                        "status", boolText(lang, cfg.isEnabled()),
                                        "channel", panelChannel,
                                        "limit", String.valueOf(cfg.getMaxOpenPerUser()),
                                        "blacklist", String.valueOf(cfg.getBlacklistedUserIds().size())
                                )))
                                .queue();
                    },
                    error -> {
                    }
            );
            return;
        }
        if (ACTION_PANEL.equals(sub)) {
            if (!has(event.getMember(), Permission.MANAGE_SERVER)) {
                event.reply(i18n.t(lang, "general.missing_permissions", Map.of("permissions", Permission.MANAGE_SERVER.getName())))
                        .setEphemeral(true)
                        .queue();
                return;
            }
            TicketConfig cfg = configAdapter.getTicket(event.getGuild().getIdLong());
            if (!cfg.isEnabled()) {
                event.reply(i18n.t(lang, "ticket.disabled")).setEphemeral(true).queue();
                return;
            }
            openPanelChannelPicker(event, lang);
            return;
        }
        if (ACTION_CLOSE.equals(sub)) {
            openCloseModal(event, lang);
            return;
        }
        if (ACTION_LIMIT.equals(sub)) {
            if (!has(event.getMember(), Permission.MANAGE_SERVER)) {
                event.reply(i18n.t(lang, "general.missing_permissions", Map.of("permissions", Permission.MANAGE_SERVER.getName())))
                        .setEphemeral(true)
                        .queue();
                return;
            }
            event.replyModal(buildLimitModal(lang, configAdapter.getTicket(event.getGuild().getIdLong()).getMaxOpenPerUser())).queue();
            return;
        }
        if (ACTION_BLACKLIST_ADD.equals(sub)) {
            if (!has(event.getMember(), Permission.MANAGE_SERVER)) {
                event.reply(i18n.t(lang, "general.missing_permissions", Map.of("permissions", Permission.MANAGE_SERVER.getName())))
                        .setEphemeral(true)
                        .queue();
                return;
            }
            openBlacklistUserPicker(event, BLACKLIST_ADD_SELECT_PREFIX, lang, "ticket.blacklist_add_prompt");
            return;
        }
        if (ACTION_BLACKLIST_REMOVE.equals(sub)) {
            if (!has(event.getMember(), Permission.MANAGE_SERVER)) {
                event.reply(i18n.t(lang, "general.missing_permissions", Map.of("permissions", Permission.MANAGE_SERVER.getName())))
                        .setEphemeral(true)
                        .queue();
                return;
            }
            openBlacklistUserPicker(event, BLACKLIST_REMOVE_SELECT_PREFIX, lang, "ticket.blacklist_remove_prompt");
            return;
        }
        if (ACTION_BLACKLIST_LIST.equals(sub)) {
            if (!has(event.getMember(), Permission.MANAGE_SERVER)) {
                event.reply(i18n.t(lang, "general.missing_permissions", Map.of("permissions", Permission.MANAGE_SERVER.getName())))
                        .setEphemeral(true)
                        .queue();
                return;
            }
            List<Long> blacklist = configAdapter.getTicket(event.getGuild().getIdLong()).getBlacklistedUserIds();
            if (blacklist.isEmpty()) {
                event.reply(i18n.t(lang, "ticket.blacklist_empty")).setEphemeral(true).queue();
                return;
            }
            String users = blacklist.stream().map(id -> "<@" + id + ">").reduce((a, b) -> a + ", " + b).orElse("-");
            event.reply(i18n.t(lang, "ticket.blacklist_list", Map.of("users", users)))
                    .setEphemeral(true)
                    .queue();
            return;
        }
        event.reply(i18n.t(lang, "general.unknown_command")).setEphemeral(true).queue();
    }

    private void openCloseModal(SlashCommandInteractionEvent event, String lang) {
        if (event.getChannelType() != ChannelType.TEXT) {
            event.reply(i18n.t(lang, "settings.validation_expected_text_channel")).setEphemeral(true).queue();
            return;
        }
        TextChannel channel = event.getChannel().asTextChannel();
        var record = ticketService.getTicket(event.getGuild().getIdLong(), channel.getIdLong());
        if (record == null) {
            event.reply(i18n.t(lang, "ticket.not_ticket_channel")).setEphemeral(true).queue();
            return;
        }
        if (!canCloseTicket(event.getMember(), record)) {
            event.reply(i18n.t(lang, "ticket.close_no_permission")).setEphemeral(true).queue();
            return;
        }
        event.replyModal(buildCloseModal(channel, lang)).queue();
    }

    private Modal buildCloseModal(TextChannel channel, String lang) {
        TextInput reasonInput = TextInput.create("reason", TextInputStyle.PARAGRAPH)
                .setRequired(false)
                .setPlaceholder(i18n.t(lang, "ticket.close_reason_placeholder"))
                .setMaxLength(500)
                .build();
        return Modal.create(CLOSE_MODAL_PREFIX + channel.getId(), i18n.t(lang, "ticket.close_modal_title"))
                .addComponents(Label.of(i18n.t(lang, "ticket.close_modal_label"), reasonInput))
                .build();
    }

    private void handleAddMember(SlashCommandInteractionEvent event, String lang) {
        if (event.getChannelType() != ChannelType.TEXT) {
            event.reply(i18n.t(lang, "settings.validation_expected_text_channel")).setEphemeral(true).queue();
            return;
        }
        var option = event.getOption(CommandOptions.USER);
        Member target = option == null ? null : option.getAsMember();
        if (target == null) {
            event.reply(i18n.t(lang, "ticket.add_invalid_member")).setEphemeral(true).queue();
            return;
        }
        Guild guild = event.getGuild();
        TextChannel channel = event.getChannel().asTextChannel();
        Member actor = event.getMember();
        event.deferReply(true).queue(hook -> submitWork(() -> {
            String result = addTicketMember(guild, channel, actor, target);
            hook.editOriginal(i18n.t(lang, result, Map.of("user", target.getAsMention())))
                    .setAllowedMentions(List.of()).queue();
        }));
    }

    String addTicketMember(Guild guild, TextChannel channel, Member actor, Member target) {
        long channelId = channel.getIdLong();
        var record = ticketService.getTicket(guild.getIdLong(), channelId);
        if (record == null) {
            return "ticket.not_ticket_channel";
        }
        if (record.isClosed()) {
            return "ticket.add_closed";
        }
        if (!canCloseTicket(actor, record)) {
            return "ticket.add_no_permission";
        }
        if (target.getGuild().getIdLong() != guild.getIdLong()) {
            return "ticket.add_invalid_member";
        }
        try {
            channel.upsertPermissionOverride(target).grant(OWNER_ACCESS).timeout(30, TimeUnit.SECONDS).complete();
            addedTicketMembers.computeIfAbsent(channelId, ignored -> new HashSet<>()).add(target.getIdLong());
            return "ticket.add_success";
        } catch (ErrorResponseException | PermissionException | CompletionException | IllegalStateException | RejectedExecutionException error) {
            LOG.warn("Ticket member update failed: guildId={}, channelId={}, error={}",
                    guild.getIdLong(), channelId, error.getClass().getSimpleName());
            return "ticket.channel_update_failed";
        }
    }

    public void onButtonInteraction(ButtonInteractionEvent event) {
        if (event.getGuild() == null) {
            return;
        }
        String lang = configAdapter.getLanguage(event.getGuild().getIdLong());
        String id = normalizeTicketInteractionId(event.getComponentId());
        if (OPEN_BUTTON_ID.equals(id) || id.startsWith(OPEN_BUTTON_OPTION_PREFIX)) {
            TicketConfig cfg = configAdapter.getTicket(event.getGuild().getIdLong());
            if (!cfg.isEnabled()) {
                event.reply(i18n.t(lang, "ticket.disabled")).setEphemeral(true).queue();
                return;
            }
            if (isBlacklisted(cfg, event.getUser().getIdLong())) {
                event.reply(i18n.t(lang, "ticket.blacklist_denied")).setEphemeral(true).queue();
                return;
            }
            List<TicketConfig.TicketOption> options = resolveTicketOptions(cfg, lang);
            if (id.startsWith(OPEN_BUTTON_OPTION_PREFIX)) {
                String optionId = id.substring(OPEN_BUTTON_OPTION_PREFIX.length());
                TicketConfig.TicketOption option = findTicketOption(cfg, optionId, lang);
                if (option == null) {
                    event.reply(i18n.t(lang, "general.unknown_command")).setEphemeral(true).queue();
                    return;
                }
                beginOpenFlow(event, option, lang);
                return;
            }
            if (options.size() == 1) {
                beginOpenFlow(event, options.get(0), lang);
                return;
            }
            String token = UUID.randomUUID().toString().replace("-", "");
            openRequests.put(token, new OpenRequest(
                    event.getUser().getIdLong(),
                    event.getGuild().getIdLong(),
                    "",
                    System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(3)
            ));
            StringSelectMenu.Builder menu = StringSelectMenu.create(OPEN_SELECT_PREFIX + token)
                    .setPlaceholder(i18n.t(lang, "ticket.select_placeholder"));
            for (TicketConfig.TicketOption option : options) {
                menu.addOptions(SelectOption.of(option.getLabel(), option.getId()));
            }
            event.reply(i18n.t(lang, "ticket.select_prompt"))
                    .addComponents(ActionRow.of(menu.build()))
                    .setEphemeral(true)
                    .queue();
            return;
        }
        if (CLOSE_BUTTON_ID.equals(id)) {
            if (event.getChannelType() != ChannelType.TEXT) {
                event.reply(i18n.t(lang, "settings.validation_expected_text_channel")).setEphemeral(true).queue();
                return;
            }
            TextChannel channel = event.getChannel().asTextChannel();
            String missing = formatMissingPermissions(event.getGuild().getSelfMember(), channel,
                    Permission.MANAGE_CHANNEL, Permission.MANAGE_PERMISSIONS, Permission.MESSAGE_SEND);
            if (!"-".equals(missing)) {
                event.reply(i18n.t(lang, "general.missing_permissions", Map.of("permissions", missing)))
                        .setEphemeral(true)
                        .queue();
                return;
            }
            com.norule.musicbot.TicketService.TicketRecord record = ticketService.getTicket(event.getGuild().getIdLong(), channel.getIdLong());
            if (record == null) {
                event.reply(i18n.t(lang, "ticket.not_ticket_channel")).setEphemeral(true).queue();
                return;
            }
            if (!canCloseTicket(event.getMember(), record)) {
                event.reply(i18n.t(lang, "ticket.close_no_permission")).setEphemeral(true).queue();
                return;
            }
            event.replyModal(buildCloseModal(channel, lang)).queue();
            return;
        }
        if (id.startsWith(REOPEN_BUTTON_PREFIX)) {
            if (event.getChannelType() != ChannelType.TEXT) {
                event.reply(i18n.t(lang, "settings.validation_expected_text_channel")).setEphemeral(true).queue();
                return;
            }
            TextChannel channel = event.getChannel().asTextChannel();
            String missing = formatMissingPermissions(event.getGuild().getSelfMember(), channel,
                    Permission.MANAGE_CHANNEL, Permission.MANAGE_PERMISSIONS, Permission.MESSAGE_SEND);
            if (!"-".equals(missing)) {
                event.reply(i18n.t(lang, "general.missing_permissions", Map.of("permissions", missing)))
                        .setEphemeral(true)
                        .queue();
                return;
            }
            long channelId = parseChannelIdFromButton(id, REOPEN_BUTTON_PREFIX, channel.getIdLong());
            com.norule.musicbot.TicketService.TicketRecord record = ticketService.getTicket(event.getGuild().getIdLong(), channelId);
            if (record == null || !record.isClosed() || channelId != channel.getIdLong()) {
                event.reply(i18n.t(lang, "ticket.not_ticket_channel")).setEphemeral(true).queue();
                return;
            }
            if (!canManageClosedActions(event.getMember(), event.getGuild().getIdLong())) {
                event.reply(i18n.t(lang, "ticket.close_no_permission")).setEphemeral(true).queue();
                return;
            }
            event.reply(i18n.t(lang, "ticket.reopening")).setEphemeral(true).queue(
                    hook -> submitWork(() -> reopenTicketChannel(event.getGuild(), channel, record,
                            key -> hook.editOriginal(i18n.t(lang, key)).queue()))
            );
            return;
        }
        if (id.startsWith(DELETE_BUTTON_PREFIX)) {
            if (event.getChannelType() != ChannelType.TEXT) {
                event.reply(i18n.t(lang, "settings.validation_expected_text_channel")).setEphemeral(true).queue();
                return;
            }
            TextChannel channel = event.getChannel().asTextChannel();
            String missing = formatMissingPermissions(event.getGuild().getSelfMember(), channel, Permission.MANAGE_CHANNEL);
            if (!"-".equals(missing)) {
                event.reply(i18n.t(lang, "general.missing_permissions", Map.of("permissions", missing)))
                        .setEphemeral(true)
                        .queue();
                return;
            }
            long channelId = parseChannelIdFromButton(id, DELETE_BUTTON_PREFIX, channel.getIdLong());
            com.norule.musicbot.TicketService.TicketRecord record = ticketService.getTicket(event.getGuild().getIdLong(), channelId);
            if (record == null) {
                event.reply(i18n.t(lang, "ticket.not_ticket_channel")).setEphemeral(true).queue();
                return;
            }
            if (!canManageClosedActions(event.getMember(), event.getGuild().getIdLong())) {
                event.reply(i18n.t(lang, "ticket.close_no_permission")).setEphemeral(true).queue();
                return;
            }
            event.reply(i18n.t(lang, "ticket.deleting")).setEphemeral(true).queue(
                    success -> submitWork(() -> deleteTicketChannel(event.getGuild(), channel, channelId)),
                    error -> {
                    }
            );
        }
    }

    public void onStringSelectInteraction(StringSelectInteractionEvent event) {
        if (event.getGuild() == null) {
            return;
        }
        String lang = configAdapter.getLanguage(event.getGuild().getIdLong());
        String id = normalizeTicketInteractionId(event.getComponentId());
        if (id.startsWith(ACTION_SELECT_PREFIX)) {
            handleActionMenuSelect(event, lang);
            return;
        }
        if (OPEN_PANEL_SELECT_ID.equals(id)) {
            TicketConfig cfg = configAdapter.getTicket(event.getGuild().getIdLong());
            if (!cfg.isEnabled()) {
                event.reply(i18n.t(lang, "ticket.disabled")).setEphemeral(true).queue();
                return;
            }
            if (isBlacklisted(cfg, event.getUser().getIdLong())) {
                event.reply(i18n.t(lang, "ticket.blacklist_denied")).setEphemeral(true).queue();
                return;
            }
            String optionId = event.getValues().isEmpty() ? "" : event.getValues().get(0);
            TicketConfig.TicketOption option = findTicketOption(cfg, optionId, lang);
            if (option == null) {
                event.reply(i18n.t(lang, "general.unknown_command")).setEphemeral(true).queue();
                return;
            }
            beginOpenFlow(event, option, lang);
            return;
        }
        if (!id.startsWith(OPEN_SELECT_PREFIX)) {
            return;
        }
        String token = id.substring(OPEN_SELECT_PREFIX.length());
        OpenRequest request = openRequests.get(token);
        if (request == null || request.guildId != event.getGuild().getIdLong() || request.userId != event.getUser().getIdLong()) {
            event.reply(i18n.t(lang, "ticket.request_expired")).setEphemeral(true).queue();
            return;
        }
        if (request.expiresAtMillis < System.currentTimeMillis()) {
            openRequests.remove(token);
            event.reply(i18n.t(lang, "ticket.request_expired")).setEphemeral(true).queue();
            return;
        }
        TicketConfig cfg = configAdapter.getTicket(event.getGuild().getIdLong());
        String optionId = event.getValues().isEmpty() ? "" : event.getValues().get(0);
        TicketConfig.TicketOption option = findTicketOption(cfg, optionId, lang);
        if (option == null) {
            event.reply(i18n.t(lang, "general.unknown_command")).setEphemeral(true).queue();
            return;
        }
        openRequests.put(token, new OpenRequest(request.userId, request.guildId, option.getId(), request.expiresAtMillis));
        beginOpenFlow(event, option, lang);
    }

    public void onEntitySelectInteraction(EntitySelectInteractionEvent event) {
        if (event.getGuild() == null) {
            return;
        }
        String lang = configAdapter.getLanguage(event.getGuild().getIdLong());
        String id = normalizeTicketInteractionId(event.getComponentId());
        if (id.startsWith(PANEL_CHANNEL_SELECT_PREFIX)) {
            handlePanelChannelSelect(event, lang);
            return;
        }
        if (id.startsWith(BLACKLIST_ADD_SELECT_PREFIX) || id.startsWith(BLACKLIST_REMOVE_SELECT_PREFIX)) {
            handleBlacklistUserSelect(event, lang);
        }
    }

    private void openActionMenu(SlashCommandInteractionEvent event, String lang) {
        String token = UUID.randomUUID().toString().replace("-", "");
        manageRequests.put(token, new ManageRequest(
                event.getUser().getIdLong(),
                event.getGuild().getIdLong(),
                System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(3)
        ));
        event.replyEmbeds(new EmbedBuilder()
                        .setColor(new Color(52, 152, 219))
                        .setTitle(i18n.t(lang, "ticket.action_menu_title"))
                        .setDescription(i18n.t(lang, "ticket.action_menu_desc"))
                        .build())
                .addComponents(ActionRow.of(buildTicketActionMenu(token, lang)))
                .setEphemeral(true)
                .queue();
    }

    private StringSelectMenu buildTicketActionMenu(String token, String lang) {
        return StringSelectMenu.create(ACTION_SELECT_PREFIX + token)
                .setPlaceholder(i18n.t(lang, "ticket.action_menu_placeholder"))
                .setRequiredRange(1, 1)
                .addOptions(
                        SelectOption.of(ticketActionLabel(lang, ACTION_ENABLE), ACTION_ENABLE)
                                .withDescription(i18n.t(lang, "ticket.action_enable_desc")),
                        SelectOption.of(ticketActionLabel(lang, ACTION_STATUS), ACTION_STATUS)
                                .withDescription(i18n.t(lang, "ticket.action_status_desc")),
                        SelectOption.of(ticketActionLabel(lang, ACTION_PANEL), ACTION_PANEL)
                                .withDescription(i18n.t(lang, "ticket.action_panel_desc")),
                        SelectOption.of(ticketActionLabel(lang, ACTION_CLOSE), ACTION_CLOSE)
                                .withDescription(i18n.t(lang, "ticket.action_close_desc")),
                        SelectOption.of(ticketActionLabel(lang, ACTION_LIMIT), ACTION_LIMIT)
                                .withDescription(i18n.t(lang, "ticket.action_limit_desc")),
                        SelectOption.of(ticketActionLabel(lang, ACTION_BLACKLIST_ADD), ACTION_BLACKLIST_ADD)
                                .withDescription(i18n.t(lang, "ticket.action_blacklist_add_desc")),
                        SelectOption.of(ticketActionLabel(lang, ACTION_BLACKLIST_REMOVE), ACTION_BLACKLIST_REMOVE)
                                .withDescription(i18n.t(lang, "ticket.action_blacklist_remove_desc")),
                        SelectOption.of(ticketActionLabel(lang, ACTION_BLACKLIST_LIST), ACTION_BLACKLIST_LIST)
                                .withDescription(i18n.t(lang, "ticket.action_blacklist_list_desc"))
                )
                .build();
    }

    private void handleActionMenuSelect(StringSelectInteractionEvent event, String lang) {
        String componentId = event.getComponentId() == null ? "" : event.getComponentId();
        String token = componentId.substring(ACTION_SELECT_PREFIX.length());
        ManageRequest request = validateManageRequest(event, token, lang);
        if (request == null) {
            return;
        }
        String action = event.getValues().isEmpty() ? "" : event.getValues().get(0);
        if (ACTION_ENABLE.equals(action)) {
            if (!has(event.getMember(), Permission.MANAGE_SERVER)) {
                event.editMessageEmbeds(actionResultEmbed(lang,
                                i18n.t(lang, "general.missing_permissions", Map.of("permissions", Permission.MANAGE_SERVER.getName())),
                                new Color(231, 76, 60)).build())
                        .setComponents()
                        .queue();
                return;
            }
            boolean enabled = !configAdapter.getTicket(event.getGuild().getIdLong()).isEnabled();
            configAdapter.updateTicket(event.getGuild().getIdLong(), cfg -> cfg.withEnabled(enabled));
            event.editMessageEmbeds(actionResultEmbed(lang,
                            i18n.t(lang, "ticket.result_set_enabled", Map.of("status", boolText(lang, enabled))),
                            new Color(46, 204, 113)).build())
                    .setComponents()
                    .queue();
            return;
        }
        if (ACTION_STATUS.equals(action)) {
            TicketConfig cfg = configAdapter.getTicket(event.getGuild().getIdLong());
            String panelChannel = cfg.getPanelChannelId() == null
                    ? i18n.t(lang, "settings.info_channels_none")
                    : "<#" + cfg.getPanelChannelId() + ">";
            event.editMessageEmbeds(actionResultEmbed(lang,
                            i18n.t(lang, "ticket.result_status", Map.of(
                                    "status", boolText(lang, cfg.isEnabled()),
                                    "channel", panelChannel,
                                    "limit", String.valueOf(cfg.getMaxOpenPerUser()),
                                    "blacklist", String.valueOf(cfg.getBlacklistedUserIds().size())
                            )),
                            new Color(52, 152, 219)).build())
                    .setComponents()
                    .queue();
            return;
        }
        if (ACTION_PANEL.equals(action)) {
            if (!has(event.getMember(), Permission.MANAGE_SERVER)) {
                event.editMessageEmbeds(actionResultEmbed(lang,
                                i18n.t(lang, "general.missing_permissions", Map.of("permissions", Permission.MANAGE_SERVER.getName())),
                                new Color(231, 76, 60)).build())
                        .setComponents()
                        .queue();
                return;
            }
            TicketConfig cfg = configAdapter.getTicket(event.getGuild().getIdLong());
            if (!cfg.isEnabled()) {
                event.editMessageEmbeds(actionResultEmbed(lang, i18n.t(lang, "ticket.disabled"), new Color(231, 76, 60)).build())
                        .setComponents()
                        .queue();
                return;
            }
            openPanelChannelPicker(event, lang);
            return;
        }
        if (ACTION_CLOSE.equals(action)) {
            if (event.getChannelType() != ChannelType.TEXT) {
                event.editMessageEmbeds(actionResultEmbed(lang, i18n.t(lang, "settings.validation_expected_text_channel"), new Color(231, 76, 60)).build())
                        .setComponents()
                        .queue();
                return;
            }
            TextChannel channel = event.getChannel().asTextChannel();
            com.norule.musicbot.TicketService.TicketRecord record = ticketService.getTicket(event.getGuild().getIdLong(), channel.getIdLong());
            if (record == null) {
                event.editMessageEmbeds(actionResultEmbed(lang, i18n.t(lang, "ticket.not_ticket_channel"), new Color(231, 76, 60)).build())
                        .setComponents()
                        .queue();
                return;
            }
            if (!canCloseTicket(event.getMember(), record)) {
                event.editMessageEmbeds(actionResultEmbed(lang, i18n.t(lang, "ticket.close_no_permission"), new Color(231, 76, 60)).build())
                        .setComponents()
                        .queue();
                return;
            }
            event.replyModal(buildCloseModal(channel, lang)).queue();
            return;
        }
        if (ACTION_LIMIT.equals(action)) {
            if (!has(event.getMember(), Permission.MANAGE_SERVER)) {
                event.editMessageEmbeds(actionResultEmbed(lang,
                                i18n.t(lang, "general.missing_permissions", Map.of("permissions", Permission.MANAGE_SERVER.getName())),
                                new Color(231, 76, 60)).build())
                        .setComponents()
                        .queue();
                return;
            }
            event.replyModal(buildLimitModal(lang, configAdapter.getTicket(event.getGuild().getIdLong()).getMaxOpenPerUser())).queue();
            return;
        }
        if (ACTION_BLACKLIST_ADD.equals(action)) {
            if (!has(event.getMember(), Permission.MANAGE_SERVER)) {
                event.editMessageEmbeds(actionResultEmbed(lang,
                                i18n.t(lang, "general.missing_permissions", Map.of("permissions", Permission.MANAGE_SERVER.getName())),
                                new Color(231, 76, 60)).build())
                        .setComponents()
                        .queue();
                return;
            }
            openBlacklistUserPicker(event, BLACKLIST_ADD_SELECT_PREFIX, lang, "ticket.blacklist_add_prompt");
            return;
        }
        if (ACTION_BLACKLIST_REMOVE.equals(action)) {
            if (!has(event.getMember(), Permission.MANAGE_SERVER)) {
                event.editMessageEmbeds(actionResultEmbed(lang,
                                i18n.t(lang, "general.missing_permissions", Map.of("permissions", Permission.MANAGE_SERVER.getName())),
                                new Color(231, 76, 60)).build())
                        .setComponents()
                        .queue();
                return;
            }
            openBlacklistUserPicker(event, BLACKLIST_REMOVE_SELECT_PREFIX, lang, "ticket.blacklist_remove_prompt");
            return;
        }
        if (ACTION_BLACKLIST_LIST.equals(action)) {
            if (!has(event.getMember(), Permission.MANAGE_SERVER)) {
                event.editMessageEmbeds(actionResultEmbed(lang,
                                i18n.t(lang, "general.missing_permissions", Map.of("permissions", Permission.MANAGE_SERVER.getName())),
                                new Color(231, 76, 60)).build())
                        .setComponents()
                        .queue();
                return;
            }
            List<Long> blacklist = configAdapter.getTicket(event.getGuild().getIdLong()).getBlacklistedUserIds();
            String message = blacklist.isEmpty()
                    ? i18n.t(lang, "ticket.blacklist_empty")
                    : i18n.t(lang, "ticket.blacklist_list", Map.of(
                    "users", blacklist.stream().map(id -> "<@" + id + ">").reduce((a, b) -> a + ", " + b).orElse("-")
            ));
            event.editMessageEmbeds(actionResultEmbed(lang, message, new Color(52, 152, 219)).build())
                    .setComponents()
                    .queue();
            return;
        }
        event.editMessageEmbeds(actionResultEmbed(lang, i18n.t(lang, "general.unknown_command"), new Color(231, 76, 60)).build())
                .setComponents()
                .queue();
    }

    private List<TicketConfig.TicketOption> resolveTicketOptions(TicketConfig cfg, String lang) {
        List<TicketConfig.TicketOption> options = new ArrayList<>(cfg.getOptions());
        if (options.isEmpty()) {
            options = List.of(new TicketConfig.TicketOption(
                    "general",
                    i18n.t(lang, "ticket.default_type_label"),
                    cfg.getPanelTitle(),
                    cfg.getPanelDescription(),
                    cfg.getPanelButtonStyle(),
                    cfg.getWelcomeMessage(),
                    cfg.isPreOpenFormEnabled(),
                    cfg.getPreOpenFormTitle(),
                    cfg.getPreOpenFormLabel(),
                    cfg.getPreOpenFormPlaceholder()
            ));
        }
        int limit = Math.max(1, Math.min(25, cfg.getPanelButtonLimit()));
        List<TicketConfig.TicketOption> normalized = new ArrayList<>();
        for (TicketConfig.TicketOption option : options) {
            if (option == null || option.getLabel().isBlank()) {
                continue;
            }
            normalized.add(option);
            if (normalized.size() >= limit) {
                break;
            }
        }
        if (normalized.isEmpty()) {
            normalized.add(new TicketConfig.TicketOption(
                    "general",
                    i18n.t(lang, "ticket.default_type_label"),
                    cfg.getPanelTitle(),
                    cfg.getPanelDescription(),
                    cfg.getPanelButtonStyle(),
                    cfg.getWelcomeMessage(),
                    cfg.isPreOpenFormEnabled(),
                    cfg.getPreOpenFormTitle(),
                    cfg.getPreOpenFormLabel(),
                    cfg.getPreOpenFormPlaceholder()
            ));
        }
        return normalized;
    }

    private TicketConfig.TicketOption findTicketOption(TicketConfig cfg, String optionId, String lang) {
        for (TicketConfig.TicketOption option : resolveTicketOptions(cfg, lang)) {
            if (option.getId().equalsIgnoreCase(optionId)) {
                return option;
            }
        }
        return null;
    }

    private List<ActionRow> buildOpenPanelComponents(TicketConfig cfg, String lang) {
        List<TicketConfig.TicketOption> options = resolveTicketOptions(cfg, lang);
        if (cfg.getOpenUiMode() == TicketConfig.OpenUiMode.SELECT) {
            StringSelectMenu.Builder menu = StringSelectMenu.create(OPEN_PANEL_SELECT_ID)
                    .setPlaceholder(i18n.t(lang, "ticket.select_placeholder"));
            for (TicketConfig.TicketOption option : options) {
                menu.addOptions(SelectOption.of(resolveTicketOptionLabel(option, lang, false), option.getId()));
            }
            return List.of(ActionRow.of(menu.build()));
        }

        List<Button> buttons = new ArrayList<>();
        for (TicketConfig.TicketOption option : options) {
            if (options.size() == 1) {
                buttons.add(createOpenButton(option.getPanelButtonStyle(), OPEN_BUTTON_ID, resolveTicketOptionLabel(option, lang, true)));
            } else {
                buttons.add(createOpenButton(option.getPanelButtonStyle(), OPEN_BUTTON_OPTION_PREFIX + option.getId(), resolveTicketOptionLabel(option, lang, false)));
            }
            if (buttons.size() >= 25) {
                break;
            }
        }
        if (buttons.isEmpty()) {
            buttons.add(createOpenButton(cfg.getPanelButtonStyle(), OPEN_BUTTON_ID, i18n.t(lang, "ticket.panel_open_button")));
        }
        List<ActionRow> rows = new ArrayList<>();
        for (int i = 0; i < buttons.size(); i += 5) {
            rows.add(ActionRow.of(buttons.subList(i, Math.min(i + 5, buttons.size()))));
        }
        return rows;
    }

    private String resolvePublicPanelTitle(TicketConfig cfg, String lang) {
        String custom = cfg.getPanelTitle() == null ? "" : cfg.getPanelTitle().trim();
        return custom.isBlank() ? i18n.t(lang, "ticket.panel_title") : custom;
    }

    private String resolvePublicPanelDescription(TicketConfig cfg, String lang) {
        String custom = cfg.getPanelDescription() == null ? "" : cfg.getPanelDescription().trim();
        return custom.isBlank() ? i18n.t(lang, "ticket.panel_desc") : custom;
    }

    private String resolvePanelTitle(TicketConfig cfg, TicketConfig.TicketOption option, String lang) {
        String custom = option == null ? "" : option.getPanelTitle().trim();
        if (custom.isBlank()) {
            custom = cfg.getPanelTitle() == null ? "" : cfg.getPanelTitle().trim();
        }
        return custom.isBlank() ? i18n.t(lang, "ticket.panel_title") : custom;
    }

    private String resolvePanelDescription(TicketConfig cfg, TicketConfig.TicketOption option, String lang) {
        String custom = option == null ? "" : option.getPanelDescription().trim();
        if (custom.isBlank()) {
            custom = cfg.getPanelDescription() == null ? "" : cfg.getPanelDescription().trim();
        }
        return custom.isBlank() ? i18n.t(lang, "ticket.panel_desc") : custom;
    }

    private Button createOpenButton(String style, String id, String label) {
        String normalized = style == null ? "PRIMARY" : style.trim().toUpperCase();
        return switch (normalized) {
            case "SECONDARY" -> Button.secondary(id, label);
            case "SUCCESS" -> Button.success(id, label);
            case "DANGER" -> Button.danger(id, label);
            default -> Button.primary(id, label);
        };
    }

    private String resolveTicketOptionLabel(TicketConfig.TicketOption option, String lang, boolean singleButton) {
        String raw = option == null ? "" : option.getLabel();
        String normalized = raw == null ? "" : raw.trim();
        if (normalized.isBlank()) {
            return singleButton ? i18n.t(lang, "ticket.panel_open_button") : i18n.t(lang, "ticket.default_type_label");
        }
        if (LEGACY_DEFAULT_TICKET_LABELS.contains(normalized.toLowerCase())) {
            return singleButton ? i18n.t(lang, "ticket.panel_open_button") : i18n.t(lang, "ticket.default_type_label");
        }
        return normalized;
    }

        public void onModalInteraction(ModalInteractionEvent event) {
        if (event.getGuild() == null) {
            return;
        }
        String lang = configAdapter.getLanguage(event.getGuild().getIdLong());
        String modalId = normalizeTicketInteractionId(event.getModalId());
        if (modalId.startsWith(OPEN_MODAL_PREFIX)) {
            String token = modalId.substring(OPEN_MODAL_PREFIX.length());
            OpenRequest request = openRequests.remove(token);
            if (request == null || request.guildId != event.getGuild().getIdLong() || request.userId != event.getUser().getIdLong()) {
                event.reply(i18n.t(lang, "ticket.request_expired")).setEphemeral(true).queue();
                return;
            }
            String summary = event.getValue("summary") == null ? "" : event.getValue("summary").getAsString().trim();
            event.deferReply(true).queue();
            submitWork(() -> createTicket(
                    event.getGuild(),
                    event.getMember(),
                    request.optionId,
                    summary,
                    msg -> event.getHook().sendMessage(msg).queue()
            ));
            return;
        }
        if (modalId.startsWith(CLOSE_MODAL_PREFIX)) {
            if (event.getChannelType() != ChannelType.TEXT) {
                event.reply(i18n.t(lang, "settings.validation_expected_text_channel")).setEphemeral(true).queue();
                return;
            }
            TextChannel channel = event.getChannel().asTextChannel();
            com.norule.musicbot.TicketService.TicketRecord record = ticketService.getTicket(event.getGuild().getIdLong(), channel.getIdLong());
            if (record == null) {
                event.reply(i18n.t(lang, "ticket.not_ticket_channel")).setEphemeral(true).queue();
                return;
            }
            if (!canCloseTicket(event.getMember(), record)) {
                event.reply(i18n.t(lang, "ticket.close_no_permission")).setEphemeral(true).queue();
                return;
            }
            String reason = event.getValue("reason") == null ? "" : event.getValue("reason").getAsString().trim();
            event.reply(i18n.t(lang, "ticket.closing")).setEphemeral(true).queue(
                    hook -> submitWork(() -> closeTicketChannel(event.getGuild(), channel, record,
                            event.getUser().getAsTag(), event.getUser().getIdLong(), reason, false,
                            key -> hook.editOriginal(i18n.t(lang, key)).queue()))
            );
            return;
        }
        if (LIMIT_MODAL_ID.equals(modalId)) {
            handleLimitModal(event, lang);
        }
    }

    private void openPanelChannelPicker(SlashCommandInteractionEvent event, String lang) {
        String token = UUID.randomUUID().toString().replace("-", "");
        manageRequests.put(token, new ManageRequest(
                event.getUser().getIdLong(),
                event.getGuild().getIdLong(),
                System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(3)
        ));
        EntitySelectMenu channelMenu = EntitySelectMenu.create(PANEL_CHANNEL_SELECT_PREFIX + token, EntitySelectMenu.SelectTarget.CHANNEL)
                .setChannelTypes(ChannelType.TEXT)
                .setPlaceholder(i18n.t(lang, "ticket.panel_channel_placeholder"))
                .setRequiredRange(1, 1)
                .build();
        event.replyEmbeds(new EmbedBuilder()
                        .setColor(new Color(52, 152, 219))
                        .setTitle(i18n.t(lang, "ticket.panel_channel_title"))
                        .setDescription(i18n.t(lang, "ticket.panel_channel_desc"))
                        .build())
                .addComponents(ActionRow.of(channelMenu))
                .setEphemeral(true)
                .queue();
    }

    private void openPanelChannelPicker(StringSelectInteractionEvent event, String lang) {
        String token = UUID.randomUUID().toString().replace("-", "");
        manageRequests.put(token, new ManageRequest(
                event.getUser().getIdLong(),
                event.getGuild().getIdLong(),
                System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(3)
        ));
        EntitySelectMenu channelMenu = EntitySelectMenu.create(PANEL_CHANNEL_SELECT_PREFIX + token, EntitySelectMenu.SelectTarget.CHANNEL)
                .setChannelTypes(ChannelType.TEXT)
                .setPlaceholder(i18n.t(lang, "ticket.panel_channel_placeholder"))
                .setRequiredRange(1, 1)
                .build();
        event.editMessageEmbeds(new EmbedBuilder()
                        .setColor(new Color(52, 152, 219))
                        .setTitle(i18n.t(lang, "ticket.panel_channel_title"))
                        .setDescription(i18n.t(lang, "ticket.panel_channel_desc"))
                        .build())
                .setComponents(ActionRow.of(channelMenu))
                .queue();
    }

    private void openBlacklistUserPicker(SlashCommandInteractionEvent event, String prefix, String lang, String promptKey) {
        String token = UUID.randomUUID().toString().replace("-", "");
        manageRequests.put(token, new ManageRequest(
                event.getUser().getIdLong(),
                event.getGuild().getIdLong(),
                System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(3)
        ));
        EntitySelectMenu userMenu = EntitySelectMenu.create(prefix + token, EntitySelectMenu.SelectTarget.USER)
                .setPlaceholder(i18n.t(lang, "ticket.blacklist_user_placeholder"))
                .setRequiredRange(1, 1)
                .build();
        event.replyEmbeds(new EmbedBuilder()
                        .setColor(new Color(230, 126, 34))
                        .setTitle(i18n.t(lang, promptKey))
                        .setDescription(i18n.t(lang, "ticket.blacklist_select_desc"))
                        .build())
                .addComponents(ActionRow.of(userMenu))
                .setEphemeral(true)
                .queue();
    }

    private void openBlacklistUserPicker(StringSelectInteractionEvent event, String prefix, String lang, String promptKey) {
        String token = UUID.randomUUID().toString().replace("-", "");
        manageRequests.put(token, new ManageRequest(
                event.getUser().getIdLong(),
                event.getGuild().getIdLong(),
                System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(3)
        ));
        EntitySelectMenu userMenu = EntitySelectMenu.create(prefix + token, EntitySelectMenu.SelectTarget.USER)
                .setPlaceholder(i18n.t(lang, "ticket.blacklist_user_placeholder"))
                .setRequiredRange(1, 1)
                .build();
        event.editMessageEmbeds(new EmbedBuilder()
                        .setColor(new Color(230, 126, 34))
                        .setTitle(i18n.t(lang, promptKey))
                        .setDescription(i18n.t(lang, "ticket.blacklist_select_desc"))
                        .build())
                .setComponents(ActionRow.of(userMenu))
                .queue();
    }

    private void handlePanelChannelSelect(EntitySelectInteractionEvent event, String lang) {
        String componentId = normalizeTicketInteractionId(event.getComponentId());
        String token = componentId.substring(PANEL_CHANNEL_SELECT_PREFIX.length());
        ManageRequest request = validateManageRequest(event, token, lang);
        if (request == null) {
            return;
        }
        List<IMentionable> values = event.getValues();
        if (values.isEmpty() || !(values.get(0) instanceof TextChannel target)) {
            event.reply(i18n.t(lang, "settings.validation_expected_text_channel")).setEphemeral(true).queue();
            return;
        }
        String panelMissing = formatMissingPermissions(event.getGuild().getSelfMember(), target,
                Permission.VIEW_CHANNEL, Permission.MESSAGE_SEND, Permission.MESSAGE_EMBED_LINKS);
        if (!"-".equals(panelMissing)) {
            event.reply(i18n.t(lang, "general.missing_permissions", Map.of("permissions", panelMissing)))
                    .setEphemeral(true)
                    .queue();
            return;
        }
        TicketConfig cfg = configAdapter.getTicket(event.getGuild().getIdLong());
        submitWork(() -> {
            ensureTicketCategories(event.getGuild(), lang);
            List<TicketConfig.TicketOption> options = resolveTicketOptions(cfg, lang);
            EmbedBuilder panel = new EmbedBuilder()
                    .setColor(new Color(cfg.getPanelColor()))
                    .setTitle(DiscordEmbedSanitizer.sanitizeTitle(resolvePublicPanelTitle(cfg, lang)))
                    .setDescription(DiscordEmbedSanitizer.sanitizeDescription(resolvePublicPanelDescription(cfg, lang)))
                    .setTimestamp(Instant.now());
            if (options.size() > 1) {
                for (TicketConfig.TicketOption option : options) {
                    panel.addField(
                            DiscordEmbedSanitizer.sanitizeFieldName(option.getLabel()),
                            DiscordEmbedSanitizer.sanitizeFieldValue(resolvePanelDescription(cfg, option, lang)),
                            false
                    );
                }
            }
            target.sendMessageEmbeds(panel.build())
                    .setComponents(buildOpenPanelComponents(cfg, lang))
                    .queue(
                            ok -> event.editMessage(i18n.t(lang, "ticket.panel_sent", Map.of("channel", target.getAsMention())))
                                    .setEmbeds()
                                    .setComponents()
                                    .queue(),
                            err -> event.editMessage(i18n.t(lang, "ticket.panel_send_failed"))
                                    .setEmbeds()
                                    .setComponents()
                                    .queue()
                    );
        });
    }

    private void handleBlacklistUserSelect(EntitySelectInteractionEvent event, String lang) {
        String componentId = normalizeTicketInteractionId(event.getComponentId());
        boolean addAction = componentId.startsWith(BLACKLIST_ADD_SELECT_PREFIX);
        String prefix = addAction ? BLACKLIST_ADD_SELECT_PREFIX : BLACKLIST_REMOVE_SELECT_PREFIX;
        String token = componentId.substring(prefix.length());
        ManageRequest request = validateManageRequest(event, token, lang);
        if (request == null) {
            return;
        }
        List<IMentionable> values = event.getValues();
        long userId;
        if (!values.isEmpty()) {
            IMentionable selected = values.get(0);
            if (selected instanceof User user) {
                userId = user.getIdLong();
            } else if (selected instanceof Member member) {
                userId = member.getIdLong();
            } else {
                event.reply(i18n.t(lang, "general.invalid_user")).setEphemeral(true).queue();
                return;
            }
        } else if (!event.getMentions().getUsers().isEmpty()) {
            userId = event.getMentions().getUsers().get(0).getIdLong();
        } else {
            event.reply(i18n.t(lang, "general.invalid_user")).setEphemeral(true).queue();
            return;
        }
        TicketConfig ticket = configAdapter.getTicket(event.getGuild().getIdLong());
        List<Long> blacklist = new ArrayList<>(ticket.getBlacklistedUserIds());
        String result;
        if (addAction) {
            if (blacklist.contains(userId)) {
                result = i18n.t(lang, "ticket.blacklist_already", Map.of("user", "<@" + userId + ">"));
            } else {
                blacklist.add(userId);
                configAdapter.updateTicket(event.getGuild().getIdLong(),
                        cfg -> cfg.withBlacklistedUserIds(blacklist));
                result = i18n.t(lang, "ticket.blacklist_added", Map.of("user", "<@" + userId + ">"));
            }
        } else {
            if (!blacklist.remove(userId)) {
                result = i18n.t(lang, "ticket.blacklist_not_found", Map.of("user", "<@" + userId + ">"));
            } else {
                configAdapter.updateTicket(event.getGuild().getIdLong(),
                        cfg -> cfg.withBlacklistedUserIds(blacklist));
                result = i18n.t(lang, "ticket.blacklist_removed", Map.of("user", "<@" + userId + ">"));
            }
        }
        event.editMessage(result)
                .setEmbeds()
                .setComponents()
                .queue();
    }

    private ManageRequest validateManageRequest(EntitySelectInteractionEvent event, String token, String lang) {
        ManageRequest request = manageRequests.remove(token);
        if (request == null || request.guildId != event.getGuild().getIdLong() || request.userId != event.getUser().getIdLong()) {
            event.reply(i18n.t(lang, "ticket.request_expired")).setEphemeral(true).queue();
            return null;
        }
        if (request.expiresAtMillis < System.currentTimeMillis()) {
            event.reply(i18n.t(lang, "ticket.request_expired")).setEphemeral(true).queue();
            return null;
        }
        return request;
    }

    private ManageRequest validateManageRequest(StringSelectInteractionEvent event, String token, String lang) {
        ManageRequest request = manageRequests.remove(token);
        if (request == null || request.guildId != event.getGuild().getIdLong() || request.userId != event.getUser().getIdLong()) {
            event.reply(i18n.t(lang, "ticket.request_expired")).setEphemeral(true).queue();
            return null;
        }
        if (request.expiresAtMillis < System.currentTimeMillis()) {
            event.reply(i18n.t(lang, "ticket.request_expired")).setEphemeral(true).queue();
            return null;
        }
        return request;
    }

    private EmbedBuilder actionResultEmbed(String lang, String message, Color color) {
        return new EmbedBuilder()
                .setColor(color)
                .setTitle(DiscordEmbedSanitizer.sanitizeTitle(i18n.t(lang, "ticket.action_menu_title")))
                .setDescription(DiscordEmbedSanitizer.sanitizeDescription(message));
    }

    private String ticketActionLabel(String lang, String action) {
        boolean zhCn = "zh-CN".equalsIgnoreCase(lang);
        boolean zh = lang != null && lang.toLowerCase().startsWith("zh");
        return switch (action) {
            case ACTION_ENABLE -> zh ? "\u555f\u7528/\u505c\u7528" : "Enable/Disable";
            case ACTION_STATUS -> zh ? "\u72c0\u614b" : "Status";
            case ACTION_PANEL -> zh ? "\u767c\u9001\u9762\u677f" : "Send Panel";
            case ACTION_CLOSE -> zh ? (zhCn ? "\u5173\u95ed\u5f53\u524d\u5de5\u5355" : "\u95dc\u9589\u76ee\u524d\u5ba2\u670d\u55ae") : "Close Current Ticket";
            case ACTION_LIMIT -> zh ? (zhCn ? "\u8bbe\u5b9a\u5de5\u5355\u4e0a\u9650" : "\u8a2d\u5b9a\u5ba2\u670d\u55ae\u4e0a\u9650") : "Set Ticket Limit";
            case ACTION_BLACKLIST_ADD -> zh ? (zhCn ? "\u9ed1\u540d\u5355\u65b0\u589e" : "\u9ed1\u540d\u55ae\u65b0\u589e") : "Blacklist Add";
            case ACTION_BLACKLIST_REMOVE -> zh ? (zhCn ? "\u9ed1\u540d\u5355\u79fb\u9664" : "\u9ed1\u540d\u55ae\u79fb\u9664") : "Blacklist Remove";
            case ACTION_BLACKLIST_LIST -> zh ? (zhCn ? "\u9ed1\u540d\u5355\u5217\u8868" : "\u9ed1\u540d\u55ae\u5217\u8868") : "Blacklist List";
            default -> action;
        };
    }

    private Modal buildLimitModal(String lang, int currentValue) {
        TextInput valueInput = TextInput.create("value", TextInputStyle.SHORT)
                .setRequired(true)
                .setPlaceholder(i18n.t(lang, "ticket.limit_modal_placeholder"))
                .setValue(String.valueOf(Math.max(1, currentValue)))
                .setMaxLength(2)
                .build();
        return Modal.create(LIMIT_MODAL_ID, i18n.t(lang, "ticket.limit_modal_title"))
                .addComponents(Label.of(i18n.t(lang, "ticket.limit_modal_label"), valueInput))
                .build();
    }

    private void handleLimitModal(ModalInteractionEvent event, String lang) {
        if (!has(event.getMember(), Permission.MANAGE_SERVER)) {
            event.reply(i18n.t(lang, "general.missing_permissions", Map.of("permissions", Permission.MANAGE_SERVER.getName())))
                    .setEphemeral(true)
                    .queue();
            return;
        }
        String raw = event.getValue("value") == null ? "" : event.getValue("value").getAsString().trim();
        int value;
        try {
            value = Integer.parseInt(raw);
        } catch (NumberFormatException ignored) {
            event.reply(i18n.t(lang, "ticket.limit_invalid")).setEphemeral(true).queue();
            return;
        }
        if (value < 1 || value > 20) {
            event.reply(i18n.t(lang, "ticket.limit_invalid")).setEphemeral(true).queue();
            return;
        }
        configAdapter.updateTicket(event.getGuild().getIdLong(),
                cfg -> cfg.withMaxOpenPerUser(value));
        event.reply(i18n.t(lang, "general.settings_saved",
                        Map.of("key", i18n.t(lang, "settings.key_ticket_maxOpenPerUser"),
                                "value", String.valueOf(value))))
                .setEphemeral(true)
                .queue();
    }

    private void beginOpenFlow(ButtonInteractionEvent event, TicketConfig.TicketOption option, String lang) {
        TicketConfig cfg = configAdapter.getTicket(event.getGuild().getIdLong());
        if (isBlacklisted(cfg, event.getUser().getIdLong())) {
            event.reply(i18n.t(lang, "ticket.blacklist_denied"))
                    .setEphemeral(true)
                    .queue();
            return;
        }
        int openCount = ticketService.countOpenTicketsByOwner(event.getGuild().getIdLong(), event.getUser().getIdLong());
        if (openCount >= cfg.getMaxOpenPerUser()) {
            event.reply(i18n.t(lang, "ticket.max_open_reached",
                            Map.of("max", String.valueOf(cfg.getMaxOpenPerUser()))))
                    .setEphemeral(true)
                    .queue();
            return;
        }
        if (option.isPreOpenFormEnabled()) {
            String token = UUID.randomUUID().toString().replace("-", "");
            openRequests.put(token, new OpenRequest(
                    event.getUser().getIdLong(),
                    event.getGuild().getIdLong(),
                    option.getId(),
                    System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(3)
            ));
            Modal modal = buildOpenTicketModal(cfg, option, token, lang);
            event.replyModal(modal).queue();
            return;
        }
        event.deferReply(true).queue();
        submitWork(() -> createTicket(
                event.getGuild(),
                event.getMember(),
                option.getId(),
                "",
                msg -> event.getHook().sendMessage(msg).queue()
        ));
    }

    private void beginOpenFlow(StringSelectInteractionEvent event, TicketConfig.TicketOption option, String lang) {
        TicketConfig cfg = configAdapter.getTicket(event.getGuild().getIdLong());
        if (isBlacklisted(cfg, event.getUser().getIdLong())) {
            event.reply(i18n.t(lang, "ticket.blacklist_denied"))
                    .setEphemeral(true)
                    .queue();
            return;
        }
        int openCount = ticketService.countOpenTicketsByOwner(event.getGuild().getIdLong(), event.getUser().getIdLong());
        if (openCount >= cfg.getMaxOpenPerUser()) {
            event.reply(i18n.t(lang, "ticket.max_open_reached",
                            Map.of("max", String.valueOf(cfg.getMaxOpenPerUser()))))
                    .setEphemeral(true)
                    .queue();
            return;
        }
        if (option.isPreOpenFormEnabled()) {
            String token = UUID.randomUUID().toString().replace("-", "");
            openRequests.put(token, new OpenRequest(
                    event.getUser().getIdLong(),
                    event.getGuild().getIdLong(),
                    option.getId(),
                    System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(3)
            ));
            Modal modal = buildOpenTicketModal(cfg, option, token, lang);
            event.replyModal(modal).queue();
            return;
        }
        event.deferReply(true).queue();
        submitWork(() -> createTicket(
                event.getGuild(),
                event.getMember(),
                option.getId(),
                "",
                msg -> event.getHook().sendMessage(msg).queue()
        ));
    }

    private void createTicket(Guild guild,
                              Member member,
                              String optionId,
                              String summary,
                              Consumer<String> reply) {
        if (guild == null || member == null) {
            return;
        }
        String lang = configAdapter.getLanguage(guild.getIdLong());
        TicketConfig cfg = configAdapter.getTicket(guild.getIdLong());
        if (!cfg.isEnabled()) {
            reply.accept(i18n.t(lang, "ticket.disabled"));
            return;
        }
        if (isBlacklisted(cfg, member.getIdLong())) {
            reply.accept(i18n.t(lang, "ticket.blacklist_denied"));
            return;
        }
        int openCount = ticketService.countOpenTicketsByOwner(guild.getIdLong(), member.getIdLong());
        if (openCount >= cfg.getMaxOpenPerUser()) {
            reply.accept(i18n.t(lang, "ticket.max_open_reached",
                    Map.of("max", String.valueOf(cfg.getMaxOpenPerUser()))));
            return;
        }
        TicketConfig.TicketOption option = findTicketOption(cfg, optionId, lang);
        if (option == null) {
            reply.accept(i18n.t(lang, "general.unknown_command"));
            return;
        }
        String guildMissing = formatMissingPermissions(guild.getSelfMember(), Permission.MANAGE_CHANNEL);
        if (!"-".equals(guildMissing)) {
            reply.accept(i18n.t(lang, "general.missing_permissions", Map.of("permissions", guildMissing)));
            return;
        }
        TicketCategoryPair pair = ensureTicketCategories(guild, lang);
        Category openCategory = pair.openCategory;
        if (openCategory == null) {
            reply.accept(i18n.t(lang, "ticket.category_create_failed"));
            return;
        }

        String channelName = ("ticket-" + sanitize(member.getEffectiveName())).toLowerCase();
        if (channelName.length() > 90) {
            channelName = channelName.substring(0, 90);
        }

        var createAction = guild.createTextChannel(channelName).setParent(openCategory);
        createAction = createAction.addRolePermissionOverride(
                guild.getPublicRole().getIdLong(),
                0L,
                VIEW_CHANNEL
        ).addMemberPermissionOverride(
                member.getIdLong(),
                OWNER_ACCESS,
                0L
        ).addMemberPermissionOverride(
                guild.getSelfMember().getIdLong(),
                BOT_ACCESS,
                0L
        );

        for (Long roleId : cfg.getSupportRoleIds()) {
            Role supportRole = guild.getRoleById(roleId);
            if (supportRole == null || supportRole.isPublicRole()) {
                continue;
            }
            createAction = createAction.addRolePermissionOverride(
                    supportRole.getIdLong(),
                    SUPPORT_ACCESS,
                    0L
            );
        }

        for (Role role : guild.getRoles()) {
            if (role.isPublicRole()) {
                continue;
            }
            if (role.hasPermission(Permission.MANAGE_SERVER)) {
                createAction = createAction.addRolePermissionOverride(
                        role.getIdLong(),
                        TICKET_ACCESS,
                        0L
                );
            }
        }

        TextChannel channel = createAction.complete();
        if (channel == null) {
            reply.accept(i18n.t(lang, "ticket.create_failed"));
            return;
        }

        String finalType = resolveTicketOptionLabel(option, lang, false);
        ticketService.createTicket(
                guild.getIdLong(),
                channel.getIdLong(),
                member.getIdLong(),
                finalType,
                summary
        );
        String welcome = applyWelcomeTemplate(resolveWelcomeMessage(cfg, option, lang), member.getAsMention(), finalType, summary, lang);
        String commandHelp = "\n\n" + i18n.t(lang, "ticket.open_command_help");
        String description = DiscordEmbedSanitizer.truncate(welcome,
                DiscordEmbedSanitizer.DESCRIPTION_MAX_LENGTH - commandHelp.length()) + commandHelp;
        EmbedBuilder welcomeEmbed = new EmbedBuilder()
                .setColor(new Color(88, 101, 242))
                .setTitle(DiscordEmbedSanitizer.sanitizeTitle(resolvePanelTitle(cfg, option, lang)))
                .setDescription(DiscordEmbedSanitizer.sanitizeDescription(description))
                .addField(
                        DiscordEmbedSanitizer.sanitizeFieldName(i18n.t(lang, "ticket.field_type")),
                        DiscordEmbedSanitizer.sanitizeFieldValue(finalType),
                        true
                )
                .setTimestamp(Instant.now());
        if (summary != null && !summary.isBlank()) {
            welcomeEmbed.addField(
                    DiscordEmbedSanitizer.sanitizeFieldName(i18n.t(lang, "ticket.field_summary")),
                    DiscordEmbedSanitizer.sanitizeFieldValue(summary),
                    false
            );
        }
        channel.sendMessage(member.getAsMention())
                .setEmbeds(welcomeEmbed.build())
                .addComponents(ActionRow.of(Button.danger(CLOSE_BUTTON_ID, i18n.t(lang, "ticket.close_button"))))
                .queue(success -> {
                }, error -> {
                });

        reply.accept(i18n.t(lang, "ticket.opened_reply", Map.of("channel", channel.getAsMention())));
        ticketService.touchTicketMessage(guild.getIdLong(), channel.getIdLong(), member.getIdLong());
    }

    void closeTicketChannel(Guild guild, TextChannel channel, com.norule.musicbot.TicketService.TicketRecord record,
                            String closedBy, Long closedByUserId, String reason, boolean autoClosed, Consumer<String> reply) {
        var current = ticketService.getTicket(guild.getIdLong(), channel.getIdLong());
        if (current == null || current.isClosed() != record.isClosed() || current.getClosedAt() != record.getClosedAt()) {
            reply.accept("ticket.not_ticket_channel");
            return;
        }
        if (autoClosed && current.getLastInteractionAt() != record.getLastInteractionAt()) {
            return;
        }
        String lang = configAdapter.getLanguage(guild.getIdLong());
        if (!updateTicketChannelAccess(guild, channel, current.getOwnerId(), true, lang)) {
            reply.accept("ticket.channel_update_failed");
            return;
        }
        if (current.isClosed()) {
            reply.accept("ticket.closed_access_updated");
            return;
        }

        String finalReason = reason == null || reason.isBlank()
                ? (autoClosed ? i18n.t(lang, "ticket.auto_close_reason") : i18n.t(lang, "ticket.close_reason_default"))
                : reason;
        com.norule.musicbot.TicketService.TicketRecord closedRecord = ticketService.closeTicket(
                guild.getIdLong(),
                channel.getIdLong(),
                finalReason,
                autoClosed ? null : closedByUserId
        );
        Path transcriptFile = ticketService.writeTranscriptHtml(guild.getIdLong(), guild.getName(), channel, closedRecord == null ? current : closedRecord, closedBy);
        if (transcriptFile != null) {
            ticketService.setTranscriptPath(guild.getIdLong(), channel.getIdLong(), transcriptFile.toAbsolutePath().normalize().toString());
        }

        EmbedBuilder closedEmbed = new EmbedBuilder()
                .setColor(new Color(231, 76, 60))
                .setTitle(DiscordEmbedSanitizer.sanitizeTitle(i18n.t(lang, "ticket.closed_title")))
                .setDescription(DiscordEmbedSanitizer.sanitizeDescription(i18n.t(
                        lang,
                        autoClosed ? "ticket.closed_desc_auto" : "ticket.closed_desc_manual",
                        Map.of("user", closedBy)
                )))
                .addField(
                        DiscordEmbedSanitizer.sanitizeFieldName(i18n.t(lang, "ticket.field_reason")),
                        DiscordEmbedSanitizer.sanitizeFieldValue(finalReason),
                        false
                )
                .setTimestamp(Instant.now());

        if (transcriptFile != null && Files.exists(transcriptFile)) {
            channel.sendMessageEmbeds(closedEmbed.build())
                    .addFiles(FileUpload.fromData(transcriptFile.toFile()))
                    .queue(msg -> {
                        String transcriptUrl = msg.getAttachments().isEmpty() ? "" : msg.getAttachments().get(0).getUrl();
                        notifyParticipantsByDm(guild, closedRecord == null ? current : closedRecord, transcriptFile, transcriptUrl, lang);
                        sendClosedManageActions(guild, channel, lang);
                    }, error -> channel.sendMessageEmbeds(closedEmbed.build()).queue(s -> sendClosedManageActions(guild, channel, lang)));
        } else {
            channel.sendMessageEmbeds(closedEmbed.build()).queue(s -> {
                notifyParticipantsByDm(guild, closedRecord == null ? current : closedRecord, null, "", lang);
                sendClosedManageActions(guild, channel, lang);
            });
        }
        reply.accept("ticket.closed_title");
    }

    private void sendClosedManageActions(Guild guild, TextChannel channel, String lang) {
        if (guild == null || channel == null) {
            return;
        }
        channel.sendMessage(i18n.t(lang, "ticket.closed_manage_prompt"))
                .addComponents(ActionRow.of(
                        Button.primary(REOPEN_BUTTON_PREFIX + channel.getId(), i18n.t(lang, "ticket.reopen_button")),
                        Button.danger(DELETE_BUTTON_PREFIX + channel.getId(), i18n.t(lang, "ticket.delete_button"))
                ))
                .queue(success -> {
                }, error -> {
                });
    }

    void reopenTicketChannel(Guild guild, TextChannel channel, com.norule.musicbot.TicketService.TicketRecord record,
                             Consumer<String> reply) {
        var current = ticketService.getTicket(guild.getIdLong(), channel.getIdLong());
        if (current == null || !current.isClosed() || current.getClosedAt() != record.getClosedAt()) {
            reply.accept("ticket.not_ticket_channel");
            return;
        }
        String lang = configAdapter.getLanguage(guild.getIdLong());
        if (!updateTicketChannelAccess(guild, channel, current.getOwnerId(), false, lang)) {
            reply.accept("ticket.channel_update_failed");
            return;
        }
        ticketService.reopenTicket(guild.getIdLong(), record.getChannelId());
        channel.sendMessage(i18n.t(lang, "ticket.reopened")).queue(success -> {
        }, error -> {
        });
        reply.accept("ticket.reopened");
    }

    private boolean updateTicketChannelAccess(Guild guild, TextChannel channel, long ownerId, boolean closed, String lang) {
        try {
            TicketCategoryPair categories = ensureTicketCategories(guild, lang);
            Category parent = closed ? categories.closedCategory : categories.openCategory;
            List<Long> supportRoleIds = configAdapter.getTicket(guild.getIdLong()).getSupportRoleIds();
            TextChannelManager manager = configureTicketChannelAccess(guild, channel, ownerId, closed, supportRoleIds);
            if (parent != null) {
                manager.setParent(parent);
            }
            // Send the category and overwrites together and wait before changing the stored ticket state.
            manager.timeout(30, TimeUnit.SECONDS).complete();
            return true;
        } catch (ErrorResponseException | PermissionException | CompletionException | IllegalStateException | RejectedExecutionException error) {
            Object detail = error instanceof ErrorResponseException response ? response.getErrorResponse()
                    : error instanceof PermissionException missing ? missing.getPermission() : error.getClass().getSimpleName();
            LOG.warn("Ticket channel update failed: guildId={}, channelId={}, closed={}, error={}",
                    guild.getIdLong(), channel.getIdLong(), closed, detail);
            return false;
        }
    }

    private static TextChannelManager configureTicketChannelAccess(Guild guild, TextChannel channel, long ownerId,
                                                                   boolean closed, List<Long> supportRoleIds) {
        TextChannelManager manager = channel.getManager();
        Map<Long, PermissionOverride> overrides = new HashMap<>();
        for (PermissionOverride override : channel.getPermissionOverrides()) {
            overrides.put(override.getIdLong(), override);
        }

        long publicRoleId = guild.getPublicRole().getIdLong();
        long botId = guild.getSelfMember().getIdLong();
        updateTicketOverride(manager, overrides.remove(publicRoleId), publicRoleId, false, 0L, VIEW_CHANNEL, 0L);
        updateTicketOverride(manager, overrides.remove(botId), botId, true, BOT_ACCESS, 0L, 0L);
        // A member-level denial would also block an owner who holds a support role.
        updateTicketOverride(manager, overrides.remove(ownerId), ownerId, true,
                closed ? 0L : OWNER_ACCESS, 0L, closed ? TICKET_ACCESS : 0L);

        for (Role role : guild.getRoles()) {
            if (role.isPublicRole()) {
                continue;
            }
            long roleId = role.getIdLong();
            long allow = supportRoleIds.contains(roleId) ? SUPPORT_ACCESS : 0L;
            if (allow == 0L && (role.hasPermission(Permission.MANAGE_SERVER) || role.hasPermission(Permission.MANAGE_CHANNEL))) {
                allow = TICKET_ACCESS;
            }
            if (allow != 0L) {
                updateTicketOverride(manager, overrides.remove(roleId), roleId, false, allow, 0L, 0L);
            }
        }
        for (PermissionOverride override : overrides.values()) {
            if ((override.getAllowedRaw() & VIEW_CHANNEL) != 0L) {
                updateTicketOverride(manager, override, override.getIdLong(), override.isMemberOverride(), 0L, 0L, VIEW_CHANNEL);
            }
        }
        return manager;
    }

    private static void updateTicketOverride(TextChannelManager manager, PermissionOverride existing, long id, boolean member,
                                             long grant, long deny, long inherit) {
        long previousAllowed = existing == null ? 0L : existing.getAllowedRaw();
        long previousDenied = existing == null ? 0L : existing.getDeniedRaw();
        long allowed = (previousAllowed & ~(deny | inherit)) | grant;
        long denied = (previousDenied & ~(grant | inherit)) | deny;
        if ((allowed | denied) == 0L) {
            manager.removePermissionOverride(id);
        } else if (member) {
            manager.putMemberPermissionOverride(id, allowed, denied);
        } else {
            manager.putRolePermissionOverride(id, allowed, denied);
        }
    }

    private void deleteTicketChannel(Guild guild, TextChannel channel, long channelId) {
        if (guild == null || channel == null) {
            return;
        }
        String lang = configAdapter.getLanguage(guild.getIdLong());
        ticketService.deleteTicket(guild.getIdLong(), channelId);
        channel.delete().reason(i18n.t(lang, "ticket.delete_reason")).queue(success -> {
        }, error -> {
        });
    }

    private void notifyParticipantsByDm(Guild guild,
                                        com.norule.musicbot.TicketService.TicketRecord record,
                                        Path transcriptFile,
                                        String transcriptUrl,
                                        String lang) {
        var current = jda;
        if (record == null || current == null) {
            return;
        }
        Set<Long> targets = new HashSet<>(record.getParticipants());
        targets.add(record.getOwnerId());
        boolean hasFile = transcriptFile != null && Files.exists(transcriptFile);
        for (Long userId : targets) {
            if (userId == null || userId <= 0) {
                continue;
            }
            current.retrieveUserById(userId).queue(user -> {
                        if (hasFile) {
                            user.openPrivateChannel()
                                    .flatMap(ch -> ch.sendMessage(i18n.t(lang, "ticket.transcript_dm_attached",
                                                    Map.of("guild", guild.getName())))
                                            .addFiles(FileUpload.fromData(transcriptFile.toFile())))
                                    .queue(success -> {
                                    }, error -> {
                                    });
                            return;
                        }
                        if (transcriptUrl != null && !transcriptUrl.isBlank()) {
                            user.openPrivateChannel()
                                    .flatMap(ch -> ch.sendMessage(i18n.t(lang, "ticket.transcript_dm",
                                            Map.of("guild", guild.getName(), "url", transcriptUrl))))
                                    .queue(success -> {
                                    }, error -> {
                                    });
                        }
                    },
                    error -> {
                    });
        }
    }

    private boolean canCloseTicket(Member member, com.norule.musicbot.TicketService.TicketRecord record) {
        if (member == null || record == null) {
            return false;
        }
        return (!record.isClosed() && member.getIdLong() == record.getOwnerId())
                || canManageClosedActions(member, member.getGuild().getIdLong());
    }

    private boolean canManageClosedActions(Member member, long guildId) {
        if (member == null) {
            return false;
        }
        return member.hasPermission(Permission.MANAGE_CHANNEL)
                || member.hasPermission(Permission.MANAGE_SERVER)
                || isSupportMember(member, guildId);
    }

    private boolean isSupportMember(Member member, long guildId) {
        if (member == null) {
            return false;
        }
        List<Long> supportRoleIds = configAdapter.getTicket(guildId).getSupportRoleIds();
        if (supportRoleIds.isEmpty()) {
            return false;
        }
        Set<Long> roleIds = new HashSet<>();
        for (Role role : member.getRoles()) {
            roleIds.add(role.getIdLong());
        }
        for (Long roleId : supportRoleIds) {
            if (roleIds.contains(roleId)) {
                return true;
            }
        }
        return false;
    }

    private long parseChannelIdFromButton(String componentId, String prefix, long fallback) {
        if (componentId == null || !componentId.startsWith(prefix)) {
            return fallback;
        }
        String raw = componentId.substring(prefix.length()).trim();
        if (raw.isBlank()) {
            return fallback;
        }
        try {
            return Long.parseLong(raw);
        } catch (Exception ignored) {
            return fallback;
        }
    }

    private TicketCategoryPair ensureTicketCategories(Guild guild, String lang) {
        TicketConfig cfg = configAdapter.getTicket(guild.getIdLong());
        Long openCategoryId = cfg.getOpenCategoryId();
        Long closedCategoryId = cfg.getClosedCategoryId();
        Category open = openCategoryId == null ? null : guild.getCategoryById(openCategoryId);
        Category closed = closedCategoryId == null ? null : guild.getCategoryById(closedCategoryId);
        boolean changed = false;

        if (open == null) {
            open = guild.createCategory(i18n.t(lang, "ticket.default_open_category_name")).complete();
            if (open != null) {
                openCategoryId = open.getIdLong();
                changed = true;
            }
        }
        if (closed == null) {
            closed = guild.createCategory(i18n.t(lang, "ticket.default_closed_category_name")).complete();
            if (closed != null) {
                closedCategoryId = closed.getIdLong();
                changed = true;
            }
        }

        if (changed) {
            Long finalOpenCategoryId = openCategoryId;
            Long finalClosedCategoryId = closedCategoryId;
            configAdapter.updateTicket(guild.getIdLong(), current -> current
                    .withOpenCategoryId(finalOpenCategoryId)
                    .withClosedCategoryId(finalClosedCategoryId));
        }

        return new TicketCategoryPair(open, closed);
    }

    private void autoCloseStaleTickets() {
        var current = jda;
        if (current == null) {
            return;
        }
        long now = System.currentTimeMillis();
        for (Guild guild : current.getGuilds()) {
            TicketConfig cfg = configAdapter.getTicket(guild.getIdLong());
            if (!cfg.isEnabled()) {
                continue;
            }
            long cutoff = now - TimeUnit.DAYS.toMillis(Math.max(1, cfg.getAutoCloseDays()));
            for (com.norule.musicbot.TicketService.TicketRecord record : ticketService.getOpenTickets(guild.getIdLong())) {
                if (record.getLastInteractionAt() > cutoff) {
                    continue;
                }
                TextChannel channel = guild.getTextChannelById(record.getChannelId());
                if (channel == null) {
                    ticketService.closeTicket(guild.getIdLong(), record.getChannelId(), "Auto closed (channel missing)");
                    continue;
                }
                closeTicketChannel(guild, channel, record, "AutoClose", null, "", true, ignored -> {});
            }
        }
    }

    private String applyWelcomeTemplate(String template, String userMention, String typeLabel, String summary, String lang) {
        String text = template == null ? "" : template;
        if (text.isBlank()) {
            text = i18n.t(lang, "ticket.default_welcome_message");
        }
        return text.replace("{user}", userMention == null ? "-" : userMention)
                .replace("{type}", typeLabel == null ? "-" : typeLabel)
                .replace("{summary}", summary == null || summary.isBlank() ? "-" : summary);
    }

    private String resolveWelcomeMessage(TicketConfig cfg, TicketConfig.TicketOption option, String lang) {
        String configured = option == null ? "" : option.getWelcomeMessage();
        if (configured == null || configured.isBlank()) {
            configured = cfg.getWelcomeMessage();
        }
        return configured == null || configured.isBlank()
                ? i18n.t(lang, "ticket.default_welcome_message")
                : configured;
    }

    private String sanitize(String raw) {
        if (raw == null || raw.isBlank()) {
            return "user";
        }
        String value = raw.toLowerCase().replaceAll("[^a-z0-9\\u4e00-\\u9fa5_-]", "-");
        value = value.replaceAll("-{2,}", "-");
        if (value.startsWith("-")) {
            value = value.substring(1);
        }
        if (value.endsWith("-")) {
            value = value.substring(0, value.length() - 1);
        }
        return value.isBlank() ? "user" : value;
    }

    private String normalizeTicketInteractionId(String rawId) {
        if (rawId == null) {
            return "";
        }
        if (rawId.startsWith("ticket:")) {
            return rawId.replace(':', '_');
        }
        return rawId;
    }

    private boolean isBlacklisted(TicketConfig cfg, long userId) {
        if (cfg == null || userId <= 0L) {
            return false;
        }
        return cfg.getBlacklistedUserIds().contains(userId);
    }

    private void cleanupExpiredRequests() {
        long now = System.currentTimeMillis();
        openRequests.entrySet().removeIf(e -> e.getValue().expiresAtMillis < now);
        manageRequests.entrySet().removeIf(e -> e.getValue().expiresAtMillis < now);
    }

    private boolean has(Member member, Permission permission) {
        return member != null && member.hasPermission(permission);
    }

    private String formatMissingPermissions(Member member, Permission... permissions) {
        if (member == null) {
            return "-";
        }
        Set<String> names = new HashSet<>();
        for (Permission permission : permissions) {
            if (!member.hasPermission(permission)) {
                names.add(permission.getName());
            }
        }
        return names.isEmpty() ? "-" : String.join(", ", names);
    }

    private String formatMissingPermissions(Member member, TextChannel channel, Permission... permissions) {
        if (member == null || channel == null) {
            return "-";
        }
        Set<String> names = new HashSet<>();
        for (Permission permission : permissions) {
            if (!member.hasPermission(channel, permission)) {
                names.add(permission.getName());
            }
        }
        return names.isEmpty() ? "-" : String.join(", ", names);
    }

    private Modal buildOpenTicketModal(TicketConfig cfg, TicketConfig.TicketOption option, String token, String lang) {
        String modalTitle = firstNonBlank(option.getPreOpenFormTitle(), firstNonBlank(cfg.getPreOpenFormTitle(), i18n.t(lang, "ticket.open_modal_title")));
        String modalLabel = firstNonBlank(option.getPreOpenFormLabel(), firstNonBlank(cfg.getPreOpenFormLabel(), i18n.t(lang, "ticket.open_modal_label")));
        String modalPlaceholder = firstNonBlank(option.getPreOpenFormPlaceholder(), firstNonBlank(cfg.getPreOpenFormPlaceholder(), i18n.t(lang, "ticket.summary_placeholder")));
        TextInput summaryInput = TextInput.create("summary", TextInputStyle.PARAGRAPH)
                .setRequired(false)
                .setPlaceholder(modalPlaceholder)
                .setMaxLength(500)
                .build();
        return Modal.create(OPEN_MODAL_PREFIX + token, modalTitle)
                .addComponents(Label.of(modalLabel, summaryInput))
                .build();
    }

    private String firstNonBlank(String configured, String fallback) {
        if (configured != null && !configured.trim().isBlank()) {
            return configured.trim();
        }
        return fallback == null ? "" : fallback;
    }

    private String boolText(String lang, boolean value) {
        return i18n.t(lang, value ? "settings.info_bool_on" : "settings.info_bool_off");
    }
}






