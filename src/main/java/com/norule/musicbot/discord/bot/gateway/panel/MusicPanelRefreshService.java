package com.norule.musicbot.discord.bot.gateway.panel;

import net.dv8tion.jda.api.exceptions.RateLimitedException;
import com.norule.musicbot.domain.music.MusicDiagnostics;
import com.norule.musicbot.domain.music.MusicPanelMode;
import com.norule.musicbot.discord.bot.gateway.DiscordRateLimitInterceptor;

import net.dv8tion.jda.api.components.actionrow.ActionRow;
import com.norule.musicbot.discord.bot.app.MusicCommandService;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.components.buttons.Button;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.channel.middleman.GuildMessageChannel;
import net.dv8tion.jda.api.entities.channel.concrete.ThreadChannel;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.requests.ErrorResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Comparator;
import java.util.Map;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.concurrent.atomic.AtomicReference;

public final class MusicPanelRefreshService {
    public MusicPanelRefreshCoordinator.RuntimeMetrics runtimeMetrics() { return coordinator.runtimeMetrics(); }
    private static final Logger LOGGER = LoggerFactory.getLogger(MusicPanelRefreshService.class);
    private static final int PROGRESS_TIMEOUT_SECONDS = 10;
    private static final int FOREGROUND_TIMEOUT_SECONDS = 15;

    private final MusicCommandService owner;
    private final MusicPanelStateStore stateStore;
    private final MusicPanelRenderer panelRenderer;
    private final MusicPanelRefreshCoordinator coordinator;
    private final long panelPeriodicRefreshMs;
    private final PanelRefreshFailurePolicy failurePolicy;
    private final MusicPanelModeResolver modes;
    @FunctionalInterface
    interface EditActionFactory {
        net.dv8tion.jda.api.requests.restaction.MessageEditAction create(GuildMessageChannel channel, long messageId,
                MusicPanelSnapshot snapshot, boolean background, java.util.function.Supplier<String> diagnostics);
    }
    private final EditActionFactory edits;
    private record PlayRequest(Long interactionChannelId, MusicPanelModeResolver.Selection mode,
                               String source, List<Consumer<String>> errors, GuildMessageChannel interactionChannel, String requestId) {
        PlayRequest(Long interactionChannelId, MusicPanelModeResolver.Selection mode, String source,
                    Consumer<String> onError, GuildMessageChannel interactionChannel) {
            this(interactionChannelId, mode, source, List.of(onError), interactionChannel, java.util.UUID.randomUUID().toString());
        }

        PlayRequest coalesce(PlayRequest newer) {
            return new PlayRequest(newer.interactionChannelId(), newer.mode(), newer.source(),
                    java.util.stream.Stream.concat(errors.stream(), newer.errors().stream()).toList(), newer.interactionChannel(), newer.requestId());
        }
    }
    private final Map<Long, PlayRequest> playChannels = new ConcurrentHashMap<>();
    private record TargetDiagnostic(Long channelId, String reason, List<String> permissions) {}
    private final Map<Long, TargetDiagnostic> targetDiagnostics = new ConcurrentHashMap<>();
    private volatile boolean closed;

    public MusicPanelRefreshService(MusicCommandService owner,
                                    MusicPanelStateStore stateStore,
                                    MusicPanelRenderer panelRenderer,
                                    ScheduledExecutorService scheduler,
                                    long panelPeriodicRefreshMs, MusicPanelModeResolver modes) {
        this(owner, stateStore, panelRenderer, scheduler, panelPeriodicRefreshMs, modes, System::nanoTime);
    }

    MusicPanelRefreshService(MusicCommandService owner, MusicPanelStateStore stateStore, MusicPanelRenderer panelRenderer,
            ScheduledExecutorService scheduler, long panelPeriodicRefreshMs, MusicPanelModeResolver modes,
            LongSupplier nanoTime) {
        this(owner, stateStore, panelRenderer, scheduler, panelPeriodicRefreshMs, modes, nanoTime,
                (channel, messageId, snapshot, background, diagnostics) ->
                        DiscordRateLimitInterceptor.panelEdit(channel, messageId, background, diagnostics)
                                .setEmbeds(snapshot.embed()).setComponents(snapshot.components()));
    }

    MusicPanelRefreshService(MusicCommandService owner, MusicPanelStateStore stateStore, MusicPanelRenderer panelRenderer,
            ScheduledExecutorService scheduler, long panelPeriodicRefreshMs, MusicPanelModeResolver modes,
            LongSupplier nanoTime, EditActionFactory edits) {
        this.owner = owner;
        this.edits = edits;
        this.modes = modes;
        this.stateStore = stateStore;
        this.panelRenderer = panelRenderer;
        this.coordinator = new MusicPanelRefreshCoordinator(scheduler, this::prepareRefresh, nanoTime);
        this.panelPeriodicRefreshMs = panelPeriodicRefreshMs;
        this.failurePolicy = new PanelRefreshFailurePolicy();
    }

    private record Operation(long revision, MusicPanelModeResolver.Selection selection, String source, String requestId) {}
    private record RecoveryAttempt(Operation operation, MusicPanelStateStore.PanelRef old, GuildMessageChannel target) {}
    private record SettingsSync(long revision, CompletableFuture<Void> result) {}
    private final Map<Long, SettingsSync> settingsSyncs = new ConcurrentHashMap<>();

    public void createPanelMessageWithFeedback(Guild guild, GuildMessageChannel channel, String lang, Runnable onSuccess, Consumer<String> onError) {
        recoverPanel(guild, channel, "music-panel").whenComplete((ignored, failure) -> {
            if (failure == null) onSuccess.run();
            else onError.accept(safeErrorMessage(failure));
        });
    }

    public CompletableFuture<Void> recoverPanel(Guild guild, GuildMessageChannel fallback, String source) {
        if (guild == null) return CompletableFuture.failedFuture(new IllegalArgumentException("Guild is unavailable"));
        long guildId = guild.getIdLong();
        if (!"settings".equals(source)) modes.revalidate(guildId);
        modes.resolve(guild);
        var attempt = new AtomicReference<RecoveryAttempt>();
        owner.backgroundRest().cancelPending("music-panel:" + guildId);
        return coordinator.submit(guildId, () -> {
            Operation operation = operation(guild, source);
            GuildMessageChannel target = resolveTarget(guild, operation.selection(), operation.selection(),
                    fallback == null ? null : Long.valueOf(fallback.getIdLong()), source, fallback, operation.requestId());
            attempt.set(new RecoveryAttempt(operation, stateStore.getPanelRef(guildId), target));
            lifecycleLog("MUSIC_PANEL_RECOVERY_STARTED", guild, stateStore.getPanelRef(guildId), target, null, operation, "REQUESTED");
            return prepareRecovery(guild, target, operation);
        }).whenComplete((ignored, failure) -> {
            RecoveryAttempt completed = attempt.get();
            Operation current = completed == null ? operation(guild, source) : completed.operation();
            lifecycleLog(failure == null ? "MUSIC_PANEL_RECOVERY_SUCCEEDED" : "MUSIC_PANEL_RECOVERY_FAILED",
                    guild, completed == null ? null : completed.old(), completed == null ? fallback : completed.target(),
                    stateStore.getPanelRef(guildId), current,
                    failure == null ? "COMPLETED" : MusicPanelModeResolver.failureReason(failure) + ": " + safeErrorMessage(failure));
        });
    }

    private CompletableFuture<MusicPanelRefreshCoordinator.Update> prepareRecovery(Guild guild, GuildMessageChannel target, Operation operation) {
        requireCurrent(guild, operation);
        requireUsable(guild, target);
        long guildId = guild.getIdLong();
        var ref = stateStore.getPanelRef(guildId);
        if (ref != null && ref.channelId != target.getIdLong()) {
            return replaceManagedPanel(guild, target, !operation.selection().modern(), operation);
        }
        if (ref == null) {
            CompletableFuture<MusicPanelStateStore.PanelRef> resolved = new CompletableFuture<>();
            resolveOrCreatePanel(guild, target, owner.lang(guildId), resolved, operation);
            return resolved.thenApply(found -> recoveryUpdate(guild, target, found, operation));
        }
        if (!guild.getSelfMember().hasPermission(target, Permission.MESSAGE_HISTORY)) {
            return CompletableFuture.failedFuture(missingHistoryPermission(guildId));
        }
        // A manual recovery validates the actual message; unchanged snapshots cannot hide a deleted panel.
        coordinator.submitted(guildId);
        return DiscordRateLimitInterceptor.track(target.retrieveMessageById(ref.messageId),
                "MUSIC_PANEL_RECOVERY_VERIFY", false, false, "GET",
                "/channels/" + ref.channelId + "/messages/" + ref.messageId).submit()
                .handle((message, failure) -> {
                    reportDeletedChannel(guild, target.getIdLong(), failure, modes);
                    requireCurrent(guild, operation);
                    if (failure != null) {
                        if (!isUnknownMessage(failure)) return CompletableFuture.<MusicPanelRefreshCoordinator.Update>failedFuture(failure);
                        invalidateReference(guild, ref, operation, "UNKNOWN_MESSAGE");
                        return createPanelInChannel(guild, target, operation);
                    }
                    if (!isMusicPanelMessage(guild, message)) return CompletableFuture.<MusicPanelRefreshCoordinator.Update>failedFuture(
                            new IllegalStateException("Stored message is not a managed music panel"));
                    return CompletableFuture.completedFuture(prepareVerifiedUpdate(guild, target, ref, message, operation));
                }).thenCompose(prepared -> prepared);
    }

