package com.norule.musicbot.discord.bot.app;

import com.norule.musicbot.discord.bot.gateway.command.meta.DevMusicInfoCommandHandler;
import com.norule.musicbot.discord.bot.gateway.DiscordBackgroundRestQueue;
import com.norule.musicbot.discord.bot.gateway.command.meta.DevMusicPanelCommandHandler;
import com.norule.musicbot.service.music.MusicPanelBindingService;
import com.norule.musicbot.service.music.MusicCommandChannelProvisioningService;
import com.norule.musicbot.config.*;
import com.norule.musicbot.config.domain.MinecraftStatusConfig;
import com.norule.musicbot.config.domain.GuildDomainConfigAdapter;
import com.norule.musicbot.config.domain.RuntimeConfigSnapshot;
import com.norule.musicbot.discord.bot.gateway.InteractionRouter;
import com.norule.musicbot.discord.bot.gateway.command.CommandNames;
import com.norule.musicbot.discord.bot.gateway.command.CommandOptions;
import com.norule.musicbot.discord.bot.gateway.command.game.NumberChainCommandHandler;
import com.norule.musicbot.discord.bot.gateway.command.game.WordChainCommandHandler;
import com.norule.musicbot.discord.bot.gateway.command.honeypot.HoneypotCommandHandler;
import com.norule.musicbot.discord.bot.gateway.command.music.HistoryCommandHandler;
import com.norule.musicbot.discord.bot.gateway.command.music.MusicPlaybackCommandHandler;
import com.norule.musicbot.discord.bot.gateway.command.music.MusicPlaybackText;
import com.norule.musicbot.discord.bot.gateway.command.music.PlaylistCommandHandler;
import com.norule.musicbot.discord.bot.gateway.command.meta.HelpCommandHandler;
import com.norule.musicbot.discord.bot.gateway.command.meta.InfoCommandHandler;
import com.norule.musicbot.discord.bot.gateway.command.meta.PingCommandHandler;
import com.norule.musicbot.discord.bot.gateway.command.minecraft.MinecraftStatusCommandHandler;
import com.norule.musicbot.discord.bot.gateway.command.music.MusicStatsCommandHandler;
import com.norule.musicbot.discord.bot.gateway.command.leveling.LevelCommandHandler;
import com.norule.musicbot.discord.bot.gateway.command.registry.DiscordCommandCatalog;
import com.norule.musicbot.discord.bot.gateway.component.ComponentIds;
import com.norule.musicbot.discord.bot.gateway.panel.MusicPanelController;
import com.norule.musicbot.discord.bot.gateway.panel.MusicPanelStateStore;
import com.norule.musicbot.discord.bot.gateway.panel.RefreshReason;
import com.norule.musicbot.discord.bot.gateway.command.moderation.AntiDuplicateCommandHandler;
import com.norule.musicbot.discord.bot.gateway.command.moderation.DeleteMessagesCommandHandler;
import com.norule.musicbot.discord.bot.gateway.command.moderation.WarningCommandHandler;
import com.norule.musicbot.discord.bot.gateway.command.privateroom.PrivateRoomSettingsCommandHandler;
import com.norule.musicbot.discord.bot.gateway.command.report.ReportCommandHandler;
import com.norule.musicbot.discord.bot.gateway.command.quest.QuestNotificationCommandHandler;
import com.norule.musicbot.discord.bot.gateway.command.settings.SettingsCommandHandler;
import com.norule.musicbot.discord.bot.gateway.command.shorturl.UrlCommandHandler;
import com.norule.musicbot.discord.bot.gateway.command.welcome.WelcomeCommandHandler;
import com.norule.musicbot.discord.bot.service.stats.MessageStatsEventService;
import com.norule.musicbot.domain.music.*;
import com.norule.musicbot.i18n.*;
import com.norule.musicbot.gateway.minecraft.McSrvStatGateway;
import com.norule.musicbot.*;
import com.norule.musicbot.discord.bot.infra.CommandRegistrar;
import com.norule.musicbot.ops.minecraft.MinecraftStatusOps;
import com.norule.musicbot.discord.bot.ops.ticket.TicketOps;
import com.norule.musicbot.discord.bot.ops.selfrole.SelfRoleOps;
import com.norule.musicbot.discord.bot.gateway.command.selfrole.SelfRoleCommandHandler;
import com.norule.musicbot.discord.bot.ops.wordchain.WordChainOps;

import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.channel.middleman.GuildChannel;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.entities.channel.middleman.AudioChannel;
import net.dv8tion.jda.api.events.interaction.ModalInteractionEvent;
import net.dv8tion.jda.api.events.interaction.command.CommandAutoCompleteInteractionEvent;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.EntitySelectInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.StringSelectInteractionEvent;
import net.dv8tion.jda.api.events.message.MessageReceivedEvent;
import net.dv8tion.jda.api.events.guild.GuildJoinEvent;
import net.dv8tion.jda.api.events.session.ReadyEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import net.dv8tion.jda.api.interactions.commands.build.CommandData;
import net.dv8tion.jda.api.components.buttons.Button;
import net.dv8tion.jda.api.components.selections.StringSelectMenu;

import java.awt.Color;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
public class MusicCommandService extends ListenerAdapter {
    public static final String OPTION_WELCOME_CHANNEL_ZH = "\u983b\u9053";
    public static final String OPTION_QUERY_ZH = "query";
    public static final String OPTION_VOLUME_VALUE_ZH = "\u97f3\u91cf";
    public static final String OPTION_SPEED_VALUE_ZH = "\u500d\u901f";
    public static final String HELP_SELECT_ID = ComponentIds.HELP_SELECT_ID;
    public static final String HELP_BUTTON_PREFIX = ComponentIds.HELP_BUTTON_PREFIX;
    public static final String WELCOME_MODAL_ID = ComponentIds.WELCOME_MODAL_ID;
    public static final String PANEL_PLAY_PAUSE = ComponentIds.PANEL_PLAY_PAUSE;
    public static final String PANEL_SKIP = ComponentIds.PANEL_SKIP;
    public static final String PANEL_STOP = ComponentIds.PANEL_STOP;
    public static final String PANEL_LEAVE = ComponentIds.PANEL_LEAVE;
    public static final String PANEL_REPEAT_TOGGLE = ComponentIds.PANEL_REPEAT_TOGGLE;
    public static final String PANEL_AUTOPLAY_TOGGLE = ComponentIds.PANEL_AUTOPLAY_TOGGLE;
    public static final String PANEL_VOLUME_DOWN = ComponentIds.PANEL_VOLUME_DOWN;
    public static final String PANEL_VOLUME_UP = ComponentIds.PANEL_VOLUME_UP;
    public static final String PANEL_REFRESH = ComponentIds.PANEL_REFRESH;
    public static final String PANEL_SHUFFLE = ComponentIds.PANEL_SHUFFLE;
    private static final String CMD_VOLUME = CommandNames.CMD_VOLUME;
    private static final String CMD_PLAYLIST = CommandNames.CMD_PLAYLIST;
    private static final String CMD_LEAVE = CommandNames.CMD_LEAVE;
    private static final String CMD_REPEAT = CommandNames.CMD_REPEAT;
    private static final String OPTION_CHANNEL = CommandOptions.CHANNEL;
    private static final String VALUE_MEMBER_JOIN = "member-join";
    private static final String VALUE_MEMBER_LEAVE = "member-leave";

    private final MusicPlayerService musicService;
    private final ModerationService moderationService;
    private final HoneypotService honeypotService;
    private final AtomicReference<RuntimeConfigSnapshot> runtimeConfig = new AtomicReference<>();
    private final GuildSettingsService settingsService;
    private final AtomicReference<I18nService> i18n = new AtomicReference<>();

    private final MusicPanelRuntime musicPanelRuntime;

