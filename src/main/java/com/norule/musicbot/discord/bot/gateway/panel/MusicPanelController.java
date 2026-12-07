package com.norule.musicbot.discord.bot.gateway.panel;

import com.norule.musicbot.discord.bot.app.MusicCommandService;
import com.norule.musicbot.discord.bot.gateway.DeferredInteractionResponse;
import com.norule.musicbot.discord.bot.gateway.command.music.MusicCommandChannelProvisioner;
import com.norule.musicbot.discord.bot.gateway.command.music.MusicTextResolver;
import com.norule.musicbot.domain.music.MusicPanelMode;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.channel.middleman.GuildMessageChannel;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.LongConsumer;

public final class MusicPanelController {
    private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger(MusicPanelController.class);
    private final MusicCommandService owner;
    private final MusicCommandChannelProvisioner commandChannelProvisioner;
    private final LongConsumer panelRefresher;
    private final MusicPanelRefreshService refreshService;
    private final MusicPanelModeResolver modes;
    public MusicPanelController(MusicCommandService owner,
                                MusicCommandChannelProvisioner commandChannelProvisioner,
                                LongConsumer panelRefresher,
                                MusicPanelRefreshService refreshService, MusicPanelModeResolver modes) {
        this.owner = owner;
        this.commandChannelProvisioner = commandChannelProvisioner;
        this.panelRefresher = panelRefresher;
        this.refreshService = refreshService;
        this.modes = modes;
    }

    public void ensurePanelForChannel(Guild guild, GuildMessageChannel channel, String lang) {
        refreshService.createPanelMessageWithFeedback(guild, channel, lang, () -> {
        }, error -> {
        });
    }

    public MusicPanelModeResolver.Selection panelMode(Guild guild) { return modes.resolve(guild); }

    public CompletableFuture<Void> synchronizeSettings(Guild guild, long expectedChannelId) {
        return refreshService.synchronizeSettings(guild, expectedChannelId);
    }

    public boolean isCommandChannelAllowed(Guild guild, long channelId) {
        var mode = modes.resolve(guild);
        return !mode.modern() || java.util.Objects.equals(mode.channelId(), channelId);
    }

    public CompletableFuture<GuildMessageChannel> resolveOrCreateCommandChannel(Guild guild, GuildMessageChannel fallback) {
        var mode = modes.resolve(guild);
        return CompletableFuture.completedFuture(mode.modern() ? mode.channel()
                : fallback);
    }

    public void playQueued(Guild guild, GuildMessageChannel channel, MusicPanelModeResolver.Selection mode,
                           java.util.function.Consumer<String> onError) {
        refreshService.playQueued(guild, channel, mode, onError);
    }

    public void playQueued(Guild guild, GuildMessageChannel channel) {
        refreshService.playQueued(guild, channel);
    }

    public void playQueued(Guild guild, Long interactionChannelId, MusicPanelModeResolver.Selection mode,
                           String source, java.util.function.Consumer<String> onError) {
        refreshService.playQueued(guild, interactionChannelId, mode, source, onError);
    }

    public void validatePlayTarget(Guild guild, GuildMessageChannel channel, String source) {
        refreshService.validatePlayTarget(guild, channel, source);
    }

    public void playQueuedInChannel(Guild guild, GuildMessageChannel channel, MusicPanelModeResolver.Selection mode,
                                    String source, java.util.function.Consumer<String> onError) {
        refreshService.playQueuedInChannel(guild, channel, mode, source, onError);
    }

    public void initializeGuild(Guild guild) {
        if (guild == null) return;
        initializeGuilds(List.of(guild));
        try {
            owner.interactionWorkers().execute(() -> {
                if (guild.getJDA().getGuildById(guild.getIdLong()) != guild) return;
                try {
                    var settings = owner.settingsService().getMusic(guild.getIdLong());
                    if (settings.getPanelMode() == MusicPanelMode.MODERN && settings.getCommandChannelId() == null) {
                        commandChannelProvisioner.queueGuildJoinProvisioning(guild, null);
                    }
                } catch (RuntimeException failure) {
                    commandChannelProvisioner.logProvisioningFailure(guild, failure);
                }
            });
        } catch (RejectedExecutionException failure) {
            LOGGER.debug("Music channel provisioning admission unavailable: guildId={}", guild.getIdLong());
        }
    }

    public void initializeGuilds(List<Guild> guilds) {
        initializeGuilds(guilds, guildId -> owner.musicService().setGuildStateChangeListener(guildId,
                reason -> refreshService.requestRefresh(guildId, RefreshReason.valueOf(reason.name()))));
    }