    private MusicPanelRefreshCoordinator.Update recoveryUpdate(Guild guild, GuildMessageChannel target,
            MusicPanelStateStore.PanelRef ref, Operation operation) {
        requireCurrent(guild, operation);
        MusicPanelSnapshot snapshot = render(guild, owner.lang(guild.getIdLong()));
        return new MusicPanelRefreshCoordinator.Update(ref.channelId, ref.messageId, snapshot,
                () -> sendUpdate(guild.getIdLong(), target, ref, snapshot));
    }

    private CompletableFuture<MusicPanelRefreshCoordinator.Update> restoreRetainedPanel(Guild guild,
            GuildMessageChannel target, MusicPanelStateStore.PanelRef retained, Operation operation) {
        coordinator.submitted(guild.getIdLong());
        return DiscordRateLimitInterceptor.track(target.retrieveMessageById(retained.messageId),
                "MUSIC_PANEL_RECOVERY_VERIFY", false, false, "GET",
                "/channels/" + retained.channelId + "/messages/" + retained.messageId).submit().thenApply(message -> {
            requireCurrent(guild, operation);
            if (!isMusicPanelMessage(guild, message)) throw new IllegalStateException("Stored message is not a managed music panel");
            return prepareVerifiedUpdate(guild, target, retained, message, operation);
        }).handle((update, failure) -> {
            reportDeletedChannel(guild, target.getIdLong(), failure, modes);
            requireCurrent(guild, operation);
            if (failure == null) return CompletableFuture.completedFuture(update);
            if (!isUnknownMessage(failure)) return CompletableFuture.<MusicPanelRefreshCoordinator.Update>failedFuture(failure);
            clearPanel(guild.getIdLong(), retained.channelId, retained.messageId);
            return createPanelInChannel(guild, target, operation);
        }).thenCompose(result -> result);
    }

    public void restorePanels() {
        JDA jda = owner.currentJda();
        if (jda != null) {
            MusicPanelController.initializeGuilds(jda.getGuilds(), guildId ->
                    owner.musicService().setGuildStateChangeListener(guildId,
                            reason -> requestRefresh(guildId, RefreshReason.valueOf(reason.name()))));
            LOGGER.info("[NoRule] Music panel startup: guilds={} restoredBindings={} startupRestTasks=0",
                    jda.getGuilds().size(), stateStore.snapshotGuildIds().size());
        }
    }

    /** Never provisions or adopts a command channel. One existing guild binding remains authoritative. */
    public CompletableFuture<String> sendDeveloperPanel(GuildMessageChannel channel) {
        Guild guild = channel.getGuild();
        long guildId = guild.getIdLong();
        owner.backgroundRest().cancelPending("music-panel:" + guildId);
        long[] originalMessageId = {0L};
        return coordinator.submit(guildId, () -> {
            Operation operation = operation(guild, "developer");
            requireUsable(guild, channel);
            Permission missing = missingRefreshPermission(guild, channel);
            if (missing == null && !guild.getSelfMember().hasPermission(channel, Permission.MESSAGE_HISTORY)) {
                missing = Permission.MESSAGE_HISTORY;
            }
            if (missing != null) {
                return CompletableFuture.failedFuture(new IllegalStateException(
                        "Missing permissions to send music panel in this channel: " + missing.getName()));
            }
            MusicPanelStateStore.PanelRef ref = stateStore.getPanelRef(guildId);
            if (ref != null && ref.channelId != channel.getIdLong()) {
                return CompletableFuture.failedFuture(new IllegalStateException(
                        "This guild already has a music panel bound to channel " + ref.channelId
                                + ". Use that channel; only one music panel per guild is supported."));
            }
            originalMessageId[0] = ref == null ? 0L : ref.messageId;
            if (ref == null) {
                // One-time migration for panels created before durable bindings existed.
                // A failed history read never authorizes another message.
                return DiscordRateLimitInterceptor.track(channel.getHistory().retrievePast(50),
                        "MUSIC_PANEL_DEV_RECOVERY", false, false,
                        "GET", "/channels/" + channel.getId() + "/messages").submit().thenCompose(messages -> {
                    requireCurrent(guild, operation);
                    Message recovered = messages.stream().filter(message -> isMusicPanelMessage(guild, message))
                            .max(Comparator.comparingLong(Message::getIdLong)).orElse(null);
                    if (recovered == null) {
                        return createPanelInChannel(guild, channel, operation);
                    }
                    originalMessageId[0] = recovered.getIdLong();
                    MusicPanelStateStore.PanelRef recoveredRef = new MusicPanelStateStore.PanelRef(
                            channel.getIdLong(), recovered.getIdLong());
                    return CompletableFuture.completedFuture(prepareVerifiedUpdate(guild, channel, recoveredRef, recovered, operation));
                });
            }
            return DiscordRateLimitInterceptor.track(channel.retrieveMessageById(ref.messageId),
                    "MUSIC_PANEL_DEV_VERIFY", false, false,
                    "GET", "/channels/" + ref.channelId + "/messages/" + ref.messageId).submit().handle((message, failure) -> {
                reportDeletedChannel(guild, channel.getIdLong(), failure, modes);
                requireCurrent(guild, operation);
                if (failure != null) {
                    if (isUnknownMessage(failure)) {
                        clearPanel(guild.getIdLong(), ref.channelId, ref.messageId);
                        return createPanelInChannel(guild, channel, operation);
                    }
                    return CompletableFuture.<MusicPanelRefreshCoordinator.Update>failedFuture(failure);
                }
                if (!isMusicPanelMessage(guild, message)) {
                    return CompletableFuture.<MusicPanelRefreshCoordinator.Update>failedFuture(new IllegalStateException(
                            "The stored message is not a music panel owned by this bot; binding retained."));
                }
                return CompletableFuture.completedFuture(prepareVerifiedUpdate(guild, channel, ref, message, operation));
            }).thenCompose(prepared -> prepared);
        }).thenApply(ignored -> {
            MusicPanelStateStore.PanelRef ref = stateStore.getPanelRef(guildId);
            String action = originalMessageId[0] == 0 ? "created"
                    : originalMessageId[0] == ref.messageId ? "updated" : "recreated";
            LOGGER.info("[NoRule] Music panel {}: guildId={} channelId={} oldMessageId={} messageId={} source=DEV_COMMAND",
                    action, guildId, ref.channelId, originalMessageId[0], ref.messageId);
            String summary = "recreated".equals(action)
                    ? "Previous music panel was deleted.\nA new music panel has been created successfully."
                    : "Music panel " + action + " successfully.";
            return "[NoRule] " + summary + "\nGuild: " + guild.getName() + "\nChannel: " + channel.getAsMention()
                    + "\nMessage ID: " + ref.messageId + "\nhttps://discord.com/channels/" + guildId + "/" + ref.channelId + "/" + ref.messageId;
        }).whenComplete((ignored, failure) -> {
            if (failure != null) {
                LOGGER.warn("[NoRule] Music panel command failed: guildId={} channelId={} reason={}",
                        guildId, channel.getIdLong(), safeErrorMessage(failure));
            }
        });
    }

    private MusicPanelRefreshCoordinator.Update prepareVerifiedUpdate(Guild guild, GuildMessageChannel channel,
                                                                       MusicPanelStateStore.PanelRef ref, Message message, Operation operation) {
        long guildId = guild.getIdLong();
        activatePanel(guild, ref, stateStore.getLastRefreshAt(guildId), operation);
        MusicPanelSnapshot snapshot = render(guild, owner.lang(guildId));
        // Seed comparison from the actual Discord payload, including after a restart.
        coordinator.recordCreated(guildId, null);
        if (message.getEmbeds().size() == 1 && message.getContentRaw().isEmpty()
                && message.getComponents().stream().allMatch(ActionRow.class::isInstance)
                && snapshot.sameContent(new MusicPanelSnapshot(message.getEmbeds().getFirst(), message.getComponents().stream()
                        .map(ActionRow.class::cast).toList()))) {
            coordinator.recordCreated(guildId, new MusicPanelRefreshCoordinator.Update(
                    ref.channelId, ref.messageId, snapshot, null));
        }
        return new MusicPanelRefreshCoordinator.Update(
                ref.channelId, ref.messageId, snapshot, () -> sendUpdate(guildId, channel, ref, snapshot));
    }