    public com.norule.musicbot.discord.bot.gateway.panel.MusicPanelRefreshCoordinator.RuntimeMetrics panelRuntimeMetrics() {
        return musicPanelRuntime.musicPanelRefreshService().runtimeMetrics();
    }
    private final CommandCooldownService commandCooldownService;
    private final TransientStateCleanupService transientStateCleanupService;
    private final PrefixCommandRouter prefixCommandRouter;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "NoRuleMusicScheduler");
        thread.setDaemon(true);
        return thread;
    });
    private final DiscordBackgroundRestQueue backgroundRest =
            new DiscordBackgroundRestQueue(scheduler);
    private final java.util.concurrent.ExecutorService interactionWorkers = new java.util.concurrent.ThreadPoolExecutor(
            4, 4, 0, TimeUnit.MILLISECONDS, new java.util.concurrent.ArrayBlockingQueue<>(64),
            Thread.ofPlatform().daemon().name("NoRuleInteraction-", 1).factory());

    private final AtomicReference<JDA> jda = new AtomicReference<>();
    private final CommandRegistrar commandRegistrar;
    private final DiscordCommandCatalog discordCommandCatalog;
    private final CommandHandlerRegistry commandHandlers;
    private final MusicPlaybackText musicPlaybackText;
    private final InteractionRouter interactionRouter;
    private final WordChainOps wordChainOps;
    private final TicketOps ticketOps;
    private volatile SelfRoleOps selfRoleOps;
    private final MessageStatsEventService statsEventService;
    private final ShortUrlService shortUrlService;
    private final GuildDomainConfigAdapter ticketConfigAdapter;
    private final PlaybackFailureNotifier playbackFailureNotifier;
    private final HelpViewRenderer helpViewRenderer;
    private final AtomicBoolean botReadyForSlashCommands = new AtomicBoolean(false);
    private static final long PANEL_PERIODIC_REFRESH_MS = 8_000L;

    @SuppressWarnings("java:S107")
    public MusicCommandService(MusicPlayerService musicService,
                               RuntimeConfigSnapshot runtimeConfig,
                               GuildSettingsService settingsService,
                               ModerationService moderationService,
                               HoneypotService honeypotService,
                               ShortUrlService shortUrlService,
                               com.norule.musicbot.TicketService ticketService,
                               MessageStatsEventService statsEventService,
                               WordChainOps wordChainOps,
                               MusicCommandChannelProvisioningService provisioningState) {
        this.musicService = musicService;
        this.moderationService = moderationService;
        this.honeypotService = honeypotService;
        if (shortUrlService == null) {
            throw new IllegalArgumentException("shortUrlService cannot be null");
        }
        this.shortUrlService = shortUrlService;
        this.runtimeConfig.set(runtimeConfig);
        this.settingsService = settingsService;
        this.i18n.set(I18nService.load(runtimeConfig.getLanguageDir(), runtimeConfig.getDefaultLanguage()));
        this.musicService.setAutoplayEnabledChecker(guildId -> settingsService.getMusic(guildId).isAutoplayEnabled());
        this.discordCommandCatalog = new DiscordCommandCatalog();
        this.commandRegistrar = new CommandRegistrar(this);
        this.musicPanelRuntime = new MusicPanelRuntime(this, this.scheduler, PANEL_PERIODIC_REFRESH_MS, provisioningState);
        this.musicPlaybackText = new MusicPlaybackText(this::i18nService);
        this.playbackFailureNotifier = new PlaybackFailureNotifier(
                this, musicPanelRuntime.panelStateStore(), this.musicPlaybackText);
        this.musicService.setPlaybackFailureListener(playbackFailureNotifier::reportPlaybackFailure);
        this.helpViewRenderer = new HelpViewRenderer(this);
        // Assign wordChainOps before initializing CommandHandlerRegistry to ensure it is available during handler creation
        this.wordChainOps = wordChainOps;
        MinecraftStatusOps minecraftStatusOps = new MinecraftStatusOps(
                new com.norule.musicbot.service.minecraft.MinecraftStatusService(
                        new McSrvStatGateway(),
                        () -> new MinecraftStatusConfig(this.runtimeConfig.get().getMinecraftStatus())
                )
        );
        this.commandHandlers = new CommandHandlerRegistry(this, musicPanelRuntime.musicPanelController(), musicPanelRuntime.musicPanelRefreshService(), this.musicPlaybackText, minecraftStatusOps);
        this.statsEventService = statsEventService;
        this.ticketConfigAdapter = new GuildDomainConfigAdapter(settingsService, runtimeConfig.getDefaultMusic());
        this.ticketOps = new TicketOps(new com.norule.musicbot.discord.bot.ops.ticket.TicketService(ticketConfigAdapter, ticketService, i18nService()));
        this.interactionRouter = new InteractionRouter(this, wordChainOps);
        this.commandCooldownService = new CommandCooldownService(() -> this.runtimeConfig.get());
        this.transientStateCleanupService = new TransientStateCleanupService(this, this.commandCooldownService);
        this.prefixCommandRouter = new PrefixCommandRouter(this, this.commandCooldownService);
        // Scan independently of the progress interval so a just-missed deadline costs at most one second.
        this.scheduler.scheduleAtFixedRate(this::refreshAllPanelsSafely, 5, 1, TimeUnit.SECONDS);
        this.scheduler.scheduleAtFixedRate(this.transientStateCleanupService::runSafely, 1, 1, TimeUnit.MINUTES);
    }

    public void reloadRuntimeConfig(RuntimeConfigSnapshot newConfig) {
        if (newConfig == null) {
            return;
        }
        this.runtimeConfig.set(newConfig);
        this.i18n.set(I18nService.load(newConfig.getLanguageDir(), newConfig.getDefaultLanguage()));
        this.ticketConfigAdapter.replaceGlobalMusic(newConfig.getDefaultMusic());
        commandRegistrar.syncCommands();
    }

    public void clearGuildCommandsThrottled() {
        commandRegistrar.clearGuildCommandsThrottled();
    }

    public MusicPlayerService musicService() {
        return musicService;
    }
    public ModerationService moderationService() {
        return moderationService;
    }
    public HoneypotService honeypotService() {
        return honeypotService;
    }
    public GuildSettingsService settingsService() {
        return settingsService;
    }
    public I18nService i18nService() {
        return i18n.get();
    }
    public RuntimeConfigSnapshot runtimeConfigSnapshot() {
        return runtimeConfig.get();
    }
    public JDA currentJda() {
        return jda.get();
    }
    public Map<Long, MusicPanelStateStore.PanelRef> panelRefs() {
        return musicPanelRuntime.panelRefs();
    }
    public DeleteMessagesCommandHandler deleteMessagesCommandHandler() {
        return commandHandlers.deleteMessagesCommandHandler();
    }
    public PrivateRoomSettingsCommandHandler privateRoomSettingsCommandHandler() {
        return commandHandlers.privateRoomSettingsCommandHandler();
    }
    public AntiDuplicateCommandHandler antiDuplicateCommandHandler() {
        return commandHandlers.antiDuplicateCommandHandler();
    }
    public NumberChainCommandHandler numberChainCommandHandler() {
        return commandHandlers.numberChainCommandHandler();
    }
    public WordChainCommandHandler wordChainCommandHandler() {
        return commandHandlers.wordChainCommandHandler();
    }
    public ReportCommandHandler reportCommandHandler() {
        return commandHandlers.reportCommandHandler();
    }
    public QuestNotificationCommandHandler questNotificationCommandHandler() {
        return commandHandlers.questNotificationCommandHandler();
    }
    public WarningCommandHandler warningCommandHandler() {
        return commandHandlers.warningCommandHandler();
    }
    public SettingsCommandHandler settingsCommandHandler() {
        return commandHandlers.settingsCommandHandler();
    }
    public HelpCommandHandler helpCommandHandler() {
        return commandHandlers.helpCommandHandler();
    }
    public PingCommandHandler pingCommandHandler() {
        return commandHandlers.pingCommandHandler();
    }
    public WelcomeCommandHandler welcomeCommandHandler() {
        return commandHandlers.welcomeCommandHandler();
    }
    public HistoryCommandHandler historyCommandHandler() {
        return commandHandlers.historyCommandHandler();
    }
    public PlaylistCommandHandler playlistCommandHandler() {
        return commandHandlers.playlistCommandHandler();
    }
    public MusicPlaybackCommandHandler playbackCommandHandler() {
        return commandHandlers.playbackCommandHandler();
    }
    public ScheduledExecutorService scheduler() {
        return scheduler;
    }

    public java.util.concurrent.Executor interactionWorkers() {
        return interactionWorkers;
    }

    public DiscordBackgroundRestQueue backgroundRest() {
        return backgroundRest;
    }
    public MusicPanelController musicPanelController() {
        return musicPanelRuntime.musicPanelController();
    }

    public DevMusicInfoCommandHandler devMusicInfoCommandHandler() {
        return commandHandlers.devMusicInfoCommandHandler();
    }
    public DevMusicPanelCommandHandler devMusicPanelCommandHandler() {
        return commandHandlers.devMusicPanelCommandHandler();
    }
    public HoneypotCommandHandler honeypotCommandHandler() {
        return commandHandlers.honeypotCommandHandler();
    }

    public InfoCommandHandler infoCommandHandler() {
        return commandHandlers.infoCommandHandler();
    }
    public UrlCommandHandler urlCommandHandler() {
        return commandHandlers.urlCommandHandler();
    }
    public MinecraftStatusCommandHandler minecraftStatusCommandHandler() {
        return commandHandlers.minecraftStatusCommandHandler();
    }
    public MusicStatsCommandHandler musicStatsCommandHandler() {
        return commandHandlers.musicStatsCommandHandler();
    }
    public ShortUrlService shortUrlService() {
        return shortUrlService;
    }

    public SelfRoleOps selfRoleOps() { return selfRoleOps; }

    public void initializeSelfRoles(SelfRoleOps ops) { this.selfRoleOps = ops; }

    public SelfRoleCommandHandler selfRoleCommandHandler() { return commandHandlers.selfRoleCommandHandler(); }

    public LevelCommandHandler levelCommandHandler() { return commandHandlers.levelCommandHandler(); }

    public TicketOps ticketOps() {
        return ticketOps;
    }
    public WordChainOps wordChainOps() {
        return wordChainOps;
    }
    public MessageStatsEventService statsEventService() {
        return statsEventService;
    }
    public boolean isBotReadyForSlashCommands() {
        return botReadyForSlashCommands.get();
    }

    @Override
    public void onReady(ReadyEvent event) {
        this.jda.set(event.getJDA());
        this.botReadyForSlashCommands.set(true);
        musicPanelRuntime.musicPanelRefreshService().restorePanels();
        commandRegistrar.registerOnReady(event.getJDA());
        ticketOps.onReady(event);
    }

    @Override
    public void onGuildJoin(GuildJoinEvent event) {
        // Global command registration is handled in onReady/syncCommands.
        musicPanelRuntime.musicPanelController().initializeGuild(event.getGuild());
    }

    @Override
    public void onGuildLeave(net.dv8tion.jda.api.events.guild.GuildLeaveEvent event) {
        long guildId = event.getGuild().getIdLong();
        musicPanelRuntime.musicPanelController().guildLeft(guildId);
        musicPanelRuntime.musicPanelRefreshService().clearPanel(guildId);
        musicService.releaseGuild(guildId);
    }

    @Override
    public void onMessageDelete(net.dv8tion.jda.api.events.message.MessageDeleteEvent event) {

        prefixCommandRouter.messageDeleted(event.getMessageIdLong());
        if (event.isFromGuild()) {
            musicPanelRuntime.musicPanelRefreshService().clearPanel(
                    event.getGuild().getIdLong(), event.getChannel().getIdLong(), event.getMessageIdLong());
        }
    }

    @Override
    public void onMessageBulkDelete(net.dv8tion.jda.api.events.message.MessageBulkDeleteEvent event) {
        for (String id : event.getMessageIds()) {
            long messageId = Long.parseLong(id);
            prefixCommandRouter.messageDeleted(messageId);
            musicPanelRuntime.musicPanelRefreshService().clearPanel(
                    event.getGuild().getIdLong(), event.getChannel().getIdLong(), messageId);
        }
    }

    public void musicPanelChannelDeleted(long guildId, long channelId) {
        musicPanelRuntime.musicPanelRefreshService().channelDeleted(guildId, channelId);
    }

    public void initializePanelPersistence(MusicPanelBindingService bindings) {
        musicPanelRuntime.panelStateStore().initializePersistence(bindings);
    }

    public void shutdown() {
        interactionWorkers.shutdownNow();
        ticketOps.close();
        if (selfRoleOps != null) selfRoleOps.close();
        musicService.shutdownLoads();
        prefixCommandRouter.close();
        musicService.setDiagnosticsListener(ignored -> {});
        commandHandlers.devMusicInfoCommandHandler().close();
        commandHandlers.playlistCommandHandler().close();
        commandHandlers.levelCommandHandler().close();
        musicPanelRuntime.close();
        backgroundRest.close();
        scheduler.shutdownNow();
    }

    @Override
    public void onMessageReceived(MessageReceivedEvent event) {
        ticketOps.onMessage(event);
        prefixCommandRouter.route(event);
    }

    @Override
    public void onSlashCommandInteraction(SlashCommandInteractionEvent event) {
        dispatchSlashFromGateway(event);
    }

    @Override
    public void onCommandAutoCompleteInteraction(CommandAutoCompleteInteractionEvent event) {
        dispatchAutoCompleteFromGateway(event);
    }

    @Override
    public void onStringSelectInteraction(StringSelectInteractionEvent event) {
        dispatchStringSelectFromGateway(event);
    }

    @Override
    public void onModalInteraction(ModalInteractionEvent event) {
        dispatchModalFromGateway(event);
    }

    @Override
    public void onButtonInteraction(ButtonInteractionEvent event) {
        dispatchButtonFromGateway(event);
    }

    @Override
    public void onEntitySelectInteraction(EntitySelectInteractionEvent event) {
        dispatchEntitySelectFromGateway(event);
    }

    public void dispatchSlashFromGateway(SlashCommandInteractionEvent event) {
        interactionRouter.onSlashCommandInteraction(event);
    }

    public void dispatchAutoCompleteFromGateway(CommandAutoCompleteInteractionEvent event) {
        interactionRouter.onCommandAutoCompleteInteraction(event);
    }

    public void dispatchStringSelectFromGateway(StringSelectInteractionEvent event) {
        interactionRouter.onStringSelectInteraction(event);
    }

    public void dispatchModalFromGateway(ModalInteractionEvent event) {
        interactionRouter.onModalInteraction(event);
    }

    public void dispatchButtonFromGateway(ButtonInteractionEvent event) {
        interactionRouter.onButtonInteraction(event);
    }

    public void dispatchEntitySelectFromGateway(EntitySelectInteractionEvent event) {
        interactionRouter.onEntitySelectInteraction(event);
    }
    public void setRepeat(Guild guild, String input) {
        musicService.setRepeatMode(guild, normalizeRepeat(input));
    }

    private String normalizeRepeat(String input) {
        if (input == null) {
            return "OFF";
        }
        String t = input.trim().toUpperCase();
        if ("SINGLE".equals(t) || "ONE".equals(t)) {
            return "SINGLE";
        }
        if ("ALL".equals(t) || "QUEUE".equals(t)) {
            return "ALL";
        }
        return "OFF";
    }

    private boolean isAutoplayEnabled(long guildId) {
        return settingsService.getMusic(guildId).isAutoplayEnabled();
    }
    public boolean isAutoplayEnabledForSettings(long guildId) {
        return isAutoplayEnabled(guildId);
    }

    public void toggleAutoplay(long guildId) {
        settingsService.updateSettings(guildId, s -> s.withMusic(s.getMusic().withAutoplayEnabled(!s.getMusic().isAutoplayEnabled())));
        musicService.clearAutoplayNotice(guildId);
    }

    public EmbedBuilder helpEmbed(Guild guild, String lang, String category) {
        return helpViewRenderer.helpEmbed(guild, lang, category);
    }

    public StringSelectMenu helpMenu(String lang) {
        return helpViewRenderer.helpMenu(lang);
    }

    public List<Button> helpButtonsPrimary(String lang, String selectedCategory) {
        return helpViewRenderer.helpButtonsPrimary(lang, selectedCategory);
    }

    public List<Button> helpButtonsSecondary(String lang, String selectedCategory) {
        return helpViewRenderer.helpButtonsSecondary(lang, selectedCategory);
    }

    public void createPanelMessageWithFeedback(Guild guild, TextChannel channel, String lang, Runnable onSuccess, java.util.function.Consumer<String> onError) {
        musicPanelRuntime.musicPanelRefreshService().createPanelMessageWithFeedback(guild, channel, lang, onSuccess, onError);
    }

    public void requestPanelRefresh(long guildId, RefreshReason reason) {
        musicPanelRuntime.musicPanelRefreshService().requestRefresh(guildId, reason);
    }

    public void refreshPanel(long guildId) {
        musicPanelRuntime.musicPanelRefreshService().refreshPanel(guildId);
    }

    boolean isPanelButton(String componentId) {
        return PANEL_PLAY_PAUSE.equals(componentId)
                || PANEL_SKIP.equals(componentId)
                || PANEL_STOP.equals(componentId)
                || PANEL_LEAVE.equals(componentId)
                || PANEL_REPEAT_TOGGLE.equals(componentId)
                || PANEL_AUTOPLAY_TOGGLE.equals(componentId)
                || PANEL_VOLUME_DOWN.equals(componentId)
                || PANEL_VOLUME_UP.equals(componentId)
                || PANEL_REFRESH.equals(componentId)
                || PANEL_SHUFFLE.equals(componentId);
    }

    public int adjustPanelVolume(Guild guild, int delta) {
        int current = musicService.getVolume(guild);
        int target = Math.max(1, Math.min(100, current + delta));
        return musicService.setVolume(guild, target);
    }

    public List<CommandData> buildCommands() {
        return discordCommandCatalog.buildCommands();
    }
    public String lang(long guildId) {
        return settingsService.getLanguage(guildId);
    }

    public boolean isMusicCommandChannelAllowed(Guild guild, long channelId) {
        return musicPanelRuntime.musicPanelController().isCommandChannelAllowed(guild, channelId);
    }
    public boolean has(Member member, Permission permission) {
        return member != null && member.hasPermission(permission);
    }
    public void logCommandUsage(Guild guild, Member member, String commandText, long channelId) {
        var logs = settingsService.getMessageLogs(guild.getIdLong());
        if (!logs.isEnabled() || !logs.isCommandUsageLogEnabled() || member == null) {
            return;
        }
        Long targetChannelId = logs.getCommandUsageChannelId() != null ? logs.getCommandUsageChannelId() : logs.getChannelId();
        if (targetChannelId == null) {
            return;
        }
        TextChannel target = guild.getTextChannelById(targetChannelId);
        if (target == null) {
            return;
        }
        EmbedBuilder eb = new EmbedBuilder()
                .setColor(new Color(52, 152, 219))
                .setTitle(i18nService().t(lang(guild.getIdLong()), "logs.command_title"))
                .setDescription("`" + safe(commandText, 256) + "`")
                .addField(i18nService().t(lang(guild.getIdLong()), "logs.command_user"), member.getAsMention() + " (`" + member.getUser().getAsTag() + "`)", false)
                .addField(i18nService().t(lang(guild.getIdLong()), "logs.command_channel"), "<#" + channelId + ">", true)
                .setTimestamp(Instant.now());
        target.sendMessageEmbeds(eb.build()).queue(success -> {
        }, error -> {
        });
    }

    public boolean canControlPanel(Guild guild, Member member) {
        if (member == null || member.getVoiceState() == null) {
            return false;
        }
        AudioChannel userChannel = member.getVoiceState().getChannel();
        AudioChannel botChannel = guild.getAudioManager().getConnectedChannel();
        return userChannel != null && botChannel != null && userChannel.getIdLong() == botChannel.getIdLong();
    }

    private String formatMissingPermissions(Member member, GuildChannel channel, Permission... permissions) {
        EnumSet<Permission> missing = EnumSet.noneOf(Permission.class);
        for (Permission permission : permissions) {
            if (!member.hasPermission(channel, permission)) {
                missing.add(permission);
            }
        }
        if (missing.isEmpty()) {
            return "-";
        }
        List<String> names = new ArrayList<>();
        for (Permission permission : missing) {
            names.add(permission.getName());
        }
        return String.join(", ", names);
    }

    public String formatMissingPermissionsForPanel(Member member, GuildChannel channel, Permission... permissions) {
        return formatMissingPermissions(member, channel, permissions);
    }

    private void refreshAllPanelsSafely() {
        musicPanelRuntime.musicPanelRefreshService().refreshAllPanelsSafely();
    }

    public long acquireCooldown(long userId) {
        return commandCooldownService.acquireCooldown(userId);
    }

    public long acquirePanelButtonCooldown(long userId) {
        return commandCooldownService.acquirePanelButtonCooldown(userId);
    }

    public long toCooldownSeconds(long remainingMillis) {
        return commandCooldownService.toCooldownSeconds(remainingMillis);
    }

    String safe(String s, int max) {
        if (s == null || s.isBlank()) {
            return "-";
        }
        return s.length() <= max ? s : s.substring(0, max - 1);
    }

    public String limitText(String value, int max) {
        return safe(value, max);
    }

    public String repeatLabel(String lang, String repeatMode) {
        return musicPlaybackText.mapRepeatLabel(lang, repeatMode);
    }

    public String mapMusicLoadError(String lang, String error) {
        return musicPlaybackText.mapMusicLoadError(lang, error);
    }

    public String musicUx(String lang, String key) {
        return musicUx(lang, key, Map.of());
    }
    public String musicText(String lang, String key) {
        return musicText(lang, key, Map.of());
    }
    public String musicText(String lang, String key, Map<String, String> placeholders) {
        String fullKey = "music." + key;
        String value = i18nService().t(lang, fullKey, placeholders);
        return isMissingTranslation(value, fullKey) ? musicUx(lang, key, placeholders) : value;
    }

    private boolean isMissingTranslation(String value, String key) {
        return value == null || value.isBlank() || value.equals(key);
    }
    public String musicUx(String lang, String key, Map<String, String> placeholders) {
        boolean zhCn = lang != null && lang.startsWith("zh-CN");
        boolean zh = lang != null && lang.startsWith("zh");
        String value = switch (key) {
            case "volume_usage" -> zhCn ? "\u8BF7\u4F7F\u7528 `!volume <1-100>`\u3002" : (zh ? "\u8ACB\u4F7F\u7528 `!volume <1-100>`\u3002" : "Use `!volume <1-100>`.");
            case "volume_set" -> zhCn ? "\u97F3\u91CF\u5DF2\u8BBE\u7F6E\u4E3A `{value}%`\u3002" : (zh ? "\u97F3\u91CF\u5DF2\u8A2D\u5B9A\u70BA `{value}%`\u3002" : "Volume set to `{value}%`.");
            case "playlist_usage" -> zhCn ? "\u8BF7\u4F7F\u7528 `!playlist <save|load|add|delete|list|view|export> [name]`\u3001`!playlist list <mine|all>` \u6216 `!playlist import <code> [name]`\u3002" : (zh ? "\u8ACB\u4F7F\u7528 `!playlist <save|load|add|delete|list|view|export> [name]`\u3001`!playlist list <mine|all>` \u6216 `!playlist import <code> [name]`\u3002" : "Use `!playlist <save|load|add|delete|list|view|export> [name]`, `!playlist list <mine|all>`, or `!playlist import <code> [name]`.");
            case "playlist_name_required" -> zhCn ? "\u8BF7\u63D0\u4F9B\u6B4C\u5355\u540D\u79F0\u3002" : (zh ? "\u8ACB\u63D0\u4F9B\u6B4C\u55AE\u540D\u7A31\u3002" : "Please provide a playlist name.");
            case "playlist_save_empty" -> zhCn ? "\u76EE\u524D\u6CA1\u6709\u53EF\u4FDD\u5B58\u7684\u6B4C\u66F2\u6216\u961F\u5217\u3002" : (zh ? "\u76EE\u524D\u6C92\u6709\u53EF\u5132\u5B58\u7684\u6B4C\u66F2\u6216\u4F47\u5217\u3002" : "There is no current track or queue to save.");
            case "playlist_save_success" -> zhCn ? "\u6B4C\u5355 `{name}` \u5DF2\u4FDD\u5B58\uFF0C\u5171 `{count}` \u9996\u6B4C\u66F2\u3002" : (zh ? "\u6B4C\u55AE `{name}` \u5DF2\u5132\u5B58\uFF0C\u5171 `{count}` \u9996\u6B4C\u66F2\u3002" : "Playlist `{name}` saved with `{count}` tracks.");
            case "playlist_save_duplicate" -> zhCn ? "\u6B4C\u5355 `{name}` \u5DF2\u5305\u542B\u76EE\u524D\u8981\u65B0\u589E\u7684\u6B4C\u66F2\uFF0C\u672A\u91CD\u590D\u65B0\u589E\u3002" : (zh ? "\u6B4C\u55AE `{name}` \u5DF2\u5305\u542B\u76EE\u524D\u8981\u65B0\u589E\u7684\u6B4C\u66F2\uFF0C\u672A\u91CD\u8907\u65B0\u589E\u3002" : "Playlist `{name}` already contains the current tracks. Nothing was added.");
            case "playlist_load_missing" -> zhCn ? "\u627E\u4E0D\u5230\u6B4C\u5355 `{name}`\u3002" : (zh ? "\u627E\u4E0D\u5230\u6B4C\u55AE `{name}`\u3002" : "Playlist `{name}` was not found.");
            case "playlist_load_success" -> zhCn ? "\u6B4C\u5355 `{name}` \u5DF2\u52A0\u5165\u961F\u5217\uFF0C\u5171 `{count}` \u9996\u6B4C\u66F2\u3002" : (zh ? "\u6B4C\u55AE `{name}` \u5DF2\u52A0\u5165\u4F47\u5217\uFF0C\u5171 `{count}` \u9996\u6B4C\u66F2\u3002" : "Playlist `{name}` queued with `{count}` tracks.");
            case "playlist_add_no_track" -> zhCn ? "\u7121\u6CD5\u5F9E\u63D0\u4F9B\u7684 URL \u89E3\u6790\u53EF\u65B0\u589E\u7684\u6B4C\u66F2\u3002" : (zh ? "\u7121\u6CD5\u5F9E\u63D0\u4F9B\u7684 URL \u89E3\u6790\u53EF\u65B0\u589E\u7684\u6B4C\u66F2\u3002" : "No addable track could be resolved from the provided URL.");
            case "playlist_add_success" -> zhCn ? "\u5DF2\u5C07 `{title}` \u65B0\u589E\u5230\u6B4C\u5355 `{name}`\uFF0C\u76EE\u524D\u5171 `{count}` \u9996\u6B4C\u66F2\u3002" : (zh ? "\u5DF2\u5C07 `{title}` \u65B0\u589E\u5230\u6B4C\u55AE `{name}`\uFF0C\u76EE\u524D\u5171 `{count}` \u9996\u6B4C\u66F2\u3002" : "Added `{title}` to playlist `{name}`. It now has `{count}` tracks.");
            case "playlist_add_batch_success" -> zhCn ? "\u6B4C\u5355 {name}: \u524D 100 \u9996\u65B0\u589E {added}\uFF0C\u8DF3\u8FC7 {skipped}\uFF0C\u5171 {count} \u9996\u3002" : (zh ? "\u6B4C\u55AE {name}: \u524D 100 \u9996\u65B0\u589E {added}\uFF0C\u7565\u904E {skipped}\uFF0C\u5171 {count} \u9996\u3002" : "Playlist {name}: added {added} from the first 100; skipped {skipped}; total {count}.");
            case "playlist_add_duplicate" -> zhCn ? "\u6B4C\u5355 `{name}` \u5DF2\u6709 `{title}`\uFF0C\u672A\u91CD\u590D\u65B0\u589E\u3002" : (zh ? "\u6B4C\u55AE `{name}` \u5DF2\u6709 `{title}`\uFF0C\u672A\u91CD\u8907\u65B0\u589E\u3002" : "Playlist `{name}` already contains `{title}`. Nothing was added.");
            case "playlist_add_not_owner" -> zhCn ? "\u6B4C\u5355 `{name}` \u7531 `{owner}` \u5EFA\u7ACB\uff0c\u53EA\u6709\u5EFA\u7ACB\u8005\u53EF\u4EE5\u65B0\u589E\u6B4C\u66F2\u3002" : (zh ? "\u6B4C\u55AE `{name}` \u7531 `{owner}` \u5EFA\u7ACB\uff0c\u53EA\u6709\u5EFA\u7ACB\u8005\u53EF\u4EE5\u65B0\u589E\u6B4C\u66F2\u3002" : "Playlist `{name}` was created by `{owner}`. Only the creator can add tracks.");
            case "playlist_add_limit" -> zhCn ? "\u6B4C\u5355 `{name}` \u5DF2\u9054\u4E0A\u9650 `{count}` \u9996\u6B4C\u66F2\uff0c\u7121\u6CD5\u7E7C\u7E8C\u65B0\u589E\u3002" : (zh ? "\u6B4C\u55AE `{name}` \u5DF2\u9054\u4E0A\u9650 `{count}` \u9996\u6B4C\u66F2\uff0c\u7121\u6CD5\u7E7C\u7E8C\u65B0\u589E\u3002" : "Playlist `{name}` already reached the limit of `{count}` tracks.");
            case "playlist_add_failed" -> zhCn ? "\u89E3\u6790 URL \u5931\u8D25\uFF1A{reason}" : (zh ? "\u89E3\u6790 URL \u5931\u6557\uFF1A{reason}" : "Failed to resolve URL: {reason}");
            case "playlist_delete_missing" -> zhCn ? "\u627E\u4E0D\u5230\u6B4C\u5355 `{name}`\u3002" : (zh ? "\u627E\u4E0D\u5230\u6B4C\u55AE `{name}`\u3002" : "Playlist `{name}` was not found.");
            case "playlist_delete_success" -> zhCn ? "\u6B4C\u5355 `{name}` \u5DF2\u5220\u9664\u3002" : (zh ? "\u6B4C\u55AE `{name}` \u5DF2\u522A\u9664\u3002" : "Playlist `{name}` deleted.");
            case "playlist_export_missing" -> zhCn ? "\u627E\u4E0D\u5230\u53EF\u532F\u51FA\u7684\u6B4C\u5355 `{name}`\u3002" : (zh ? "\u627E\u4E0D\u5230\u53EF\u532F\u51FA\u7684\u6B4C\u55AE `{name}`\u3002" : "Playlist `{name}` was not found for export.");
            case "playlist_export_success" -> zhCn ? "\u6B4C\u5355 `{name}` \u5DF2\u751F\u6210 6 \u4F4D\u6570\u532F\u51FA\u4EE3\u7801 `{code}`\uFF0C\u5171 `{count}` \u9996\u6B4C\u66F2\u3002\u4EE3\u7801 `{minutes}` \u5206\u949F\u5185\u6709\u6548\u3002" : (zh ? "\u6B4C\u55AE `{name}` \u5DF2\u7522\u751F 6 \u4F4D\u6578\u532F\u51FA\u4EE3\u78BC `{code}`\uFF0C\u5171 `{count}` \u9996\u6B4C\u66F2\u3002\u4EE3\u78BC `{minutes}` \u5206\u9418\u5167\u6709\u6548\u3002" : "Playlist `{name}` generated 6-digit export code `{code}` with `{count}` tracks. The code is valid for `{minutes}` minutes.");
            case "playlist_code_required" -> zhCn ? "\u8BF7\u63D0\u4F9B 6 \u4F4D\u6570\u532F\u5165\u4EE3\u7801\u3002" : (zh ? "\u8ACB\u63D0\u4F9B 6 \u4F4D\u6578\u532F\u5165\u4EE3\u78BC\u3002" : "Please provide a 6-digit import code.");
            case "playlist_import_invalid_code" -> zhCn ? "\u532F\u5165\u4EE3\u7801 `{code}` \u65E0\u6548\u3001\u5DF2\u8FC7\u671F\u6216\u4E0D\u5B58\u5728\u3002" : (zh ? "\u532F\u5165\u4EE3\u78BC `{code}` \u7121\u6548\u3001\u5DF2\u904E\u671F\u6216\u4E0D\u5B58\u5728\u3002" : "Import code `{code}` is invalid, expired, or unavailable.");
            case "playlist_import_success" -> zhCn ? "\u5DF2\u4ECE\u4EE3\u7801 `{code}` \u532F\u5165\u6B4C\u5355 `{name}`\uFF0C\u5171 `{count}` \u9996\u6B4C\u66F2\u3002" : (zh ? "\u5DF2\u5F9E\u4EE3\u78BC `{code}` \u532F\u5165\u6B4C\u55AE `{name}`\uFF0C\u5171 `{count}` \u9996\u6B4C\u66F2\u3002" : "Imported playlist `{name}` from code `{code}` with `{count}` tracks.");
            case "playlist_name_conflict" -> zhCn ? "\u6B4C\u5355 `{name}` \u5DF2\u5B58\u5728\uff0c\u7531 `{owner}` \u5EFA\u7ACB\u3002\u8BF7\u66F4\u6539\u540D\u79F0\u3002" : (zh ? "\u6B4C\u55AE `{name}` \u5DF2\u5B58\u5728\uff0c\u7531 `{owner}` \u5EFA\u7ACB\u3002\u8ACB\u66F4\u6539\u540D\u7A31\u3002" : "Playlist `{name}` already exists and was created by `{owner}`. Please choose a different name.");
            case "playlist_delete_not_owner" -> zhCn ? "\u6B4C\u5355 `{name}` \u7531 `{owner}` \u5EFA\u7ACB\uff0c\u53EA\u6709\u5EFA\u7ACB\u8005\u53EF\u4EE5\u5220\u9664\u6216\u8986\u76D6\u3002" : (zh ? "\u6B4C\u55AE `{name}` \u7531 `{owner}` \u5EFA\u7ACB\uff0c\u53EA\u6709\u5EFA\u7ACB\u8005\u53EF\u4EE5\u522A\u9664\u6216\u8986\u84CB\u3002" : "Playlist `{name}` was created by `{owner}`. Only the creator can delete or overwrite it.");
            case "playlist_title" -> zhCn ? "\u5DF2\u4FDD\u5B58\u6B4C\u5355" : (zh ? "\u5DF2\u5132\u5B58\u6B4C\u55AE" : "Saved Playlists");
            case "playlist_desc" -> zhCn ? "\u4FDD\u5B58\u76EE\u524D\u64AD\u653E\u6B4C\u66F2\u4E0E\u961F\u5217\uFF0C\u4E4B\u540E\u53EF\u968F\u65F6\u91CD\u65B0\u8F7D\u5165\u3002" : (zh ? "\u5132\u5B58\u76EE\u524D\u64AD\u653E\u6B4C\u66F2\u8207\u4F47\u5217\uFF0C\u4E4B\u5F8C\u53EF\u96A8\u6642\u91CD\u65B0\u8F09\u5165\u3002" : "Save the current track and queue, then load them again anytime.");
            case "playlist_field" -> zhCn ? "\u6B4C\u5355\u5217\u8868" : (zh ? "\u6B4C\u55AE\u5217\u8868" : "Playlists");
            case "playlist_list_desc" -> zhCn ? "\u8FD9\u4E2A\u670D\u52A1\u5668\u5DF2\u4FDD\u5B58\u7684\u6B4C\u5355\u3002" : (zh ? "\u9019\u500B\u4F3A\u670D\u5668\u5DF2\u5132\u5B58\u7684\u6B4C\u55AE\u3002" : "Saved playlists for this server.");
            case "playlist_list_empty" -> zhCn ? "\u76EE\u524D\u8FD8\u6CA1\u6709\u4FDD\u5B58\u4EFB\u4F55\u6B4C\u5355\u3002" : (zh ? "\u76EE\u524D\u9084\u6C92\u6709\u5132\u5B58\u4EFB\u4F55\u6B4C\u55AE\u3002" : "No playlists saved yet.");
            case "playlist_list_desc_all" -> zhCn ? "\u8FD9\u4E2A\u670D\u52A1\u5668\u7684\u6240\u6709\u6B4C\u5355\u3002" : (zh ? "\u9019\u500B\u4F3A\u670D\u5668\u7684\u5168\u90E8\u6B4C\u55AE\u3002" : "All playlists saved in this server.");
            case "playlist_list_desc_mine" -> zhCn ? "\u4F60\u5728\u8FD9\u4E2A\u670D\u52A1\u5668\u5EFA\u7ACB\u7684\u6B4C\u5355\u3002" : (zh ? "\u4F60\u5728\u9019\u500B\u4F3A\u670D\u5668\u5EFA\u7ACB\u7684\u6B4C\u55AE\u3002" : "Playlists you created in this server.");
            case "playlist_list_empty_all" -> zhCn ? "\u76EE\u524D\u8FD8\u6CA1\u6709\u4EFB\u4F55\u6B4C\u5355\u3002" : (zh ? "\u76EE\u524D\u9084\u6C92\u6709\u4EFB\u4F55\u6B4C\u55AE\u3002" : "There are no playlists in this server yet.");
            case "playlist_list_empty_mine" -> zhCn ? "\u4F60\u8FD8\u6CA1\u6709\u5728\u8FD9\u4E2A\u670D\u52A1\u5668\u5EFA\u7ACB\u4EFB\u4F55\u6B4C\u5355\u3002" : (zh ? "\u4F60\u9084\u6C92\u6709\u5728\u9019\u500B\u4F3A\u670D\u5668\u5EFA\u7ACB\u4EFB\u4F55\u6B4C\u55AE\u3002" : "You have not created any playlists in this server yet.");
            case "playlist_owner" -> zhCn ? "\u521B\u5EFA\u8005" : (zh ? "\u5EFA\u7ACB\u8005" : "Owner");
            case "playlist_updated" -> zhCn ? "\u5DF2\u66F4\u65B0" : (zh ? "\u5DF2\u66F4\u65B0" : "Updated");
            case "playlist_view_title" -> zhCn ? "\u6B4C\u5355\uff1A{name}" : (zh ? "\u6B4C\u55AE\uff1A{name}" : "Playlist: {name}");
            case "playlist_view_desc" -> zhCn ? "\u4EE5\u4E0B\u4E3A\u6B4C\u5355 `{name}` \u7684\u66F2\u76EE\u5185\u5BB9\u3002" : (zh ? "\u4EE5\u4E0B\u70BA\u6B4C\u55AE `{name}` \u7684\u66F2\u76EE\u5167\u5BB9\u3002" : "Tracks inside playlist `{name}`.");
            case "playlist_view_missing" -> zhCn ? "\u627E\u4E0D\u5230\u6B4C\u5355 `{name}`\u3002" : (zh ? "\u627E\u4E0D\u5230\u6B4C\u55AE `{name}`\u3002" : "Playlist `{name}` was not found.");
            case "playlist_view_empty" -> zhCn ? "\u8FD9\u4E2A\u6B4C\u5355\u76EE\u524D\u6CA1\u6709\u66F2\u76EE\u3002" : (zh ? "\u9019\u500B\u6B4C\u55AE\u76EE\u524D\u6C92\u6709\u66F2\u76EE\u3002" : "This playlist is currently empty.");
            case "playlist_view_expired" -> zhCn ? "\u6B4C\u5355\u67E5\u770B\u5206\u9875\u5DF2\u8FC7\u671F\uff0c\u8BF7\u91CD\u65B0\u6267\u884C\u6307\u4EE4\u3002" : (zh ? "\u6B4C\u55AE\u67E5\u770B\u5206\u9801\u5DF2\u904E\u671F\uff0C\u8ACB\u91CD\u65B0\u57F7\u884C\u6307\u4EE4\u3002" : "The playlist view pagination has expired. Please run the command again.");
            case "playlist_track_count" -> zhCn ? "\u66F2\u76EE\u6570" : (zh ? "\u66F2\u76EE\u6578" : "Tracks");
            case "playlist_track_list" -> zhCn ? "\u66F2\u76EE\u5185\u5BB9" : (zh ? "\u66F2\u76EE\u5167\u5BB9" : "Track List");
            case "playlist_view_more" -> zhCn ? "\u8FD8\u6709 `{count}` \u9996\u672A\u663E\u793A\u3002" : (zh ? "\u9084\u6709 `{count}` \u9996\u672A\u986F\u793A\u3002" : "`{count}` more not shown.");
            case "playlist_prev_page" -> zhCn ? "\u4E0A\u4E00\u9875" : (zh ? "\u4E0A\u4E00\u9801" : "Previous");
            case "playlist_next_page" -> zhCn ? "\u4E0B\u4E00\u9875" : (zh ? "\u4E0B\u4E00\u9801" : "Next");
            case "playlist_page_indicator" -> zhCn ? "\u7B2C `{current}` / `{total}` \u9875" : (zh ? "\u7B2C `{current}` / `{total}` \u9801" : "Page `{current}` / `{total}`");
            case "playlist_source" -> zhCn ? "\u6B4C\u5355" : (zh ? "\u6B4C\u55AE" : CMD_PLAYLIST);
            case "queue_added" -> zhCn ? "\u5DF2\u52A0\u5165\u961F\u5217\uFF1A`{title}`" : (zh ? "\u5DF2\u52A0\u5165\u4F47\u5217\uFF1A`{title}`" : "Queued: `{title}`");
            case "queue_added_position" -> zhCn ? "\u2705 **\u5DF2\u52A0\u5165\u961F\u5217**\n\n`{title}`\n\u961F\u5217\u4F4D\u7F6E\uFF1A`{position}`" : (zh ? "\u2705 **\u5DF2\u52A0\u5165\u4F47\u5217**\n\n`{title}`\n\u4F47\u5217\u4F4D\u7F6E\uFF1A`{position}`" : "\u2705 **Added to queue**\n\n`{title}`\nQueue position: `{position}`");
            case "play_started" -> zhCn ? "\u2705 **\u5F00\u59CB\u64AD\u653E**\n\n`{title}`" : (zh ? "\u2705 **\u958B\u59CB\u64AD\u653E**\n\n`{title}`" : "\u2705 **Now playing**\n\n`{title}`");
            case "search_placeholder" -> zhCn ? "\u9009\u62E9\u4E00\u9996\u6B4C\u66F2\uFF0830 \u79D2\uFF09" : (zh ? "\u9078\u64C7\u4E00\u9996\u6B4C\u66F2\uFF0830 \u79D2\uFF09" : "Select a track (30s)");
            case "search_expired_title" -> zhCn ? "\u641C\u7D22\u7ED3\u679C\u5DF2\u5931\u6548" : (zh ? "\u641C\u5C0B\u7D50\u679C\u5DF2\u5931\u6548" : "Search results expired");
            case "panel_autoplay" -> zhCn ? "\u81EA\u52A8\u63A8\u8350" : (zh ? "\u81EA\u52D5\u63A8\u85A6" : "Autoplay");
            case "panel_autoplay_notice" -> zhCn ? "\u81EA\u52A8\u63A8\u8350\u63D0\u793A" : (zh ? "\u81EA\u52D5\u63A8\u85A6\u63D0\u793A" : "Autoplay Notice");
            case "btn_autoplay_on" -> zhCn ? "\u81EA\u52A8\u63A8\u8350\uFF1A\u5F00\u542F" : (zh ? "\u81EA\u52D5\u63A8\u85A6\uFF1A\u958B\u555F" : "Autoplay: ON");
            case "btn_autoplay_off" -> zhCn ? "\u81EA\u52A8\u63A8\u8350\uFF1A\u5173\u95ED" : (zh ? "\u81EA\u52D5\u63A8\u85A6\uFF1A\u95DC\u9589" : "Autoplay: OFF");
            case "panel_title" -> zhCn ? "\u97F3\u4E50\u63A7\u5236\u9762\u677F" : (zh ? "\u97F3\u6A02\u63A7\u5236\u9762\u677F" : "Music Control Panel");
            case "panel_text_channel_only" -> zhCn ? "\u97F3\u4E50\u9762\u677F\u53EA\u80FD\u5EFA\u7ACB\u5728\u6587\u5B57\u9891\u9053\u3002" : (zh ? "\u97F3\u6A02\u9762\u677F\u53EA\u80FD\u5EFA\u7ACB\u5728\u6587\u5B57\u983B\u9053\u3002" : "The music panel requires a text channel.");
            case "panel_ready" -> zhCn ? "\u97F3\u4E50\u63A7\u5236\u9762\u677F\u5DF2\u5728 {channel} \u5EFA\u7ACB\u6216\u66F4\u65B0\u3002" : (zh ? "\u97F3\u6A02\u63A7\u5236\u9762\u677F\u5DF2\u5728 {channel} \u5EFA\u7ACB\u6216\u66F4\u65B0\u3002" : "The music panel is ready in {channel}.");
            case "panel_update_failed" -> zhCn ? "\u66F4\u65B0\u97F3\u4E50\u9762\u677F\u5931\u8D25\uFF1A{error}" : (zh ? "\u66F4\u65B0\u97F3\u6A02\u9762\u677F\u5931\u6557\uFF1A{error}" : "Failed to update the music panel: {error}");
            case "panel_playback_error" -> zhCn ? "\u64AD\u653E\u9519\u8BEF" : (zh ? "\u64AD\u653E\u932F\u8AA4" : "Playback Error");
            case "playback_failed" -> zhCn ? "\u65E0\u6CD5\u64AD\u653E `{title}`\uFF1A{error}" : (zh ? "\u7121\u6CD5\u64AD\u653E `{title}`\uFF1A{error}" : "Failed to play `{title}`: {error}");
            case "panel_current" -> zhCn ? "\u5F53\u524D\u64AD\u653E" : (zh ? "\u76EE\u524D\u64AD\u653E" : "Now Playing");
            case "panel_next" -> zhCn ? "\u63A5\u4E0B\u6765" : (zh ? "\u63A5\u4E0B\u4F86" : "Up Next");
            case "panel_queue_empty" -> zhCn ? "\u5F53\u524D\u6CA1\u6709\u5176\u4ED6\u6B4C\u66F2" : (zh ? "\u76EE\u524D\u6C92\u6709\u5176\u4ED6\u6B4C\u66F2" : "There are no other tracks.");
            case "panel_more_tracks" -> zhCn ? "\uFF0B\u53E6\u5916 {count} \u9996" : (zh ? "\uFF0B\u53E6\u5916 {count} \u9996" : "+ {count} more");
            case "panel_idle_prompt" -> zhCn ? "\u4F7F\u7528 `/play <\u6B4C\u66F2\u540D\u79F0\u6216\u7F51\u5740>` \u5F00\u59CB\u64AD\u653E\u3002" : (zh ? "\u4F7F\u7528 `/play <\u6B4C\u66F2\u540D\u7A31\u6216\u7DB2\u5740>` \u958B\u59CB\u64AD\u653E\u3002" : "Use `/play <name or URL>` to start playback.");
            case "panel_not_connected" -> zhCn ? "\u5C1A\u672A\u8FDE\u63A5\u8BED\u97F3\u9891\u9053" : (zh ? "\u5C1A\u672A\u9023\u63A5\u8A9E\u97F3\u983B\u9053" : "Not connected to a voice channel");
            case "panel_requested_by" -> zhCn ? "\u7531 {user} \u70B9\u64AD" : (zh ? "\u7531 {user} \u9EDE\u64AD" : "Requested by {user}");
            case "panel_autoplay_requester" -> zhCn ? "\u81EA\u52A8\u63A8\u8350" : (zh ? "\u81EA\u52D5\u63A8\u85A6" : "Autoplay recommendation");
            case "panel_queue_count" -> zhCn ? "\u961F\u5217 {count} \u9996" : (zh ? "\u4F47\u5217 {count} \u9996" : "{count} track(s) queued");
            case "panel_live" -> "LIVE";
            case "panel_channel" -> zhCn ? "\u9891\u9053" : (zh ? "\u983B\u9053" : OPTION_CHANNEL);
            case "panel_queue" -> zhCn ? "\u961F\u5217" : (zh ? "\u4F47\u5217" : "Queue");
            case "panel_repeat" -> zhCn ? "\u5FAA\u73AF" : (zh ? "\u5FAA\u74B0" : CMD_REPEAT);
            case "panel_state" -> zhCn ? "\u72B6\u6001" : (zh ? "\u72C0\u614B" : "State");
            case "panel_paused" -> zhCn ? "\u6682\u505C" : (zh ? "\u66AB\u505C" : "Paused");
            case "panel_playing" -> zhCn ? "\u64AD\u653E\u4E2D" : (zh ? "\u64AD\u653E\u4E2D" : "Playing");
            case "panel_idle" -> zhCn ? "\u95F2\u7F6E" : (zh ? "\u9592\u7F6E" : "Idle");
            case "panel_source" -> zhCn ? "\u6765\u6E90" : (zh ? "\u4F86\u6E90" : "Source");
            case "panel_requester" -> zhCn ? "\u70B9\u6B4C\u8005" : (zh ? "\u9EDE\u6B4C\u8005" : "Requested By");
            case "panel_progress" -> zhCn ? "\u64AD\u653E\u8FDB\u5EA6" : (zh ? "\u64AD\u653E\u9032\u5EA6" : "Progress");
            case "panel_none" -> zhCn ? "\uFF08\u65E0\uFF09" : (zh ? "\uFF08\u7121\uFF09" : "(none)");
            case "autoplay_on" -> zhCn ? "\u5F00\u542F" : (zh ? "\u958B\u555F" : "ON");
            case "autoplay_off" -> zhCn ? "\u5173\u95ED" : (zh ? "\u95DC\u9589" : "OFF");
            case "btn_play_pause" -> zhCn ? "\u64AD\u653E/\u6682\u505C" : (zh ? "\u64AD\u653E/\u66AB\u505C" : "Play/Pause");
            case "btn_play" -> zhCn ? "\u64AD\u653E" : (zh ? "\u64AD\u653E" : "Play");
            case "btn_pause" -> zhCn ? "\u6682\u505C" : (zh ? "\u66AB\u505C" : "Pause");
            case "btn_skip" -> zhCn ? "\u8DF3\u8FC7" : (zh ? "\u8DF3\u904E" : "Skip");
            case "btn_stop" -> zhCn ? "\u505C\u6B62" : (zh ? "\u505C\u6B62" : "Stop");
            case "btn_leave" -> zhCn ? "\u79BB\u5F00" : (zh ? "\u96E2\u958B" : CMD_LEAVE);
            case "btn_volume_down" -> zhCn ? "\u964D\u4F4E\u97F3\u91CF" : (zh ? "\u964D\u4F4E\u97F3\u91CF" : "Volume Down");
            case "btn_volume_up" -> zhCn ? "\u589E\u52A0\u97F3\u91CF" : (zh ? "\u589E\u52A0\u97F3\u91CF" : "Volume Up");
            case "btn_volume_down_10" -> "-10%";
            case "btn_volume_up_10" -> "+10%";
            case "btn_repeat_single" -> zhCn ? "\u5355\u66F2\u5FAA\u73AF" : (zh ? "\u55AE\u66F2\u5FAA\u74B0" : "Repeat One");
            case "btn_repeat_all" -> zhCn ? "\u961F\u5217\u5FAA\u73AF" : (zh ? "\u4F47\u5217\u5FAA\u74B0" : "Repeat Queue");
            case "btn_repeat_off" -> zhCn ? "\u5173\u95ED\u5FAA\u73AF" : (zh ? "\u95DC\u9589\u5FAA\u74B0" : "Disable Repeat");
            case "btn_refresh" -> zhCn ? "\u5237\u65B0" : (zh ? "\u5237\u65B0" : "Refresh");
            case "btn_shuffle" -> zhCn ? "\u968F\u673A\u6253\u4E71" : (zh ? "\u96A8\u6A5F\u6253\u4E82" : "Shuffle");
            case "panel_volume" -> zhCn ? "\u97F3\u91CF" : (zh ? "\u97F3\u91CF" : CMD_VOLUME);
            case "panel_author" -> zhCn ? "\u4E0A\u4F20\u8005" : (zh ? "\u4E0A\u50B3\u8005" : "Uploader");
            case "panel_duration" -> zhCn ? "\u65F6\u957F" : (zh ? "\u6642\u9577" : "Duration");
            case "history_title" -> zhCn ? "\u64AD\u653E\u5386\u53F2" : (zh ? "\u64AD\u653E\u6B77\u53F2" : "Playback History");
            case "history_desc" -> zhCn ? "\u8FD9\u4E2A\u670D\u52A1\u5668\u6700\u8FD1\u64AD\u653E\u8FC7\u7684\u6B4C\u66F2\u3002" : (zh ? "\u9019\u500B\u4F3A\u670D\u5668\u6700\u8FD1\u64AD\u653E\u904E\u7684\u6B4C\u66F2\u3002" : "Recently played tracks for this server.");
            case "history_field" -> zhCn ? "\u6700\u8FD1\u64AD\u653E" : (zh ? "\u6700\u8FD1\u64AD\u653E" : "Recently Played");
            case "history_empty" -> zhCn ? "\u76EE\u524D\u8FD8\u6CA1\u6709\u64AD\u653E\u5386\u53F2\u3002" : (zh ? "\u76EE\u524D\u9084\u6C92\u6709\u64AD\u653E\u6B77\u53F2\u3002" : "No playback history yet.");
            case "history_source" -> zhCn ? "\u6765\u6E90" : (zh ? "\u4F86\u6E90" : "Source");
            case "history_duration" -> zhCn ? "\u65F6\u957F" : (zh ? "\u6642\u9577" : "Duration");
            case "history_requester" -> zhCn ? "\u70B9\u6B4C\u8005" : (zh ? "\u9EDE\u6B4C\u8005" : "Requester");
            case "stats_title" -> zhCn ? "\u97F3\u4E50\u7EDF\u8BA1" : (zh ? "\u97F3\u6A02\u7D71\u8A08" : "Music Stats");
            case "stats_desc" -> zhCn ? "\u8FD9\u4E2A\u670D\u52A1\u5668\u7684\u97F3\u4E50\u6D3B\u52A8\u6982\u89C8\u3002" : (zh ? "\u9019\u500B\u4F3A\u670D\u5668\u7684\u97F3\u6A02\u6D3B\u52D5\u6982\u89BD\u3002" : "Music activity overview for this server.");
            case "stats_top_song" -> zhCn ? "\u6700\u591A\u64AD\u653E\u6B4C\u66F2" : (zh ? "\u6700\u591A\u64AD\u653E\u6B4C\u66F2" : "Most Played Song");
            case "stats_top_user" -> zhCn ? "\u6700\u5E38\u70B9\u6B4C\u6210\u5458" : (zh ? "\u6700\u5E38\u9EDE\u6B4C\u6210\u54E1" : "Most Active Requester");
            case "stats_today_time" -> zhCn ? "\u4ECA\u65E5\u64AD\u653E\u65F6\u6570" : (zh ? "\u4ECA\u65E5\u64AD\u653E\u6642\u6578" : "Today Playback Time");
            case "stats_history_count" -> zhCn ? "\u5386\u53F2\u7EAA\u5F55\u6570\u91CF" : (zh ? "\u6B77\u53F2\u7D00\u9304\u6578\u91CF" : "History Entries");
            case "stats_none" -> zhCn ? "\u6682\u65E0\u8D44\u6599" : (zh ? "\u66AB\u7121\u8CC7\u6599" : "No data");
            default -> key;
        };
        for (Map.Entry<String, String> entry : placeholders.entrySet()) {
            value = value.replace("{" + entry.getKey() + "}", entry.getValue() == null ? "" : entry.getValue());
        }
        return value;
    }

    public Integer parseHexColor(String raw) {
        if (raw == null) {
            return null;
        }
        String text = raw.trim();
        if (text.isEmpty()) {
            return null;
        }
        if (text.startsWith("#")) {
            text = text.substring(1);
        }
        if (text.startsWith("0x") || text.startsWith("0X")) {
            text = text.substring(2);
        }
        try {
            return Integer.parseInt(text, 16) & 0xFFFFFF;
        } catch (Exception ignored) {
            return null;
        }
    }

    public int resolveTemplateColor(long guildId, String templateType) {
        var notifications = settingsService.getNotifications(guildId);
        return switch (templateType) {
            case VALUE_MEMBER_JOIN -> notifications.getMemberJoinColor();
            case VALUE_MEMBER_LEAVE -> notifications.getMemberLeaveColor();
            default -> 0x3498DB;
        };
    }

    public String boolText(String lang, boolean value) {
        return value ? i18nService().t(lang, "settings.info_bool_on") : i18nService().t(lang, "settings.info_bool_off");
    }

    @FunctionalInterface
    public interface TextSink {
        void send(String text);
    }

}