    static void initializeGuilds(List<Guild> guilds, LongConsumer registerListener) {
        // Startup/cache population only installs local listeners. Provision on demand.
        guilds.forEach(guild -> registerListener.accept(guild.getIdLong()));
    }

    public void guildLeft(long guildId) {
        commandChannelProvisioner.guildLeft(guildId);
        modes.forget(guildId);
    }

    public void moveActivePanelToBottom(Guild guild, GuildMessageChannel preferredChannel) {
        if (guild == null) {
            return;
        }
        MusicPanelStateStore.PanelRef active = owner.panelRefs().get(guild.getIdLong());
        if (active == null) {
            return;
        }
        GuildMessageChannel activeChannel = MusicPanelRefreshService.cachedChannel(guild, active.channelId);
        if (activeChannel == null || !activeChannel.canTalk()) {
            return;
        }
        if (preferredChannel != null) {
            owner.musicService().rememberCommandChannel(guild.getIdLong(), preferredChannel.getIdLong());
        }
        panelRefresher.accept(guild.getIdLong());
    }

    public void refreshPanel(long guildId) {
        panelRefresher.accept(guildId);
    }
    public void handlePanelSlashCommand(SlashCommandInteractionEvent event, String lang, DeferredInteractionResponse response) {
        GuildMessageChannel fallback = event.getChannel().asGuildMessageChannel();
        Guild guild = event.getGuild();
        var mode = modes.resolve(guild);
        if (mode.fallback() && mode.channelId() == null && owner.has(event.getMember(), Permission.MANAGE_SERVER)) {
            commandChannelProvisioner.reconfigureCommandChannel(guild).whenComplete((channel, failure) ->
                    response.dispatch(owner.interactionWorkers(), () -> {
                        if (failure == null) {
                            showPanel(guild, channel, lang, response, "");
                            return;
                        }
                        Throwable cause = failure instanceof java.util.concurrent.CompletionException
                                ? failure.getCause() : failure;
                        commandChannelProvisioner.logProvisioningFailure(guild, cause);
                        String explanation = cause instanceof MusicCommandChannelProvisioner.MissingPermissionException missing
                                ? owner.musicText(lang, "panel_provision_missing_permission", Map.of("permission",
                                        owner.musicText(lang, "panel_permission_" + missing.permission().name())))
                                : owner.musicText(lang, "panel_provision_unavailable");
                        showPanel(guild, fallback, lang, response, "\n" + explanation);
                    }));
            return;
        }
        String explanation = mode.fallback() && mode.channelId() != null
                ? "\n" + new MusicTextResolver(owner::i18nService).panelStatus(lang, mode) : "";
        showPanel(guild, mode.modern() ? mode.channel() : fallback, lang, response, explanation);
    }