    private CompletableFuture<MusicPanelRefreshCoordinator.Update> createPanelInChannel(Guild guild, GuildMessageChannel channel,
            Operation operation) {
        CompletableFuture<MusicPanelStateStore.PanelRef> created = new CompletableFuture<>();
        sendNewPanel(guild, channel, owner.lang(guild.getIdLong()), created, operation);
        return created.thenApply(ref -> null);
    }

    static boolean isUnknownMessage(Throwable failure) {
        return hasResponse(failure, ErrorResponse.UNKNOWN_MESSAGE);
    }

    private static void reportDeletedChannel(Guild guild, long channelId, Throwable failure, MusicPanelModeResolver modes) {
        if (hasResponse(failure, ErrorResponse.UNKNOWN_CHANNEL)) modes.confirmedChannelDeleted(guild, channelId);
    }

    private static boolean hasResponse(Throwable failure, ErrorResponse expected) {
        while (failure != null) {
            if (failure instanceof ErrorResponseException response) {
                return response.getErrorResponse() == expected;
            }
            if (failure.getCause() == failure) {
                break;
            }
            failure = failure.getCause();
        }
        return false;
    }

    private void resolveOrCreatePanel(Guild guild, GuildMessageChannel channel, String lang,
            CompletableFuture<MusicPanelStateStore.PanelRef> result, Operation operation) {
        requireCurrent(guild, operation);
        Permission missingPermission = missingRefreshPermission(guild, channel);
        if (missingPermission != null) {
            logOperationalFailure(guild.getIdLong(), channel.getIdLong(), 0L,
                    "MISSING_PERMISSION", missingPermission);
            String missing = owner.formatMissingPermissionsForPanel(guild.getSelfMember(), channel,
                    Permission.VIEW_CHANNEL, Permission.MESSAGE_SEND, Permission.MESSAGE_EMBED_LINKS);
            result.completeExceptionally(new IllegalStateException(
                    owner.i18nService().t(lang, "general.missing_permissions", Map.of("permissions", missing))
            ));
            return;
        }
        if (guild.getSelfMember().hasPermission(channel, Permission.MESSAGE_HISTORY)) {
            DiscordRateLimitInterceptor.track(
                    channel.getHistory().retrievePast(50), "MUSIC_PANEL_RECOVERY", false, false,
                    "GET", "/channels/" + channel.getId() + "/messages").queue(
                    messages -> recoverPanelOrCreate(guild, channel, lang, messages, result, operation),
                    failure -> {
                        reportDeletedChannel(guild, channel.getIdLong(), failure, modes);
                        LOGGER.debug(
                                "[NoRule] Music panel history recovery skipped: guildId={} channelId={} reason={}",
                                guild.getIdLong(),
                                channel.getIdLong(),
                                safeErrorMessage(failure)
                        );
                        result.completeExceptionally(failure);
                    }
            );
        } else {
            sendNewPanel(guild, channel, lang, result, operation);
        }
    }

    private void recoverPanelOrCreate(Guild guild,
                                      GuildMessageChannel channel,
                                      String lang,
                                      java.util.List<Message> messages,
                                      CompletableFuture<MusicPanelStateStore.PanelRef> result, Operation operation) {
        if (closed || result.isDone()) {
            if (closed) result.completeExceptionally(superseded(guild));
            return;
        }
        if (!current(guild, operation)) { result.completeExceptionally(superseded(guild)); return; }
        Message recovered = messages.stream()
                .filter(message -> isMusicPanelMessage(guild, message))
                .max(Comparator.comparingLong(Message::getIdLong))
                .orElse(null);
        if (recovered == null) {
            sendNewPanel(guild, channel, lang, result, operation);
            return;
        }

        MusicPanelStateStore.PanelRef panelRef = new MusicPanelStateStore.PanelRef(
                channel.getIdLong(),
                recovered.getIdLong()
        );
        synchronized (result) {
            if (closed || result.isDone()) {
                return;
            }
            try {
                activatePanel(guild, panelRef, 0L, operation);
                coordinator.recordCreated(guild.getIdLong(), null);
                result.complete(panelRef);
            } catch (RuntimeException persistenceFailure) {
                modes.log("MUSIC_PANEL_CREATE_FAILED", guild, panelRef.channelId, panelRef.messageId, "PERSISTENCE_FAILURE");
                result.completeExceptionally(persistenceFailure);
            }
        }
        LOGGER.debug(
                "[NoRule] Music panel recovered: guildId={} channelId={} messageId={}",
                guild.getIdLong(),
                channel.getIdLong(),
                recovered.getIdLong()
        );
    }

    private void sendNewPanel(Guild guild, GuildMessageChannel channel, String lang,
            CompletableFuture<MusicPanelStateStore.PanelRef> result, Operation operation) {
        if (closed || result.isDone()) {
            if (closed) result.completeExceptionally(superseded(guild));
            return;
        }
        try {
            requireCurrent(guild, operation);
            requireUsable(guild, channel);
            coordinator.submitted(guild.getIdLong());
            MusicPanelSnapshot snapshot = render(guild, lang);
            DiscordRateLimitInterceptor.track(
                    channel.sendMessageEmbeds(snapshot.embed()).setComponents(snapshot.components()),
                    "MUSIC_PANEL_CREATE", false, false, "POST", "/channels/" + channel.getId() + "/messages")
                    .queue(message -> {
                        if (!current(guild, operation) || result.isDone()) {
                            discardCreatedPanel(guild, message, operation, result);
                            return;
                        }
                        MusicPanelStateStore.PanelRef panelRef = new MusicPanelStateStore.PanelRef(
                                channel.getIdLong(),
                                message.getIdLong()
                        );
                        synchronized (result) {
                            if (closed || result.isDone()) {
                                discardCreatedPanel(guild, message, operation, result);
                                return;
                            }
                            try {
                                activatePanel(guild, panelRef, System.currentTimeMillis(), operation);
                            } catch (RuntimeException persistenceFailure) {
                                modes.log("MUSIC_PANEL_CREATE_FAILED", guild, panelRef.channelId, panelRef.messageId, "PERSISTENCE_FAILURE");
                                discardCreatedPanel(guild, message, operation, result, persistenceFailure);
                                return;
                            }
                            coordinator.recordCreated(guild.getIdLong(), new MusicPanelRefreshCoordinator.Update(
                                    panelRef.channelId, panelRef.messageId, snapshot, null));
                            result.complete(panelRef);
                        }
                        failurePolicy.clearChannel(guild.getIdLong(), channel.getIdLong());
                        LOGGER.debug(
                                "[NoRule] Music panel created: guildId={} channelId={} messageId={}",
                                guild.getIdLong(),
                                channel.getIdLong(),
                                message.getIdLong()
                        );
                    }, failure -> {
                        modes.log("MUSIC_PANEL_CREATE_FAILED", guild, channel.getIdLong(), 0, MusicPanelModeResolver.failureReason(failure));
                        handlePanelFailure(guild.getIdLong(), channel.getIdLong(), 0L, failure, false);
                        result.completeExceptionally(failure);
                    });
        } catch (RuntimeException failure) {
            modes.log("MUSIC_PANEL_CREATE_FAILED", guild, channel.getIdLong(), 0, MusicPanelModeResolver.failureReason(failure));
            handlePanelFailure(guild.getIdLong(), channel.getIdLong(), 0L, failure, false);
            result.completeExceptionally(failure);
        }
    }

    private void activatePanel(Guild guild, MusicPanelStateStore.PanelRef ref, long refreshedAt, Operation operation) {
        requireCurrent(guild, operation);
        long guildId = guild.getIdLong();
        if (!stateStore.activateIfCurrent(guildId, operation.revision(), ref, refreshedAt,
                operation.selection().fallback())) throw superseded(guild);
        owner.musicService().setGuildStateChangeListener(guildId,
                reason -> requestRefresh(guildId, RefreshReason.valueOf(reason.name())));
    }

    private Operation operation(Guild guild, String source) {
        return operation(guild, source, java.util.UUID.randomUUID().toString());
    }

    private Operation operation(Guild guild, String source, String requestId) {
        return new Operation(stateStore.revision(guild.getIdLong()),
                "settings".equals(source) || "developer".equals(source) ? modes.resolve(guild) : modes.inspect(guild),
                source, requestId);
    }

