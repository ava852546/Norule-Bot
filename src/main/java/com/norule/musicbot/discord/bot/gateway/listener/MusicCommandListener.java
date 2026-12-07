package com.norule.musicbot.discord.bot.gateway.listener;

import com.norule.musicbot.storage.sqlite.MusicDiagnosticsSqliteRepository;
import com.norule.musicbot.service.music.MusicPanelBindingService;
import com.norule.musicbot.discord.bot.gateway.DiscordBackgroundRestQueue;
import com.norule.musicbot.discord.bot.app.MusicCommandService;
import com.norule.musicbot.HoneypotService;
import com.norule.musicbot.ModerationService;
import com.norule.musicbot.ShortUrlService;
import com.norule.musicbot.TicketService;
import com.norule.musicbot.config.domain.RuntimeConfigSnapshot;
import com.norule.musicbot.config.GuildSettingsService;
import com.norule.musicbot.discord.bot.gateway.panel.MusicPanelModeResolver;
import net.dv8tion.jda.api.entities.Guild;
import com.norule.musicbot.discord.bot.service.stats.MessageStatsEventService;
import com.norule.musicbot.discord.bot.gateway.InteractionGateway;
import com.norule.musicbot.discord.bot.gateway.DiscordRateLimitInterceptor;
import com.norule.musicbot.discord.bot.ops.meta.DevOps;
import com.norule.musicbot.discord.bot.ops.selfrole.SelfRoleOps;
import com.norule.musicbot.discord.bot.ops.wordchain.WordChainOps;
import com.norule.musicbot.discord.bot.service.meta.DevService;
import com.norule.musicbot.discord.gateway.InMemorySignals;
import com.norule.musicbot.discord.gateway.Signals;
import com.norule.musicbot.domain.music.MusicPlayerService;
import com.norule.musicbot.service.music.MusicCommandChannelProvisioningService;
import net.dv8tion.jda.api.events.guild.GuildLeaveEvent;
import net.dv8tion.jda.api.events.guild.GuildJoinEvent;
import net.dv8tion.jda.api.events.guild.member.GuildMemberRoleAddEvent;
import net.dv8tion.jda.api.events.guild.member.GuildMemberRoleRemoveEvent;
import net.dv8tion.jda.api.entities.Role;

import java.util.stream.Collectors;
import net.dv8tion.jda.api.events.interaction.ModalInteractionEvent;
import net.dv8tion.jda.api.events.interaction.command.CommandAutoCompleteInteractionEvent;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.EntitySelectInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.StringSelectInteractionEvent;
import net.dv8tion.jda.api.events.message.MessageReceivedEvent;
import net.dv8tion.jda.api.events.message.MessageDeleteEvent;
import net.dv8tion.jda.api.events.message.MessageBulkDeleteEvent;
import net.dv8tion.jda.api.events.channel.ChannelDeleteEvent;
import net.dv8tion.jda.api.events.role.RoleDeleteEvent;
import net.dv8tion.jda.api.events.session.ReadyEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;

public class MusicCommandListener extends ListenerAdapter {
    private final MusicCommandService service;
    private final DiscordRateLimitInterceptor rateLimits;
    private final InteractionGateway gateway;
    private final DevOps devOps;

    public MusicCommandListener(MusicPlayerService musicService,
                                RuntimeConfigSnapshot runtimeConfig,
                                GuildSettingsService settingsService,
                                ModerationService moderationService,
                                HoneypotService honeypotService,
                                ShortUrlService shortUrlService,
                                TicketService ticketService,
                                MusicCommandChannelProvisioningService provisioningState) {
        this(musicService, runtimeConfig, settingsService, moderationService, honeypotService, shortUrlService, ticketService, null, provisioningState);
    }

    public MusicCommandListener(MusicPlayerService musicService,
                                RuntimeConfigSnapshot runtimeConfig,
                                GuildSettingsService settingsService,
                                ModerationService moderationService,
                                HoneypotService honeypotService,
                                ShortUrlService shortUrlService,
                                TicketService ticketService,
                                MessageStatsEventService statsEventService,
                                MusicCommandChannelProvisioningService provisioningState) {
        this(musicService, runtimeConfig, settingsService, moderationService, honeypotService, new InMemorySignals(), shortUrlService, ticketService, statsEventService, null, provisioningState);
    }