    private void showPanel(Guild guild, GuildMessageChannel panelChannel, String lang,
                           DeferredInteractionResponse response, String explanation) {
        if (panelChannel == null) {
            response.text(owner.musicText(lang, "panel_text_channel_only") + explanation);
            return;
        }
        refreshService.createPanelMessageWithFeedback(guild, panelChannel, lang,
                () -> response.text(owner.musicText(lang, "panel_ready",
                        Map.of("channel", panelChannel.getAsMention())) + explanation),
                error -> response.text(owner.musicText(lang, "panel_update_failed", Map.of("error", error)) + explanation));
    }
    public boolean handlePanelButtonInteraction(ButtonInteractionEvent event, String lang) {
        String id = event.getComponentId();
        if (!isPanelButton(id)) {
            return false;
        }

        Guild guild = event.getGuild();
        if (guild == null || !(event.getChannel() instanceof GuildMessageChannel channel)) {
            return true;
        }

        MusicPanelStateStore.PanelRef active = owner.panelRefs().get(guild.getIdLong());
        if (active == null || active.channelId != channel.getIdLong() || active.messageId != event.getMessageIdLong()) {
            event.reply(owner.i18nService().t(lang, "music.panel_stale")).setEphemeral(true)
                    .queue(success -> {
                        if (active == null && modes.resolve(guild).modern()) {
                            ensurePanelForChannel(guild, channel, lang);
                        }
                    });
            return true;
        }
        if (!owner.canControlPanel(guild, event.getMember())) {
            event.reply(owner.i18nService().t(lang, "music.panel_same_voice_only")).setEphemeral(true).queue();
            return true;
        }
        long remaining = owner.acquirePanelButtonCooldown(event.getUser().getIdLong());
        if (remaining > 0L) {
            event.reply(owner.i18nService().t(lang, "general.command_cooldown",
                            Map.of("seconds", String.valueOf(owner.toCooldownSeconds(remaining)))))
                    .setEphemeral(true)
                    .queue();
            return true;
        }

        DeferredInteractionResponse.acknowledgeEdit(event, "music-panel", owner.interactionWorkers(),
                owner.i18nService().t(lang, "general.interaction_failed"), hook -> {
            // The active panel and voice membership can change while ACK is in transit.
            if (owner.panelRefs().get(guild.getIdLong()) != active) {
                hook.sendMessage(owner.i18nService().t(lang, "music.panel_stale")).setEphemeral(true).queue();
                return;
            }
            if (!owner.canControlPanel(guild, event.getMember())) {
                hook.sendMessage(owner.i18nService().t(lang, "music.panel_same_voice_only")).setEphemeral(true).queue();
                return;
            }
            switch (id) {
                case MusicCommandService.PANEL_PLAY_PAUSE -> {
                    owner.musicService().togglePause(guild);
                    owner.requestPanelRefresh(guild.getIdLong(), RefreshReason.BUTTON_INTERACTION);
                }
                case MusicCommandService.PANEL_SKIP -> {
                    owner.musicService().skip(guild);
                    owner.requestPanelRefresh(guild.getIdLong(), RefreshReason.BUTTON_INTERACTION);
                }
                case MusicCommandService.PANEL_STOP -> {
                    owner.musicService().stop(guild);
                    owner.requestPanelRefresh(guild.getIdLong(), RefreshReason.BUTTON_INTERACTION);
                }
                case MusicCommandService.PANEL_LEAVE -> {
                    owner.musicService().stop(guild);
                    owner.musicService().leaveChannel(guild);
                    owner.requestPanelRefresh(guild.getIdLong(), RefreshReason.BUTTON_INTERACTION);
                }
                case MusicCommandService.PANEL_REPEAT_TOGGLE -> {
                    owner.setRepeat(guild, nextRepeatMode(owner.musicService().getRepeatMode(guild)));
                    owner.requestPanelRefresh(guild.getIdLong(), RefreshReason.BUTTON_INTERACTION);
                }
                case MusicCommandService.PANEL_AUTOPLAY_TOGGLE -> {
                    owner.toggleAutoplay(guild.getIdLong());
                    owner.requestPanelRefresh(guild.getIdLong(), RefreshReason.BUTTON_INTERACTION);
                }
                case MusicCommandService.PANEL_VOLUME_DOWN -> {
                    owner.adjustPanelVolume(guild, -10);
                    owner.requestPanelRefresh(guild.getIdLong(), RefreshReason.BUTTON_INTERACTION);
                }
                case MusicCommandService.PANEL_VOLUME_UP -> {
                    owner.adjustPanelVolume(guild, 10);
                    owner.requestPanelRefresh(guild.getIdLong(), RefreshReason.BUTTON_INTERACTION);
                }
                case MusicCommandService.PANEL_REFRESH -> {
                    owner.requestPanelRefresh(guild.getIdLong(), RefreshReason.BUTTON_INTERACTION);
                }
                case MusicCommandService.PANEL_SHUFFLE -> {
                    if (owner.musicService().getQueueSnapshot(guild).isEmpty()) {
                        hook.sendMessage(owner.i18nService().t(lang, "music.queue_empty")).setEphemeral(true).queue();
                        return;
                    }
                    owner.musicService().shuffleQueue(guild);
                    owner.requestPanelRefresh(guild.getIdLong(), RefreshReason.BUTTON_INTERACTION);
                }
                default -> {
                    // No-op: non-panel buttons are filtered by caller/router.
                }
            }
        });
        return true;
    }

    private boolean isPanelButton(String componentId) {
        return List.of(
                MusicCommandService.PANEL_PLAY_PAUSE,
                MusicCommandService.PANEL_SKIP,
                MusicCommandService.PANEL_STOP,
                MusicCommandService.PANEL_LEAVE,
                MusicCommandService.PANEL_REPEAT_TOGGLE,
                MusicCommandService.PANEL_AUTOPLAY_TOGGLE,
                MusicCommandService.PANEL_VOLUME_DOWN,
                MusicCommandService.PANEL_VOLUME_UP,
                MusicCommandService.PANEL_REFRESH,
                MusicCommandService.PANEL_SHUFFLE
        ).contains(componentId);
    }

    private String nextRepeatMode(String currentMode) {
        if ("OFF".equalsIgnoreCase(currentMode)) {
            return "SINGLE";
        }
        if ("SINGLE".equalsIgnoreCase(currentMode)) {
            return "ALL";
        }
        return "OFF";
    }
}