    private boolean current(Guild guild, Operation operation) {
        var selection = modes.inspect(guild);
        return !closed && stateStore.revision(guild.getIdLong()) == operation.revision()
                && selection.configured() == operation.selection().configured()
                && selection.effective() == operation.selection().effective()
                && Objects.equals(selection.channelId(), operation.selection().channelId());
    }

    private void requireCurrent(Guild guild, Operation operation) {
        if (!current(guild, operation)) throw superseded(guild);
    }

    private IllegalStateException superseded(Guild guild) {
        return new IllegalStateException(owner.musicText(owner.lang(guild.getIdLong()), "panel_operation_superseded"));
    }

    private void requireUsable(Guild guild, GuildMessageChannel channel) {
        if (channel == null) throw new IllegalStateException(owner.musicText(owner.lang(guild.getIdLong()), "panel_text_channel_only"));
        if (missingRefreshPermission(guild, channel) != null) throw new IllegalStateException(owner.i18nService().t(
                owner.lang(guild.getIdLong()), "general.missing_permissions", Map.of("permissions",
                owner.formatMissingPermissionsForPanel(guild.getSelfMember(), channel,
                        Permission.VIEW_CHANNEL, MusicPanelModeResolver.sendPermission(channel), Permission.MESSAGE_EMBED_LINKS))));
        if (!MusicPanelModeResolver.usable(channel)) throw new IllegalStateException(owner.musicText(owner.lang(guild.getIdLong()), "panel_target_unavailable"));
    }

    private void invalidateReference(Guild guild, MusicPanelStateStore.PanelRef ref, Operation operation, String reason) {
        if (stateStore.forgetPanel(guild.getIdLong(), ref)) {
            coordinator.recordCreated(guild.getIdLong(), null);
            lifecycleLog("MUSIC_PANEL_STATE_INVALIDATED", guild, ref, null, null, operation, reason);
        }
    }

    private void discardCreatedPanel(Guild guild, Message message, Operation operation,
            CompletableFuture<MusicPanelStateStore.PanelRef> result) {
        discardCreatedPanel(guild, message, operation, result, superseded(guild));
    }

    private void discardCreatedPanel(Guild guild, Message message, Operation operation,
            CompletableFuture<MusicPanelStateStore.PanelRef> result, Throwable cause) {
        // This callback owns the just-created message; never delete a currently active binding.
        if (stateStore.isActivePanel(guild.getIdLong(), message.getChannelIdLong(), message.getIdLong())) {
            result.completeExceptionally(cause);
            return;
        }
        try {
            DiscordRateLimitInterceptor.track(message.delete(), "MUSIC_PANEL_STALE_CREATE_CLEANUP", false, false,
                    "DELETE", "/channels/" + message.getChannelIdLong() + "/messages/" + message.getIdLong()).submit()
                    .whenComplete((ignored, failure) -> {
                        lifecycleLog("MUSIC_PANEL_STATE_INVALIDATED", guild, null, null, null, operation,
                                failure == null ? "STALE_CREATE_REMOVED" : MusicPanelModeResolver.failureReason(failure));
                        if (failure != null) LOGGER.warn("Stale music panel cleanup failed: guildId={} messageId={}",
                                guild.getIdLong(), message.getIdLong(), failure);
                        result.completeExceptionally(cause);
                    });
        } catch (RuntimeException failure) {
            LOGGER.warn("Stale music panel cleanup failed: guildId={} messageId={}", guild.getIdLong(), message.getIdLong(), failure);
            result.completeExceptionally(failure);
        }
    }

    private void lifecycleLog(String event, Guild guild, MusicPanelStateStore.PanelRef old, GuildMessageChannel target,
            MusicPanelStateStore.PanelRef next, Operation operation, String reason) {
        var level = switch (event) {
            case "MUSIC_PANEL_RECOVERY_FAILED" -> org.slf4j.event.Level.WARN;
            case "MUSIC_PANEL_RECOVERY_STARTED", "MUSIC_PANEL_RECOVERY_SUCCEEDED", "MUSIC_PANEL_STATE_INVALIDATED" -> org.slf4j.event.Level.DEBUG;
            default -> org.slf4j.event.Level.INFO;
        };
        LOGGER.atLevel(level).log("event={} guildId={} oldChannelId={} newChannelId={} oldMessageId={} newMessageId={} configuredMode={} effectiveMode={} reason={} source={} revision={} requestId={}",
                event, guild.getIdLong(), old == null ? 0 : old.channelId,
                target == null ? operation.selection().channelId() : Long.valueOf(target.getIdLong()), old == null ? 0 : old.messageId,
                next == null ? 0 : next.messageId, operation.selection().configured(), operation.selection().effective(),
                reason, operation.source(), operation.revision(), operation.requestId());
    }

    private static boolean isMusicPanelMessage(Guild guild, Message message) {
        return message != null
                && message.getAuthor().getIdLong() == guild.getSelfMember().getIdLong()
                && message.getComponentTree()
                .find(Button.class, button -> MusicCommandService.PANEL_PLAY_PAUSE.equals(button.getCustomId()))
                .isPresent();
    }

    public void refreshPanel(long guildId) {
        requestRefresh(guildId, RefreshReason.MANUAL);
    }

    public void requestRefresh(long guildId, RefreshReason reason) {
        boolean batchEvent = reason == RefreshReason.BATCH_PROGRESS || reason == RefreshReason.BATCH_COMPLETE;
        boolean deferBatch = batchEvent && owner.musicService().isPlaylistLoading(guildId);
        // A late entry callback after completion must also release dirty work. Multiple jobs
        // share the existing hasPending evidence; finishing one cannot flush the others.
        if (batchEvent) reason = deferBatch ? RefreshReason.BATCH_PROGRESS : RefreshReason.BATCH_COMPLETE;
        if (reason.highPriority() && !deferBatch) {
            // A queued progress update must not hold this guild's barrier ahead of /play.
            owner.backgroundRest().cancelPending("music-panel:" + guildId);
        }
        coordinator.requestRefresh(guildId, reason, deferBatch);
    }

    public void refreshPanelPeriodic(long guildId) {
        if (closed || stateStore.getPanelRef(guildId) == null || coordinator.hasScheduledWork(guildId)) return;
        long now = System.currentTimeMillis();
        long lastRefresh = stateStore.getLastRefreshAt(guildId);
        if (now - lastRefresh < panelPeriodicRefreshMs) return;
        JDA jda = owner.currentJda();
        Guild guild = jda == null ? null : jda.getGuildById(guildId);
        if (guild == null) {
            // A cache miss during an outage is not evidence that the bot left the guild.
            return;
        }
        if (isProgressActive(guild)) {
            requestRefresh(guildId, RefreshReason.PERIODIC_REFRESH);
        }
    }

    static boolean progressRefreshDue(boolean active, long lastSuccessMillis, long nowMillis, long intervalMillis) {
        return active && nowMillis - lastSuccessMillis >= intervalMillis;
    }

    public void refreshAllPanelsSafely() {
        coordinator.expireCooldowns();
        for (long guildId : stateStore.snapshotGuildIds()) {
            try {
                refreshPanelPeriodic(guildId);
            } catch (RuntimeException failure) {
                LOGGER.error("[NoRule] Music panel periodic refresh failed: guildId={}", guildId, failure);
            }
        }
    }

    private boolean isProgressActive(Guild guild) {
        return owner.musicService().getCurrentTitle(guild) != null
                && !owner.musicService().isPaused(guild)
                && !owner.musicService().isCurrentStream(guild)
                && guild.getAudioManager().getConnectedChannel() != null;
    }

    public CompletableFuture<Void> settingsChanged(long guildId) {
        modes.settingsChanged(guildId);
        JDA jda = owner.currentJda();
        Guild guild = jda == null ? null : jda.getGuildById(guildId);
        stateStore.invalidate(guildId);
        coordinator.clear(guildId); // Keeps the in-flight barrier until the old REST work and cleanup finish.
        playChannels.remove(guildId);
        if (guild == null) return CompletableFuture.completedFuture(null);
        owner.backgroundRest().cancelPending("music-panel:" + guildId);
        Operation operation = operation(guild, "settings");
        var old = stateStore.getPanelRef(guildId);
        lifecycleLog("MUSIC_PANEL_CHANNEL_CHANGED", guild, old, operation.selection().channel(), null, operation, "SETTINGS_UPDATED");
        if (old != null) lifecycleLog("MUSIC_PANEL_STATE_INVALIDATED", guild, old, operation.selection().channel(), null, operation, "SETTINGS_UPDATED");
        CompletableFuture<Void> result = operation.selection().modern()
                ? recoverPanel(guild, operation.selection().channel(), "settings")
                : CompletableFuture.completedFuture(null);
        settingsSyncs.put(guildId, new SettingsSync(operation.revision(), result));
        return result;
    }

    public CompletableFuture<Void> synchronizeSettings(Guild guild) {
        return synchronizeSettings(guild, modes.resolve(guild).channelId());
    }

