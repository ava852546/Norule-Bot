package com.norule.musicbot.discord.bot.gateway.command.music;

import com.norule.musicbot.discord.bot.app.MusicCommandService;
import com.norule.musicbot.domain.music.MusicCommandChannelProvisioning;
import com.norule.musicbot.service.music.MusicCommandChannelProvisioningService;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;

public final class MusicCommandChannelProvisioner {
    public static final String DEFAULT_CHANNEL_NAME = "norule-music";
    public static final long STARTUP_INTERVAL_MS = 1_000L;

    private static final Logger LOGGER = LoggerFactory.getLogger(MusicCommandChannelProvisioner.class);

    private final ChannelState channelState;
    private final ScheduledExecutorService scheduler;
    private final long startupIntervalMs;
    private final MusicCommandChannelProvisioningService provisioningState;

    public MusicCommandChannelProvisioner(MusicCommandService owner, ScheduledExecutorService scheduler,
                                         MusicCommandChannelProvisioningService provisioningState) {
        this(new OwnerChannelState(owner), scheduler, STARTUP_INTERVAL_MS, provisioningState);
    }

    MusicCommandChannelProvisioner(ChannelState channelState,
                                   ScheduledExecutorService scheduler,
                                   long startupIntervalMs,
                                   MusicCommandChannelProvisioningService provisioningState) {
        if (channelState == null) {
            throw new IllegalArgumentException("channelState cannot be null");
        }
        if (scheduler == null) {
            throw new IllegalArgumentException("scheduler cannot be null");
        }
        if (startupIntervalMs < 0L) {
            throw new IllegalArgumentException("startupIntervalMs cannot be negative");
        }
        this.channelState = channelState;
        this.scheduler = scheduler;
        this.startupIntervalMs = startupIntervalMs;
        this.provisioningState = Objects.requireNonNull(provisioningState);
    }

    public void queueStartupProvisioning(List<Guild> guilds,
                                         BiConsumer<Guild, TextChannel> onProvisioned) {
        EnumMap<QueueResult, Integer> counts = new EnumMap<>(QueueResult.class);
        int checked = 0;
        long delayMs = 0L;
        if (guilds != null) {
            for (Guild guild : guilds) {
                if (guild == null) {
                    continue;
                }
                checked++;
                QueueResult result = queueProvisioning(guild, delayMs, onProvisioned);
                counts.merge(result, 1, Integer::sum);
                if (result == QueueResult.QUEUED) {
                    delayMs += startupIntervalMs;
                }
            }
        }
        int historicalSuccess = counts.getOrDefault(QueueResult.SKIPPED_SUCCESS, 0);
        int historicalFailure = counts.getOrDefault(QueueResult.SKIPPED_FAILED, 0);
        int skipped = historicalSuccess + historicalFailure + counts.getOrDefault(QueueResult.SKIPPED, 0);
        int attempted = counts.getOrDefault(QueueResult.QUEUED, 0) + counts.getOrDefault(QueueResult.REJECTED, 0);
        LOGGER.info("Music command channel provisioning startup summary: checked={} skipped={} historicalSuccess={} historicalFailure={} attempted={} errors={}",
                checked, skipped, historicalSuccess, historicalFailure, attempted,
                counts.getOrDefault(QueueResult.ERROR, 0));
    }

    public boolean queueProvisioning(Guild guild, BiConsumer<Guild, TextChannel> onProvisioned) {
        return queueProvisioning(guild, 0L, onProvisioned) == QueueResult.QUEUED;
    }

    public boolean queueGuildJoinProvisioning(Guild guild,
                                               BiConsumer<Guild, TextChannel> onProvisioned) {
        return queueProvisioning(guild, startupIntervalMs, onProvisioned) == QueueResult.QUEUED;
    }

    public CompletableFuture<TextChannel> ensureCommandChannel(Guild guild) {
        return ensureCommandChannel(guild, false);
    }

    public CompletableFuture<TextChannel> reconfigureCommandChannel(Guild guild) {
        return ensureCommandChannel(guild, true);
    }