    public MusicCommandListener(MusicPlayerService musicService,
                                RuntimeConfigSnapshot runtimeConfig,
                                GuildSettingsService settingsService,
                                ModerationService moderationService,
                                HoneypotService honeypotService,
                                Signals signals,
                                ShortUrlService shortUrlService,
                                TicketService ticketService,
                                MusicCommandChannelProvisioningService provisioningState) {
        this(musicService, runtimeConfig, settingsService, moderationService, honeypotService, signals, shortUrlService, ticketService, null, null, provisioningState);
    }

    public MusicCommandListener(MusicPlayerService musicService,
                                RuntimeConfigSnapshot runtimeConfig,
                                GuildSettingsService settingsService,
                                ModerationService moderationService,
                                HoneypotService honeypotService,
                                Signals signals,
                                ShortUrlService shortUrlService,
                                TicketService ticketService,
                                MessageStatsEventService statsEventService,
                                WordChainOps wordChainOps,
                                MusicCommandChannelProvisioningService provisioningState) {
        this.service = new MusicCommandService(
                musicService,
                runtimeConfig,
                settingsService,
                moderationService,
                honeypotService,
                shortUrlService,
                ticketService,
                statsEventService,
                wordChainOps,
                provisioningState
        );
        this.gateway = new InteractionGateway(service, signals);
        DevService developerCommands = new DevService(
                runtimeConfig,
                musicService::getActivePlaybackGuildCount,
                shortUrlService
        );
        developerCommands.setMusicPanelCommand(service.devMusicPanelCommandHandler()::execute);
        developerCommands.setMusicInfoCommand(service.devMusicInfoCommandHandler()::execute);
        this.devOps = new DevOps(developerCommands);
        this.rateLimits = new DiscordRateLimitInterceptor(service.backgroundRest(), service.devMusicInfoCommandHandler()::observePanelRateLimit);
    }

    public void initializeSelfRoles(SelfRoleOps ops) { service.initializeSelfRoles(ops); }

    public void initializeLeveling(com.norule.musicbot.service.leveling.LevelingService leveling,
                                   java.util.function.Supplier<String> dashboardBase) {
        service.levelCommandHandler().initialize(leveling, dashboardBase);
    }

    public void initializeSettingsDashboard(java.util.function.Supplier<String> dashboardBase) {
        service.settingsCommandHandler().initializeDashboard(dashboardBase);
    }

    public SelfRoleOps selfRoleOps() { return service.selfRoleOps(); }

    public void initializeMusicDiagnostics(MusicDiagnosticsSqliteRepository repository) {
        service.devMusicInfoCommandHandler().initialize(repository);
    }
    public void initializePanelPersistence(MusicPanelBindingService bindings) {
        service.initializePanelPersistence(bindings);
    }

    public DiscordRateLimitInterceptor rateLimitInterceptor() {
        return rateLimits;
    }

    public com.norule.musicbot.discord.bot.gateway.panel.MusicPanelRefreshCoordinator.RuntimeMetrics panelRuntimeMetrics() {
        return service.panelRuntimeMetrics();
    }

    @Override
    public void onHttpRequest(net.dv8tion.jda.api.events.http.HttpRequestEvent event) {
        rateLimits.observeCompletion(event.getRestAction(), event.getResponse().code);
    }

    public DiscordBackgroundRestQueue backgroundRest() {
        return service.backgroundRest();
    }

    public void reloadRuntimeConfig(RuntimeConfigSnapshot newConfig) {
        service.reloadRuntimeConfig(newConfig);
        devOps.reloadRuntimeConfig(newConfig);
    }

    public void clearGuildCommandsThrottled() {
        service.clearGuildCommandsThrottled();
    }

    @Override
    public void onShutdown(net.dv8tion.jda.api.events.session.ShutdownEvent event) {
        if (service.currentJda() == event.getJDA()) service.ticketOps().close();
    }