    public CompletableFuture<Void> synchronizeSettings(Guild guild, Long expectedChannelId) {
        var mode = modes.resolve(guild);
        if (!Objects.equals(mode.channelId(), expectedChannelId)) return CompletableFuture.failedFuture(superseded(guild));
        SettingsSync sync = settingsSyncs.get(guild.getIdLong());
        CompletableFuture<Void> result = sync != null && sync.revision() == stateStore.revision(guild.getIdLong())
                ? sync.result() : mode.modern()
                ? recoverPanel(guild, mode.channel(), "settings") : CompletableFuture.completedFuture(null);
        return result.thenRun(() -> {
            var current = modes.resolve(guild);
            if (!Objects.equals(current.channelId(), expectedChannelId) || current.configured() != mode.configured()) throw superseded(guild);
        });
    }

    public void playQueued(Guild guild, GuildMessageChannel channel) {
        playQueued(guild, channel, modes.resolve(guild), error -> {});
    }

    public void playQueued(Guild guild, GuildMessageChannel channel, MusicPanelModeResolver.Selection mode, Consumer<String> onError) {
        playQueuedInChannel(guild, channel, mode, "play", onError);
    }

    public void playQueued(Guild guild, Long interactionChannelId, MusicPanelModeResolver.Selection mode,
                           String source, Consumer<String> onError) {
        enqueuePlay(guild, new PlayRequest(interactionChannelId, mode, source, onError, null));
    }

    public void validatePlayTarget(Guild guild, GuildMessageChannel channel, String source) {
        var mode = modes.resolve(guild);
        resolveTarget(guild, mode, mode, channel == null ? null : channel.getIdLong(), source, channel);
    }

    public void playQueuedInChannel(Guild guild, GuildMessageChannel channel, MusicPanelModeResolver.Selection mode,
                                    String source, Consumer<String> onError) {
        enqueuePlay(guild, new PlayRequest(channel == null ? null : channel.getIdLong(), mode, source, onError, channel));
    }

    private void enqueuePlay(Guild guild, PlayRequest play) {
        try {
            playChannels.merge(guild.getIdLong(), play, PlayRequest::coalesce);
            requestRefresh(guild.getIdLong(), RefreshReason.PLAY_ADDED);
        } catch (RuntimeException failure) {
            playChannels.remove(guild.getIdLong(), play);
            notifyPlayFailure(guild.getIdLong(), play, failure);
        }
    }

    static GuildMessageChannel cachedChannel(Guild guild, long id) {
        return MusicPanelTargetResolver.cached(guild, id);
    }

    private CompletableFuture<MusicPanelRefreshCoordinator.Update> prepareRefresh(long guildId, Set<RefreshReason> reasons) {
        PlayRequest play = reasons.contains(RefreshReason.PLAY_ADDED) ? playChannels.remove(guildId) : null;
        CompletableFuture<MusicPanelRefreshCoordinator.Update> result;
        try {
            result = prepareRefresh(guildId, reasons, play);
        } catch (RuntimeException failure) {
            result = CompletableFuture.failedFuture(failure);
        }
        return result.whenComplete((update, failure) -> {
            if (play != null && failure != null) {
                notifyPlayFailure(guildId, play, failure);
            }
        }).thenApply(update -> play == null || update == null ? update
                : new MusicPanelRefreshCoordinator.Update(update.channelId(), update.messageId(), update.snapshot(),
                        () -> sendPlayUpdate(guildId, play, update)));
    }

    private CompletableFuture<Void> sendPlayUpdate(long guildId, PlayRequest play, MusicPanelRefreshCoordinator.Update update) {
        CompletableFuture<Void> sent;
        try {
            sent = update.send().get();
        } catch (RuntimeException failure) {
            sent = CompletableFuture.failedFuture(failure);
        }
        return sent.whenComplete((ignored, failure) -> {
            if (failure != null) notifyPlayFailure(guildId, play, failure);
        });
    }

    private void notifyPlayFailure(long guildId, PlayRequest play, Throwable failure) {
        LOGGER.warn("Music panel after playback failed: guildId={} interactionChannelId={} source={} reason={} requestId={}",
                guildId, play.interactionChannelId(), play.source(), MusicPanelModeResolver.failureReason(failure), play.requestId());
        stateStore.recordDiagnosticError(guildId, MusicPanelModeResolver.failureReason(failure));
        for (var onError : play.errors()) {
            try {
                onError.accept(safeErrorMessage(failure));
            } catch (RuntimeException notificationFailure) {
                // One failed feedback must not hide another accepted playback's panel error.
                LOGGER.warn("Music panel error feedback failed: guildId={} source={}", guildId, play.source(), notificationFailure);
            }
        }
    }

    private GuildMessageChannel playbackTarget(Guild guild, MusicPanelModeResolver.Selection mode, PlayRequest play) {
        return playbackTarget(guild, mode, play, false);
    }

    private GuildMessageChannel playbackTarget(Guild guild, MusicPanelModeResolver.Selection mode, PlayRequest play, boolean revalidation) {
        return resolveTarget(guild, mode, play.mode(), play.interactionChannelId(), play.source(), play.interactionChannel(), play.requestId(), revalidation);
    }

    private GuildMessageChannel resolveTarget(Guild guild, MusicPanelModeResolver.Selection mode,
            MusicPanelModeResolver.Selection initial, Long interactionChannelId, String source) {
        return resolveTarget(guild, mode, initial, interactionChannelId, source, null);
    }

    private GuildMessageChannel resolveTarget(Guild guild, MusicPanelModeResolver.Selection mode,
            MusicPanelModeResolver.Selection initial, Long interactionChannelId, String source, GuildMessageChannel interaction) {
        return resolveTarget(guild, mode, initial, interactionChannelId, source, interaction, java.util.UUID.randomUUID().toString());
    }

    private GuildMessageChannel resolveTarget(Guild guild, MusicPanelModeResolver.Selection mode,
            MusicPanelModeResolver.Selection initial, Long interactionChannelId, String source, GuildMessageChannel interaction, String requestId) {
        return resolveTarget(guild, mode, initial, interactionChannelId, source, interaction, requestId, false);
    }

    private GuildMessageChannel resolveTarget(Guild guild, MusicPanelModeResolver.Selection mode,
            MusicPanelModeResolver.Selection initial, Long interactionChannelId, String source, GuildMessageChannel interaction,
            String requestId, boolean revalidation) {
        Long targetId = mode.modern() ? mode.channelId() : interactionChannelId;
        var resolved = MusicPanelTargetResolver.resolve(guild, targetId, mode.modern() ? mode.channel() : interaction);
        GuildMessageChannel target = resolved.channel();
        boolean thread = target instanceof ThreadChannel;
        Permission send = thread ? Permission.MESSAGE_SEND_IN_THREADS : Permission.MESSAGE_SEND;
        boolean view = target != null && guild.getSelfMember().hasPermission(target, Permission.VIEW_CHANNEL);
        boolean sendAllowed = target != null && guild.getSelfMember().hasPermission(target, send);
        boolean embed = target != null && guild.getSelfMember().hasPermission(target, Permission.MESSAGE_EMBED_LINKS);
        boolean talk = target != null && (!(target instanceof ThreadChannel) || target.canTalk());
        String reason = resolved.reason();
        var diagnostic = new TargetDiagnostic(targetId, reason, resolved.missingPermissions());
        var previous = targetDiagnostics.put(guild.getIdLong(), diagnostic);
        boolean repeatedPermission = !diagnostic.permissions().isEmpty() && diagnostic.equals(previous);
        if (resolved.available() && previous != null && Objects.equals(previous.channelId(), targetId)
                && !previous.permissions().isEmpty()) {
            LOGGER.info("[MusicPanel] event=PERMISSION_RESTORED guildId={} channelId={} configuredMode={} effectiveMode={}",
                    guild.getIdLong(), targetId, mode.configured(), mode.effective());
        }
        LOGGER.atLevel(resolved.available() || repeatedPermission ? org.slf4j.event.Level.DEBUG : org.slf4j.event.Level.WARN)
                .log("event={} guildId={} configuredMode={} effectiveMode={} configuredChannelId={} selectionChannelId={} "
                        + "interactionChannelId={} finalTargetChannelId={} selectionReason={} reason={} source={} "
                        + "channelType={} cacheHit={} interactionFallback={} isThread={} viewAllowed={} sendAllowed={} embedAllowed={} canTalk={} requestId={} permission={}",
                resolved.available() ? (revalidation ? "MUSIC_PANEL_TARGET_REVALIDATED" : "MUSIC_PANEL_TARGET_RESOLVED")
                        : "MUSIC_PANEL_TARGET_RESOLUTION_FAILED",
                guild.getIdLong(), mode.configured(), mode.effective(), mode.channelId(), initial.channelId(),
                interactionChannelId, targetId, mode.reason(), reason, source,
                resolved.type() == null ? "UNKNOWN" : resolved.type(), resolved.cacheHit(), target != null && !resolved.cacheHit(),
                thread, target == null ? null : view, target == null ? null : sendAllowed,
                target == null ? null : embed, target == null ? null : talk, requestId, String.join(",", diagnostic.permissions()));
        if (!"AVAILABLE".equals(reason)) {
            if (target != null) requireUsable(guild, target);
            throw new IllegalStateException(owner.musicText(owner.lang(guild.getIdLong()), "panel_target_unavailable"));
        }
        return target;
    }