    private CompletableFuture<TextChannel> ensureCommandChannel(Guild guild, boolean reconfigure) {
        if (guild == null) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("guild cannot be null"));
        }

        try {
            long guildId = guild.getIdLong();
            Long expectedChannel = channelState.configuredChannelId(guildId);
            if (expectedChannel != null) {
                TextChannel configured = configuredChannel(guild, expectedChannel);
                if (configured != null && channelState.bindIfCurrent(guildId, expectedChannel, configured.getIdLong())) {
                    return CompletableFuture.completedFuture(configured);
                }
                return CompletableFuture.failedFuture(new IllegalStateException(
                        MusicCommandChannelProvisioningService.CONFIGURED_CHANNEL_UNAVAILABLE));
            }
            MusicCommandChannelProvisioning attempt;
            if (reconfigure) {
                boolean reusable = reusableChannel(guild) != null;
                Permission missing = reusable ? null : missingCreationPermission(guild);
                if (missing != null) return CompletableFuture.failedFuture(new MissingPermissionException(missing));
                attempt = provisioningState.tryReconfigure(guildId,
                        channelState.configuredChannelId(guildId) != null, reusable);
            } else {
                attempt = provisioningState.tryStart(guild.getIdLong());
            }
            return attempt == null
                    ? CompletableFuture.failedFuture(new AlreadyAttemptedException())
                    : executeProvisioning(guild, attempt);
        } catch (RuntimeException failure) {
            return CompletableFuture.failedFuture(failure);
        }
    }

    public boolean adoptCommandChannel(Guild guild, TextChannel channel) {
        if (guild == null || channel == null || !canUseForMusicPanel(guild, channel)) {
            return false;
        }
        rememberChannel(guild, channel);
        return true;
    }

    public void logProvisioningFailure(Guild guild, Throwable failure) {
        if (guild == null || failure == null) {
            return;
        }
        Throwable cause = rootCause(failure);
        if (cause instanceof AlreadyAttemptedException) {
            return;
        }
        LOGGER.warn(
                "Music command channel resolution failed: guildId={} reason={}",
                guild.getIdLong(),
                safeErrorMessage(cause)
        );
    }

    private QueueResult queueProvisioning(Guild guild,
                                      long delayMs,
                                      BiConsumer<Guild, TextChannel> onProvisioned) {
        if (guild == null) {
            return QueueResult.SKIPPED;
        }
        long guildId = guild.getIdLong();
        MusicCommandChannelProvisioning attempt;
        try {
            var result = provisioningState.tryStartWithResult(guildId);
            attempt = result.attempt();
            if (attempt == null) {
                return switch (result.previousStatus()) {
                    case SUCCESS -> QueueResult.SKIPPED_SUCCESS;
                    case FAILED -> QueueResult.SKIPPED_FAILED;
                    case ATTEMPTING -> QueueResult.SKIPPED;
                };
            }
        } catch (RuntimeException failure) {
            // Fail closed: Discord must not be called without a durable claim.
            logProvisioningFailure(guild, failure);
            return QueueResult.ERROR;
        }

        try {
            scheduler.schedule(
                    () -> runQueuedProvisioning(guild, attempt, onProvisioned),
                    delayMs,
                    TimeUnit.MILLISECONDS
            );
            LOGGER.debug(
                    "[NoRule] Music command channel provisioning queued: guildId={} delaySeconds={}",
                    guildId,
                    delayMs / 1_000.0d
            );
            return QueueResult.QUEUED;
        } catch (RejectedExecutionException failure) {
            provisioningState.fail(attempt, failure);
            return QueueResult.REJECTED;
        }
    }

    private enum QueueResult {
        QUEUED, REJECTED, SKIPPED_SUCCESS, SKIPPED_FAILED, SKIPPED, ERROR
    }

    private void runQueuedProvisioning(Guild scheduledGuild,
                                       MusicCommandChannelProvisioning attempt,
                                       BiConsumer<Guild, TextChannel> onProvisioned) {
        long guildId = scheduledGuild.getIdLong();
        try {
            if (!provisioningState.isAttempting(attempt)) {
                return;
            }
            Guild currentGuild = scheduledGuild.getJDA().getGuildById(guildId);
            if (currentGuild == null) {
                provisioningState.fail(attempt, new IllegalStateException("Guild is no longer available"));
                return;
            }

            executeProvisioning(currentGuild, attempt).thenAccept(channel -> {
                if (channel != null && onProvisioned != null) {
                    onProvisioned.accept(currentGuild, channel);
                }
            }).exceptionally(failure -> {
                logProvisioningFailure(currentGuild, failure);
                return null;
            });
        } catch (RuntimeException failure) {
            provisioningState.fail(attempt, failure);
        }
    }

    public void guildLeft(long guildId) {
        provisioningState.guildLeft(guildId);
    }

    private CompletableFuture<TextChannel> executeProvisioning(Guild guild,
                                                               MusicCommandChannelProvisioning attempt) {
        Long expectedChannel = channelState.configuredChannelId(guild.getIdLong());
        CompletableFuture<TextChannel> creation;
        try {
            if (!provisioningState.isAttempting(attempt)) {
                return CompletableFuture.failedFuture(new AlreadyAttemptedException());
            }
            TextChannel configured = configuredChannel(guild, expectedChannel);
            if (configured != null) {
                creation = CompletableFuture.completedFuture(configured);
            } else if (expectedChannel != null) {
                creation = CompletableFuture.failedFuture(new IllegalStateException(
                        MusicCommandChannelProvisioningService.CONFIGURED_CHANNEL_UNAVAILABLE));
            } else {
                creation = startProvisioning(guild);
            }
        } catch (RuntimeException failure) {
            creation = CompletableFuture.failedFuture(creationFailure(failure));
        }
        return creation.thenApply(channel -> {
            // A callback from an earlier membership must not affect a new attempt.
            if (!provisioningState.isAttempting(attempt)) {
                throw new AlreadyAttemptedException();
            }
            Permission missing = missingPanelPermission(guild, channel);
            if (missing != null) {
                // A channel can become usable again. Preserve it for adoption instead of deleting messages.
                LOGGER.warn("Music channel left unbound: guildId={} channelId={} category=PERMISSION_DENIED permission={}",
                        guild.getIdLong(), channel.getIdLong(), missing);
                throw new MissingPermissionException(missing);
            }
            if (!channelState.bindIfCurrent(guild.getIdLong(), expectedChannel, channel.getIdLong())) {
                throw new AlreadyAttemptedException();
            }
            if (!provisioningState.succeed(attempt)) {
                throw new AlreadyAttemptedException();
            }
            return channel;
        }).whenComplete((channel, failure) -> {
            if (failure != null) {
                provisioningState.fail(attempt, failure);
            }
        });
    }

    private CompletableFuture<TextChannel> startProvisioning(Guild guild) {
        TextChannel reusable = reusableChannel(guild);
        if (reusable != null) {
            logAlreadyProvisioned(guild, reusable);
            return CompletableFuture.completedFuture(reusable);
        }

        Permission missing = missingCreationPermission(guild);
        if (missing != null) return CompletableFuture.failedFuture(new MissingPermissionException(missing));

        CompletableFuture<TextChannel> result = new CompletableFuture<>();
        guild.createTextChannel(DEFAULT_CHANNEL_NAME)
                .queue(channel -> {
                    LOGGER.info(
                            "[NoRule] Music command channel created: guildId={} channelId={}",
                            guild.getIdLong(),
                            channel.getIdLong()
                    );
                    result.complete(channel);
                }, failure -> result.completeExceptionally(creationFailure(failure)));
        return result;
    }

    private Throwable creationFailure(Throwable failure) {
        Throwable cause = rootCause(failure);
        Permission missing = null;
        if (cause instanceof net.dv8tion.jda.api.exceptions.InsufficientPermissionException denied) {
            missing = denied.getPermission();
        } else if (cause instanceof net.dv8tion.jda.api.exceptions.ErrorResponseException response) {
            missing = switch (response.getErrorResponse()) {
                case MISSING_PERMISSIONS -> Permission.MANAGE_CHANNEL;
                case MISSING_ACCESS -> Permission.VIEW_CHANNEL;
                default -> null;
            };
        }
        if (missing == null) return failure;
        // Preserve the stable reason used by manual reconfiguration, and the original REST evidence.
        var denied = new MissingPermissionException(missing);
        denied.addSuppressed(failure);
        return denied;
    }

    private TextChannel configuredChannel(Guild guild, Long channelId) {
        if (channelId == null) {
            return null;
        }
        TextChannel channel = guild.getTextChannelById(channelId);
        if (channel == null || !canUseForMusicPanel(guild, channel)) {
            return null;
        }
        logAlreadyProvisioned(guild, channel);
        return channel;
    }

    private void rememberChannel(Guild guild, TextChannel channel) {
        long guildId = guild.getIdLong();
        channelState.rememberCommandChannel(guildId, channel.getIdLong());
    }

    private TextChannel reusableChannel(Guild guild) {
        return guild.getTextChannelsByName(DEFAULT_CHANNEL_NAME, true).stream()
                .filter(channel -> canUseForMusicPanel(guild, channel))
                .min(Comparator.comparingLong(TextChannel::getIdLong))
                .orElse(null);
    }

    private Permission missingCreationPermission(Guild guild) {
        var self = guild.getSelfMember();
        if (!self.hasPermission(Permission.MANAGE_CHANNEL)) return Permission.MANAGE_CHANNEL;
        return PANEL_PERMISSIONS.stream().filter(permission -> !self.hasPermission(permission)).findFirst().orElse(null);
    }

    private boolean canUseForMusicPanel(Guild guild, TextChannel channel) {
        return missingPanelPermission(guild, channel) == null;
    }

    // Reading a stored panel's history is checked separately when the panel is recovered.
    private static final List<Permission> PANEL_PERMISSIONS = List.of(
            Permission.VIEW_CHANNEL, Permission.MESSAGE_SEND, Permission.MESSAGE_EMBED_LINKS);

    private Permission missingPanelPermission(Guild guild, TextChannel channel) {
        return PANEL_PERMISSIONS.stream().filter(permission -> !guild.getSelfMember().hasPermission(channel, permission))
                .findFirst().orElse(null);
    }

    private void logAlreadyProvisioned(Guild guild, TextChannel channel) {
        LOGGER.debug(
                "[NoRule] Music command channel already provisioned: guildId={} channelId={}",
                guild.getIdLong(),
                channel.getIdLong()
        );
    }

    private Throwable rootCause(Throwable failure) {
        Throwable cause = failure;
        while (cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        return cause;
    }

    private String safeErrorMessage(Throwable failure) {
        Throwable cause = rootCause(failure);
        return cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage();
    }

    interface ChannelState {
        Long configuredChannelId(long guildId);

        void rememberCommandChannel(long guildId, long channelId);

        default boolean bindIfCurrent(long guildId, Long expected, long channelId) {
            if (!Objects.equals(configuredChannelId(guildId), expected)) return false;
            rememberCommandChannel(guildId, channelId);
            return true;
        }
    }

    private static final class OwnerChannelState implements ChannelState {
        private final MusicCommandService owner;

        private OwnerChannelState(MusicCommandService owner) {
            if (owner == null) {
                throw new IllegalArgumentException("owner cannot be null");
            }
            this.owner = owner;
        }

        @Override
        public Long configuredChannelId(long guildId) {
            return owner.settingsService().getMusic(guildId).getCommandChannelId();
        }

        @Override
        public void rememberCommandChannel(long guildId, long channelId) {
            Long configuredId = configuredChannelId(guildId);
            if (configuredId == null || configuredId != channelId) {
                owner.settingsService().updateSettings(
                        guildId,
                        settings -> settings.withMusic(settings.getMusic().withCommandChannelId(channelId))
                );
            }
            owner.musicService().rememberCommandChannel(guildId, channelId);
        }

        @Override
        public boolean bindIfCurrent(long guildId, Long expected, long channelId) {
            synchronized (owner.settingsService()) {
                return ChannelState.super.bindIfCurrent(guildId, expected, channelId);
            }
        }
    }

    public static final class MissingPermissionException extends IllegalStateException {
        private final Permission permission;

        private MissingPermissionException(Permission permission) {
            super("Missing permission: " + permission.name());
            this.permission = permission;
        }

        public Permission permission() { return permission; }
    }

    private static final class AlreadyAttemptedException extends IllegalStateException {
        private AlreadyAttemptedException() {
            super("Music command channel provisioning already attempted for this membership");
        }
    }
}