    public void shutdown() {
        service.shutdown();
    }

    @Override
    public void onReady(ReadyEvent event) {
        service.onReady(event);
        if (selfRoleOps() != null) selfRoleOps().maintain(event.getJDA());
    }

    @Override
    public void onGuildJoin(GuildJoinEvent event) {
        service.onGuildJoin(event);
    }

    public MusicPanelModeResolver.Selection musicPanelStatus(Guild guild) {
        return service.musicPanelController().panelMode(guild);
    }

    @Override
    public void onGuildLeave(GuildLeaveEvent event) {
        service.onGuildLeave(event);
        if (selfRoleOps() != null) selfRoleOps().left(event.getGuild().getId());
    }

    @Override
    public void onGuildMemberRoleAdd(GuildMemberRoleAddEvent event) {
        if (selfRoleOps() != null) selfRoleOps().memberRolesChanged(event.getGuild(), event.getUser().getId(),
                event.getRoles().stream().map(Role::getId).collect(Collectors.toSet()));
    }

    @Override
    public void onGuildMemberRoleRemove(GuildMemberRoleRemoveEvent event) {
        if (selfRoleOps() != null) selfRoleOps().memberRolesChanged(event.getGuild(), event.getUser().getId(),
                event.getRoles().stream().map(Role::getId).collect(Collectors.toSet()));
    }

    @Override
    public void onRoleDelete(RoleDeleteEvent event) {
        if (selfRoleOps() != null) selfRoleOps().roleDeleted(event.getGuild(), event.getRole().getId(),
                key -> service.i18nService().t(service.lang(event.getGuild().getIdLong()), "self_role." + key));
    }

    @Override
    public void onChannelDelete(ChannelDeleteEvent event) {
        if (event.isFromGuild()) service.musicPanelChannelDeleted(event.getGuild().getIdLong(), event.getChannel().getIdLong());
        if (selfRoleOps() != null && event.isFromGuild()) {
            selfRoleOps().bindingDeleted(event.getGuild(), event.getChannel().getId(), java.util.Set.of());
        }
    }

    @Override
    public void onMessageDelete(MessageDeleteEvent event) {
        service.onMessageDelete(event);
        if (selfRoleOps() != null && event.isFromGuild()) {
            selfRoleOps().bindingDeleted(event.getGuild(), event.getChannel().getId(), java.util.Set.of(event.getMessageId()));
        }
    }

    @Override
    public void onMessageBulkDelete(MessageBulkDeleteEvent event) {
        service.onMessageBulkDelete(event);
        if (selfRoleOps() != null) selfRoleOps().bindingDeleted(event.getGuild(), event.getChannel().getId(),
                java.util.Set.copyOf(event.getMessageIds()));
    }

    @Override
    public void onMessageReceived(MessageReceivedEvent event) {
        if (devOps.handleMessage(event)) {
            return;
        }
        service.onMessageReceived(event);
    }

    @Override
    public void onSlashCommandInteraction(SlashCommandInteractionEvent event) {
        gateway.onSlash(event);
    }

    public void bindResourceMonitoring(java.util.function.Supplier<com.norule.musicbot.domain.monitoring.JvmResourceSample> sample) {
        devOps.bindResourceMonitoring(sample);
    }

    @Override
    public void onCommandAutoCompleteInteraction(CommandAutoCompleteInteractionEvent event) {
        gateway.onAutoComplete(event);
    }

    @Override
    public void onStringSelectInteraction(StringSelectInteractionEvent event) {
        gateway.onStringSelect(event);
    }

    @Override
    public void onModalInteraction(ModalInteractionEvent event) {
        gateway.onModal(event);
    }

    @Override
    public void onButtonInteraction(ButtonInteractionEvent event) {
        if (devOps.handleButton(event)) {
            return;
        }
        gateway.onButton(event);
    }

    @Override
    public void onEntitySelectInteraction(EntitySelectInteractionEvent event) {
        if (devOps.handleEntitySelect(event)) {
            return;
        }
        gateway.onEntitySelect(event);
    }
}