    private CompletableFuture<MusicPanelRefreshCoordinator.Update> prepareRefresh(long guildId, Set<RefreshReason> reasons, PlayRequest play) {
        JDA jda = owner.currentJda();
        Guild guild = jda == null ? null : jda.getGuildById(guildId);
        if (guild == null || closed) {
            playChannels.remove(guildId);
            if (play != null) {
                LOGGER.warn("Music panel target unavailable: guildId={} interactionChannelId={} source={} reason={}",
                        guildId, play.interactionChannelId(), play.source(), guild == null ? "GUILD_UNAVAILABLE" : "RUNTIME_CLOSED");
                return CompletableFuture.failedFuture(new IllegalStateException(
                        owner.musicText(owner.lang(guildId), "panel_target_unavailable")));
            }
            return CompletableFuture.completedFuture(null);
        }
        boolean periodicOnly = reasons.stream().noneMatch(RefreshReason::highPriority);
        var mode = periodicOnly ? modes.resolveLocal(guild) : modes.resolve(guild);
        // Channel access can recover while the search/load callback is pending;
        // the resolver remains authoritative for the current effective mode.
        if (play != null && (play.mode().configured() != mode.configured()
                || !Objects.equals(play.mode().channelId(), mode.channelId()))) {
            // A late /play completion from an earlier configuration may refresh the
            // current panel, but must never delete or migrate its replacement.
            if (stateStore.getPanelRef(guildId) != null) play = null;
        }
        MusicPanelStateStore.PanelRef ref = stateStore.getPanelRef(guildId);
        GuildMessageChannel playTarget = play == null ? null : playbackTarget(guild, mode, play);
        if (!mode.modern() && play != null) {
            return replaceManagedPanel(guild, playTarget, true, operation(guild, play.source(), play.requestId()), play);
        }
        // Maintenance only restores a known fallback after cache evidence confirms MODERN access.
        if (periodicOnly && mode.modern() && (ref == null || !Objects.equals(ref.channelId, mode.channelId()))
                && !stateStore.isTransientPanel(guildId)) {
            return CompletableFuture.completedFuture(null);
        }
        if (mode.modern() && (ref == null || !Objects.equals(ref.channelId, mode.channelId()))) {
            return play == null ? replaceManagedPanel(guild, mode.channel(), false)
                    : replaceManagedPanel(guild, playTarget, false, operation(guild, play.source(), play.requestId()), play);
        }
        // Legacy state changes may edit an existing panel, but never create one.
        if (ref == null || mode.fallback() && Objects.equals(mode.channelId(), ref.channelId)) {
            return CompletableFuture.completedFuture(null);
        }
        if (periodicOnly && !progressRefreshDue(isProgressActive(guild), stateStore.getLastRefreshAt(guildId),
                System.currentTimeMillis(), panelPeriodicRefreshMs)) {
            return CompletableFuture.completedFuture(null);
        }
        GuildMessageChannel channel = mode.modern() && Objects.equals(mode.channelId(), ref.channelId)
                ? mode.channel() : cachedChannel(guild, ref.channelId);
        if (channel == null) {
            logOperationalFailure(guildId, ref.channelId, ref.messageId, "CHANNEL_NOT_CACHED", null);
            return CompletableFuture.completedFuture(null);
        }
        Permission missingPermission = missingRefreshPermission(guild, channel);
        if (missingPermission != null) {
            logOperationalFailure(guildId, ref.channelId, ref.messageId, "MISSING_PERMISSION", missingPermission);
            return CompletableFuture.completedFuture(null);
        }
        boolean backgroundOnly = reasons.stream().noneMatch(RefreshReason::highPriority);
        // Background admission holds only a dirty request, never an obsolete rendered embed.
        MusicPanelSnapshot snapshot = backgroundOnly ? null : render(guild, owner.lang(guildId));
        return CompletableFuture.completedFuture(new MusicPanelRefreshCoordinator.Update(
                ref.channelId, ref.messageId, snapshot, () -> backgroundOnly
                        ? owner.backgroundRest().submit("music-panel:" + guildId,
                                () -> sendLatestBackground(guild, channel, ref, reasons))
                        : sendUpdate(guildId, channel, ref, snapshot, false, reasons)));
    }

    private CompletableFuture<Void> sendLatestBackground(Guild guild, GuildMessageChannel channel,
            MusicPanelStateStore.PanelRef ref, Set<RefreshReason> reasons) {
        long guildId = guild.getIdLong();
        if (closed || !stateStore.isActivePanel(guildId, ref.channelId, ref.messageId)
                || (reasons.stream().noneMatch(RefreshReason::highPriority) && !isProgressActive(guild))) {
            // Invalidate the queued payload; it was never delivered to Discord.
            coordinator.discardPrepared(guildId);
            return CompletableFuture.completedFuture(null);
        }
        // Admission may have waited for a shared/global cooldown. Never send the queued snapshot.
        MusicPanelSnapshot latest = render(guild, owner.lang(guildId));
        var delivered = new MusicPanelRefreshCoordinator.Update(ref.channelId, ref.messageId, latest, null);
        if (coordinator.sameContent(guildId, delivered)) {
            coordinator.recordUnchanged(guildId);
            // A frozen position needs no further render until the next progress interval.
            stateStore.markRefreshed(guildId, ref, System.currentTimeMillis());
            coordinator.recordCreated(guildId, delivered);
            return CompletableFuture.completedFuture(null);
        }
        return sendUpdate(guildId, channel, ref, latest, true, reasons).thenRun(() -> {
            if (stateStore.isActivePanel(guildId, ref.channelId, ref.messageId)) {
                coordinator.recordCreated(guildId, delivered);
            }
        });
    }

    private CompletableFuture<MusicPanelRefreshCoordinator.Update> replaceManagedPanel(Guild guild, GuildMessageChannel target, boolean legacy) {
        return replaceManagedPanel(guild, target, legacy, operation(guild, legacy ? "play" : "background"));
    }

    private CompletableFuture<MusicPanelRefreshCoordinator.Update> replaceManagedPanel(Guild guild, GuildMessageChannel target,
            boolean legacy, Operation operation) {
        return replaceManagedPanel(guild, target, legacy, operation, null);
    }

    private CompletableFuture<MusicPanelRefreshCoordinator.Update> replaceManagedPanel(Guild guild, GuildMessageChannel target,
            boolean legacy, Operation operation, PlayRequest play) {
        requireCurrent(guild, operation);
        requireUsable(guild, target);
        if (operation.selection().modern() && stateStore.retainedModernPanel(guild.getIdLong(), target.getIdLong()) != null
                && !guild.getSelfMember().hasPermission(target, Permission.MESSAGE_HISTORY)) {
            return CompletableFuture.failedFuture(missingHistoryPermission(guild.getIdLong()));
        }
        if (operation.selection().fallback()) stateStore.retainModernPanel(guild.getIdLong(), operation.selection().channelId());
        MusicPanelStateStore.PanelRef old = stateStore.getPanelRef(guild.getIdLong());
        coordinator.submitted(guild.getIdLong());
        return releasePanelForReplacement(guild, old, modes, target, () -> current(guild, operation)).thenCompose(deleted -> {
            requireCurrent(guild, operation);
            if (closed || !deleted) {
                return closed ? CompletableFuture.completedFuture(null) : CompletableFuture.failedFuture(
                        new IllegalStateException("Could not remove the previous managed music panel"));
            }
            // Recheck settings after asynchronous deletion: a switch must not create at a stale destination.
            var current = modes.resolve(guild);
            if (!current.modern() && !legacy) {
                return CompletableFuture.completedFuture(null);
            }
            GuildMessageChannel destination = play == null ? resolveTarget(guild, current, operation.selection(),
                    target == null ? null : Long.valueOf(target.getIdLong()), operation.source(), target, operation.requestId(), true)
                    : playbackTarget(guild, current, play, true);
            CompletableFuture<MusicPanelStateStore.PanelRef> created = new CompletableFuture<>();
            if (old != null && !(current.fallback() && Objects.equals(current.channelId(), old.channelId))) {
                invalidateReference(guild, old, operation, "REPLACED");
            }
            if (current.modern() && (old == null || old.channelId != destination.getIdLong())) {
                var retained = stateStore.retainedModernPanel(guild.getIdLong(), destination.getIdLong());
                if (retained != null) {
                    return restoreRetainedPanel(guild, destination, retained, operation);
                }
                resolveOrCreatePanel(guild, destination, owner.lang(guild.getIdLong()), created, operation);
            } else {
                sendNewPanel(guild, destination, owner.lang(guild.getIdLong()), created, operation);
            }
            return created.thenApply(ref -> {
                if (legacy && !current.modern()) {
                    modes.log("MUSIC_PANEL_LEGACY_RECREATED", guild, ref.channelId, ref.messageId, "PLAY_ADDED");
                }
                return recoveryUpdate(guild, destination, ref, operation);
            });
        });
    }

    private IllegalStateException missingHistoryPermission(long guildId) {
        String lang = owner.lang(guildId);
        return new IllegalStateException(owner.i18nService().t(lang, "general.missing_permissions",
                Map.of("permissions", owner.musicText(lang, "panel_permission_MESSAGE_HISTORY"))));
    }

    static CompletableFuture<Boolean> releasePanelForReplacement(Guild guild, MusicPanelStateStore.PanelRef old,
                                                                 MusicPanelModeResolver modes) {
        return releasePanelForReplacement(guild, old, modes, null);
    }

    private static CompletableFuture<Boolean> releasePanelForReplacement(Guild guild, MusicPanelStateStore.PanelRef old,
            MusicPanelModeResolver modes, GuildMessageChannel interactionTarget) {
        return releasePanelForReplacement(guild, old, modes, interactionTarget, () -> true);
    }

    private static CompletableFuture<Boolean> releasePanelForReplacement(Guild guild, MusicPanelStateStore.PanelRef old,
            MusicPanelModeResolver modes, GuildMessageChannel interactionTarget, java.util.function.BooleanSupplier currentOperation) {
        var current = modes.resolve(guild);
        GuildMessageChannel oldChannel = old == null ? null : cachedChannel(guild, old.channelId);
        // The retained interaction may be ahead of the guild cache. It only resolves its own binding.
        if (oldChannel == null && old != null && interactionTarget != null
                && old.channelId == interactionTarget.getIdLong()) oldChannel = interactionTarget;
        // An unavailable binding cannot veto a new destination. Keep the configured
        // MODERN panel intact during fallback so it can be used again after recovery.
        if (old == null || oldChannel == null
                || current.fallback() && Objects.equals(current.channelId(), old.channelId)) {
            return CompletableFuture.completedFuture(true);
        }
        return deleteManagedPanel(guild, old, modes, oldChannel, currentOperation);
    }

    static CompletableFuture<Boolean> deleteManagedPanel(Guild guild, MusicPanelStateStore.PanelRef ref, MusicPanelModeResolver modes) {
        if (ref == null) {
            return CompletableFuture.completedFuture(true);
        }
        return deleteManagedPanel(guild, ref, modes, cachedChannel(guild, ref.channelId));
    }

    private static CompletableFuture<Boolean> deleteManagedPanel(Guild guild, MusicPanelStateStore.PanelRef ref,
            MusicPanelModeResolver modes, GuildMessageChannel channel) {
        return deleteManagedPanel(guild, ref, modes, channel, () -> true);
    }

    private static CompletableFuture<Boolean> deleteManagedPanel(Guild guild, MusicPanelStateStore.PanelRef ref,
            MusicPanelModeResolver modes, GuildMessageChannel channel, java.util.function.BooleanSupplier currentOperation) {
        if (channel == null) {
            modes.log("MUSIC_PANEL_DELETE_FAILED", guild, ref.channelId, ref.messageId, "CHANNEL_NOT_CACHED");
            return CompletableFuture.completedFuture(false);
        }
        if (!guild.getSelfMember().hasPermission(channel, Permission.VIEW_CHANNEL, Permission.MESSAGE_HISTORY)) {
            modes.log("MUSIC_PANEL_DELETE_FAILED", guild, ref.channelId, ref.messageId, "MISSING_VERIFY_PERMISSION");
            return CompletableFuture.completedFuture(false);
        }
        try {
            // A persisted ID alone never authorizes deleting another user's message.
            return DiscordRateLimitInterceptor.track(
                    channel.retrieveMessageById(ref.messageId), "MUSIC_PANEL_DELETE_VERIFY", false, false,
                    "GET", "/channels/" + ref.channelId + "/messages/" + ref.messageId).submit().thenCompose(message -> {
                if (!currentOperation.getAsBoolean()) return CompletableFuture.completedFuture(false);
                if (!isMusicPanelMessage(guild, message)) {
                    modes.log("MUSIC_PANEL_DELETE_FAILED", guild, ref.channelId, ref.messageId, "NOT_MANAGED_PANEL");
                    return CompletableFuture.completedFuture(false);
                }
                return DiscordRateLimitInterceptor.track(
                        message.delete(), "MUSIC_PANEL_DELETE", false, false,
                        "DELETE", "/channels/" + ref.channelId + "/messages/" + ref.messageId).submit().thenApply(ignored -> true);
            }).handle((deleted, failure) -> {
                reportDeletedChannel(guild, ref.channelId, failure, modes);
                if (failure != null && !isUnknownMessage(failure) && !hasResponse(failure, ErrorResponse.UNKNOWN_CHANNEL)) {
                    modes.log("MUSIC_PANEL_DELETE_FAILED", guild, ref.channelId, ref.messageId,
                            MusicPanelModeResolver.failureReason(failure));
                }
                return failure == null ? deleted : isUnknownMessage(failure) || hasResponse(failure, ErrorResponse.UNKNOWN_CHANNEL);
            });
        } catch (RuntimeException failure) {
            reportDeletedChannel(guild, ref.channelId, failure, modes);
            modes.log("MUSIC_PANEL_DELETE_FAILED", guild, ref.channelId, ref.messageId,
                    MusicPanelModeResolver.failureReason(failure));
            return CompletableFuture.completedFuture(isUnknownMessage(failure) || hasResponse(failure, ErrorResponse.UNKNOWN_CHANNEL));
        }
    }

    private MusicPanelSnapshot render(Guild guild, String lang) {
        return new MusicPanelSnapshot(panelRenderer.panelEmbed(guild, lang).build(),
                panelRenderer.panelRows(lang, guild.getIdLong()));
    }

    private CompletableFuture<Void> sendUpdate(long guildId, GuildMessageChannel channel,
                                               MusicPanelStateStore.PanelRef ref, MusicPanelSnapshot snapshot) {
        return sendUpdate(guildId, channel, ref, snapshot, false, Set.of(RefreshReason.MANUAL));
    }

    private CompletableFuture<Void> sendUpdate(long guildId, GuildMessageChannel channel,
            MusicPanelStateStore.PanelRef ref, MusicPanelSnapshot snapshot, boolean background, Set<RefreshReason> reasons) {
        CompletableFuture<Void> result = new CompletableFuture<>();
        JDA jda = owner.currentJda();
        Guild guild = jda == null ? null : jda.getGuildById(guildId);
        if (guild == null || !stateStore.isActivePanel(guildId, ref.channelId, ref.messageId)) {
            return CompletableFuture.failedFuture(new IllegalStateException("Music panel operation is stale"));
        }
        Operation operation = operation(guild, background ? "background" : "music-panel");
        try {
            var action = DiscordRateLimitInterceptor.track(
                    edits.create(channel, ref.messageId, snapshot, background,
                            () -> "guildId=" + guildId + " refreshReason=" + reasons
                                    + " priority=" + (background ? "BACKGROUND" : "USER")
                                    + " requestId=" + operation.requestId() + " " + coordinator.diagnostics(guildId)),
                    "MUSIC_PANEL_REFRESH", background, false,
                    "PATCH", "/channels/" + ref.channelId + "/messages/" + ref.messageId,
                    () -> "candidateGuildId=" + guildId + " candidateRefreshReason=" + reasons
                            + " " + coordinator.diagnostics(guildId)
                                    .replace("pendingRefresh=", "candidatePendingRefresh=")
                                    .replace("inFlight=", "candidateInFlight=")
                                    .replace("coalescedCount=", "candidateCoalescedCount="));
            // JDA checks the deadline before dispatch/retry. Only its terminal callback releases the flight.
            action.timeout(background ? PROGRESS_TIMEOUT_SECONDS : FOREGROUND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            DiscordRateLimitInterceptor.identifyPanelEdit(action, operation.requestId());
            coordinator.patchSubmitted(guildId, ref.channelId, ref.messageId, operation.requestId());
            action.queue(success -> {
                        if (current(guild, operation) && stateStore.isActivePanel(guildId, ref.channelId, ref.messageId)) {
                            stateStore.markRefreshed(guildId, ref, System.currentTimeMillis());
                            failurePolicy.clearChannel(guildId, ref.channelId);
                        }
                        result.complete(null);
                    }, failure -> {
                        JDA currentJda = owner.currentJda();
                        Guild currentGuild = currentJda == null ? null : currentJda.getGuildById(guildId);
                        var mode = currentGuild == null ? null : modes.resolveLocal(currentGuild);
                        if (currentGuild == null || !current(currentGuild, operation)) {
                            reportDeletedChannel(guild, ref.channelId, failure, modes);
                            result.completeExceptionally(superseded(guild));
                            return;
                        }
                        if (isUnknownMessage(failure) && stateStore.isActivePanel(guildId, ref.channelId, ref.messageId)
                                && !background && mode != null && mode.modern() && Objects.equals(mode.channelId(), channel.getIdLong())) {
                            invalidateReference(currentGuild, ref, operation, "UNKNOWN_MESSAGE");
                            createPanelInChannel(currentGuild, channel, operation).whenComplete((created, createFailure) -> {
                                if (createFailure == null) {
                                    result.complete(null);
                                } else {
                                    result.completeExceptionally(createFailure);
                                }
                            });
                            return;
                        }
                        if (isUnknownMessage(failure)) {
                            clearPanel(guildId, ref.channelId, ref.messageId);
                            result.completeExceptionally(failure);
                            return;
                        }
                        handlePanelFailure(guildId, ref.channelId, ref.messageId, failure, true);
                        result.completeExceptionally(failure instanceof TimeoutException
                                ? new TimeoutException(owner.musicText(owner.lang(guildId), "panel_update_timeout"))
                                : failure);
                    });
        } catch (RuntimeException failure) {
            handlePanelFailure(guildId, ref.channelId, ref.messageId, failure, true);
            result.completeExceptionally(failure);
        }
        return result;
    }

    public void clearPanel(long guildId) {
        owner.backgroundRest().cancelPending("music-panel:" + guildId);
        playChannels.remove(guildId);
        settingsSyncs.remove(guildId);
        stateStore.forgetGuild(guildId);
        modes.forget(guildId);
        targetDiagnostics.remove(guildId);
        coordinator.clear(guildId);
    }

    public void clearPanel(long guildId, long channelId, long messageId) {
        if (stateStore.referencesMessage(guildId, channelId, messageId)) {
            scheduleDeletion(guildId, channelId, messageId, 0);
        }
    }

    public void channelDeleted(long guildId, long channelId) {
        scheduleDeletion(guildId, channelId, null, 0);
    }

    private void scheduleDeletion(long guildId, long channelId, Long messageId, int attempt) {
        if (closed) return;
        try {
            owner.scheduler().schedule(() -> {
                if (closed) return;
                // A Delete event can be the echo of our own verified replacement.
                // Let that operation finish, then match the exact persisted message again.
                if (messageId != null) {
                    if (!stateStore.referencesMessage(guildId, channelId, messageId)) return;
                    var flight = coordinator.flightFinished(guildId);
                    if (flight != null) {
                        flight.thenRun(() -> scheduleDeletion(guildId, channelId, messageId, attempt));
                        return;
                    }
                }
                try {
                    // Delete the conditional binding first. If saving settings fails, the same
                    // confirmed channel can be retried without touching a replacement binding.
                    var removed = stateStore.forgetDeleted(guildId, channelId, messageId);
                    if (removed != null) coordinator.recordRemoved(guildId, removed.channelId, removed.messageId);
                    if (messageId == null) {
                        if (owner.settingsService().clearDeletedMusicChannel(guildId, channelId)) {
                            modes.markDeletedSettingCleared(guildId);
                            LOGGER.info("[MusicPanel] event=MUSIC_PANEL_DELETED_CHANNEL_CLEARED guildId={} channelId={}",
                                    guildId, channelId);
                        }
                    } else if (removed != null) {
                        JDA jda = owner.currentJda();
                        Guild guild = jda == null ? null : jda.getGuildById(guildId);
                        if (guild != null && modes.inspect(guild).modern()) requestRefresh(guildId, RefreshReason.RECOVERY);
                    }
                } catch (RuntimeException failure) {
                    LOGGER.warn("[MusicPanel] event=MUSIC_PANEL_DELETION_CLEANUP_FAILED guildId={} channelId={} messageId={} attempt={}",
                            guildId, channelId, messageId, attempt + 1, failure);
                    if (attempt < 2) scheduleDeletion(guildId, channelId, messageId, attempt + 1);
                }
            }, attempt, java.util.concurrent.TimeUnit.SECONDS);
        } catch (java.util.concurrent.RejectedExecutionException unavailable) {
            if (!closed) LOGGER.warn("Music panel deletion cleanup scheduler unavailable: guildId={}", guildId);
        }
    }

    public record Diagnostics(MusicPanelModeResolver.Selection mode, MusicPanelStateStore.PanelRef panel,
                              long refreshedAt, boolean pending, MusicDiagnostics.Error error) {}
    public void observePanelRateLimit(DiscordRateLimitInterceptor.RateLimit limit) {
        Long guildId = coordinator.observeRateLimit(limit);
        if (guildId != null) stateStore.recordDiagnosticError(guildId, "PANEL_ROUTE_429");
    }

    public Diagnostics diagnostics(Guild guild) {
        return new Diagnostics(modes.inspect(guild), stateStore.getPanelRef(guild.getIdLong()),
                stateStore.getLastRefreshAt(guild.getIdLong()), coordinator.hasPending(guild.getIdLong()),
                stateStore.diagnosticError(guild.getIdLong()));
    }

    public void close() {
        closed = true;
        if (modes != null) modes.close();
        coordinator.close();
        settingsSyncs.clear();
        playChannels.clear();
        targetDiagnostics.clear();
    }

    private Permission missingRefreshPermission(Guild guild, GuildMessageChannel channel) {
        return failurePolicy.firstMissingPermission(
                permission -> guild.getSelfMember().hasPermission(channel, permission == Permission.MESSAGE_SEND
                        ? MusicPanelModeResolver.sendPermission(channel) : permission)
        );
    }

    private void handlePanelFailure(long guildId,
                                       long channelId,
                                       long messageId,
                                       Throwable failure,
                                       boolean clearStaleState) {
        PanelRefreshFailurePolicy.PanelFailure classified = failurePolicy.classify(failure);
        Throwable diagnosticFailure = failure;
        while (diagnosticFailure.getCause() != null && diagnosticFailure.getCause() != diagnosticFailure) diagnosticFailure = diagnosticFailure.getCause();
        boolean limited = diagnosticFailure instanceof RateLimitedException
                || diagnosticFailure instanceof ErrorResponseException response && response.getResponse() != null && response.getResponse().isRateLimit();
        stateStore.recordDiagnosticError(guildId, limited ? "DISCORD_API_429" : classified.reason());
        if (classified.disposition() == PanelRefreshFailurePolicy.FailureDisposition.UNEXPECTED) {
            LOGGER.error(
                    "[NoRule] Music panel refresh failed unexpectedly: guildId={} channelId={} messageId={}",
                    guildId,
                    channelId,
                    messageId,
                    failure
            );
            return;
        }

        logOperationalFailure(guildId, channelId, messageId, classified.reason(), classified.permission());
        if (hasResponse(failure, ErrorResponse.UNKNOWN_CHANNEL)) {
            channelDeleted(guildId, channelId);
        } else if (clearStaleState && isUnknownMessage(failure)) {
            clearPanel(guildId, channelId, messageId);
        }
        if (clearStaleState && classified.disposition() == PanelRefreshFailurePolicy.FailureDisposition.CLEAR_STATE) {
            clearPanel(guildId, channelId, messageId);
        }
    }

    private void logOperationalFailure(long guildId,
                                       long channelId,
                                       long messageId,
                                       String reason,
                                       Permission permission) {
        if (!failurePolicy.shouldLog(guildId, channelId, messageId, reason, System.currentTimeMillis())) {
            return;
        }
        if (permission != null) {
            LOGGER.warn(
                    "[NoRule] Music panel refresh skipped: guildId={} channelId={} messageId={} reason={} permission={}",
                    guildId,
                    channelId,
                    messageId,
                    reason,
                    permission
            );
            return;
        }
        LOGGER.warn(
                "[NoRule] Music panel refresh skipped: guildId={} channelId={} messageId={} reason={}",
                guildId,
                channelId,
                messageId,
                reason
        );
    }

    private String safeErrorMessage(Throwable failure) {
        while (failure.getCause() != null && failure.getCause() != failure) {
            failure = failure.getCause();
        }
        return failure.getMessage() == null ? "unknown error" : failure.getMessage();
    }
}
