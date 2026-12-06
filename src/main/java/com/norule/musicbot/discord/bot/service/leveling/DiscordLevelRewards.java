package com.norule.musicbot.discord.bot.service.leveling;

import com.norule.musicbot.discord.bot.gateway.DiscordRateLimitInterceptor;
import com.norule.musicbot.discord.bot.service.roles.DiscordRolePermissions;
import com.norule.musicbot.discord.bot.service.roles.RoleAssignmentFailure;
import com.norule.musicbot.domain.leveling.LevelRepository.Job;
import com.norule.musicbot.domain.leveling.LevelRepository.NoticeReason;
import com.norule.musicbot.domain.leveling.LevelRepository.RewardRule;
import com.norule.musicbot.domain.leveling.LevelRepository.RewardState;
import com.norule.musicbot.domain.leveling.LevelRepository.RewardWait;
import com.norule.musicbot.domain.leveling.LevelRepository.SettingsVersion;
import com.norule.musicbot.domain.leveling.LevelSettings.RewardMode;
import com.norule.musicbot.domain.roles.RoleAssignmentReason;
import com.norule.musicbot.service.leveling.LevelingService;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.exceptions.PermissionException;
import net.dv8tion.jda.api.exceptions.RateLimitedException;
import net.dv8tion.jda.api.requests.ErrorResponse;
import net.dv8tion.jda.api.requests.Route;
import net.dv8tion.jda.internal.requests.RestActionImpl;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.stream.Collectors;

final class DiscordLevelRewards {
    private static final Logger LOGGER = LoggerFactory.getLogger(DiscordLevelRewards.class);
    private static final int MAX_ATTEMPTS = 5;
    private final DiscordRolePermissions permissions = new DiscordRolePermissions();
    private final LevelingService leveling;
    private final Clock clock;
    private final Function<Guild, Set<Long>> retrieveRoles;
    private final LinkedHashMap<Long, RoleList> verified = new LinkedHashMap<>();

    private enum Status {
        GRANTED, REMOVED, ALREADY_GRANTED, ALREADY_REMOVED,
        PERMANENT_FAILURE, CONFIGURATION_BLOCKED, RETRYABLE_FAILURE, STALE, CANCELLED
    }

    enum ApiFailure {
        SERVER, RATE_LIMITED, NETWORK, TIMEOUT, UNKNOWN_ROLE, UNKNOWN_MEMBER, MISSING_PERMISSIONS, MISSING_ACCESS,
        CANCELLED, OTHER;

        boolean retryable() {
            return this == SERVER || this == RATE_LIMITED || this == NETWORK || this == TIMEOUT;
        }
    }

    private record Result(Job job, long revision, long roleId, boolean add, Status status, RoleAssignmentReason reason,
                          ApiFailure api, RewardWait waitFor) {}

    private record Health(RewardState state, RoleAssignmentReason reason) {}

    private record RoleList(Guild guild, Instant expires, Set<Long> roles) {}

    DiscordLevelRewards(LevelingService leveling, Clock clock, Function<Guild, Set<Long>> retrieveRoles) {
        this.leveling = leveling;
        this.clock = clock;
        this.retrieveRoles = retrieveRoles;
    }

    void verify(Guild guild, Set<Long> deleted, boolean accessChanged, BooleanSupplier current) {
        long guildId = guild.getIdLong();
        long revision = leveling.settings(guildId).revision();
        for (RewardRule rule : leveling.rewardRules(guildId)) {
            if (!current.getAsBoolean()) return;
            long roleId = rule.reward().roleId();
            if (rule.state() == RewardState.DISABLED || rule.reason() == RoleAssignmentReason.MISSING) continue;
            if (!deleted.contains(roleId) && rule.state() == RewardState.BLOCKED && discordAccessIssue(rule.reason())
                    && !accessChanged) continue;
            Health health = deleted.contains(roleId) ? new Health(RewardState.INVALID, RoleAssignmentReason.MISSING)
                    : health(guild, roleId, current);
            if (current.getAsBoolean()) update(guildId, revision, rule, health);
        }
    }

    private Health health(Guild guild, long roleId, BooleanSupplier current) {
        try {
            permissions.target(guild, null, roleId);
            return new Health(RewardState.ACTIVE, null);
        } catch (RoleAssignmentFailure rejected) {
            return healthFailure(guild, roleId, rejected.reason(), current);
        }
    }

    private Health healthFailure(Guild guild, long roleId, RoleAssignmentReason reason, BooleanSupplier current) {
        return switch (reason) {
            case MISSING -> confirmedMissing(guild, roleId, current)
                    ? new Health(RewardState.INVALID, RoleAssignmentReason.MISSING)
                    : new Health(RewardState.UNVERIFIED, null);
            case BOT_PERMISSION, BOT_HIERARCHY -> new Health(RewardState.BLOCKED, reason);
            default -> new Health(RewardState.INVALID, reason);
        };
    }

    private boolean confirmedMissing(Guild guild, long roleId, BooleanSupplier current) {
        long guildId = guild.getIdLong();
        Instant now = clock.instant();
        synchronized (verified) {
            RoleList last = verified.get(guildId);
            if (last != null && last.guild() == guild && now.isBefore(last.expires())) {
                return last.roles() != null && !last.roles().contains(roleId) && current.getAsBoolean();
            }
            if (!current.getAsBoolean()) return false;
            if (verified.size() >= 1_024) verified.pollFirstEntry();
            verified.put(guildId, new RoleList(guild, now.plusSeconds(30), null));
        }
        try {
            Set<Long> ids = retrieveRoles.apply(guild);
            synchronized (verified) {
                verified.put(guildId, new RoleList(guild, clock.instant().plusSeconds(30), ids));
            }
            return !ids.contains(roleId) && current.getAsBoolean();
        } catch (RuntimeException failure) {
            LOGGER.debug("LEVEL_REWARD_RULE_UNVERIFIED guildId={} roleId={} reason={}", guildId, roleId, apiFailure(failure));
            return false;
        }
    }

    static Set<Long> retrieveRoles(Guild guild) {
        String id = Long.toUnsignedString(guild.getIdLong());
        var request = new RestActionImpl<Set<Long>>(guild.getJDA(), Route.Roles.GET_ROLES.compile(id), (response, ignored) -> {
            var roles = response.getArray();
            Set<Long> ids = new HashSet<>();
            for (int index = 0; index < roles.length(); index++) ids.add(roles.getObject(index).getLong("id"));
            return Set.copyOf(ids);
        });
        return DiscordRateLimitInterceptor.track(request, "LEVEL_REWARD_ROLES_VERIFY", true, false, "GET",
                "/guilds/" + id + "/roles").timeout(5, TimeUnit.SECONDS).complete();
    }

    private void update(long guildId, long revision, RewardRule rule, Health health) {
        if (leveling.updateRewardState(guildId, revision, rule, health.state(), health.reason())) {
            String event = switch (health.state()) {
                case ACTIVE -> "RECOVERED";
                case BLOCKED -> "BLOCKED";
                case INVALID -> "INVALID";
                default -> "UNVERIFIED";
            };
            var log = health.state() == RewardState.INVALID || health.state() == RewardState.BLOCKED
                    ? LOGGER.atWarn() : LOGGER.atDebug();
            log.log("LEVEL_REWARD_RULE_{} guildId={} roleId={} reason={} settingsRevision={}",
                    event, guildId, rule.reward().roleId(), health.reason(), revision);
        }
    }

    void sync(Guild guild, Member member, SettingsVersion version, Job job, int level, Instant lookupStarted,
              BooleanSupplier current) {
        long guildId = job.guildId();
        long userId = job.userId();
        var rules = leveling.rewardRules(guildId);
        List<RewardRule> eligible = rules.stream()
                .filter(rule -> rule.state() != RewardState.DISABLED && rule.reward().level() <= level).toList();
        int highest = eligible.isEmpty() ? 0 : eligible.getLast().reward().level();
        List<RewardRule> desired = eligible.stream().filter(rule -> version.settings().rewardMode() == RewardMode.STACK
                || rule.reward().level() == highest).toList();
        Set<Long> desiredIds = desired.stream().map(rule -> rule.reward().roleId()).collect(Collectors.toUnmodifiableSet());
        Set<Long> held = member.getRoles().stream().map(Role::getIdLong).collect(Collectors.toUnmodifiableSet());
        Set<Long> intents = leveling.pendingRoleGrants(guildId, userId);
        List<Result> results = new java.util.ArrayList<>();
        for (long id : intents) {
            if (!current.getAsBoolean()) return;
            if (!desiredIds.contains(id)) leveling.discardRoleIntent(guildId, userId, id);
        }
        for (RewardRule rule : desired) {
            long id = rule.reward().roleId();
            Result result = grant(guild, member, job, version.revision(), rule, held.contains(id), intents.contains(id), current);
            if (result.status() == Status.STALE || result.status() == Status.CANCELLED) return;
            if (result.api() == ApiFailure.UNKNOWN_MEMBER) {
                if (current.getAsBoolean()) leveling.membership(guildId, userId, false, lookupStarted);
                return;
            }
            results.add(result);
        }
        // In replacement mode a failed new grant must leave the member's previous managed role in place.
        if (results.stream().allMatch(DiscordLevelRewards::succeeded)) {
            Set<Long> disabled = rules.stream().filter(rule -> rule.state() == RewardState.DISABLED)
                    .map(rule -> rule.reward().roleId()).collect(Collectors.toUnmodifiableSet());
            for (long id : leveling.managedRoles(guildId, userId)) {
                if (desiredIds.contains(id) || disabled.contains(id)) continue;
                Result result = remove(guild, member, job, version.revision(), id, held.contains(id), current);
                if (result.status() == Status.STALE || result.status() == Status.CANCELLED) return;
                if (result.api() == ApiFailure.UNKNOWN_MEMBER) {
                    if (current.getAsBoolean()) leveling.membership(guildId, userId, false, lookupStarted);
                    return;
                }
                results.add(result);
            }
        }
        if (current.getAsBoolean()) finish(job, version.revision(), results);
    }

    private Result grant(Guild guild, Member member, Job job, long revision, RewardRule rule, boolean held,
                         boolean intent, BooleanSupplier current) {
        long id = rule.reward().roleId();
        if (!current.getAsBoolean()) return result(job, revision, id, true, Status.STALE, RoleAssignmentReason.SETTINGS_CHANGED);
        if (rule.state() == RewardState.INVALID || rule.state() == RewardState.BLOCKED) {
            if (rule.state() == RewardState.INVALID && intent) leveling.discardRoleIntent(job.guildId(), job.userId(), id);
            return unavailable(job, revision, id, rule.state(), rule.reason());
        }
        Health health = health(guild, id, current);
        if (!current.getAsBoolean()) return result(job, revision, id, true, Status.STALE, RoleAssignmentReason.SETTINGS_CHANGED);
        update(job.guildId(), revision, rule, health);
        RewardRule checked = new RewardRule(rule.reward(), rule.version(), health.state(), health.reason());
        if (health.state() != RewardState.ACTIVE) return unavailable(job, revision, id, health.state(), health.reason());
        if (held && !intent) return result(job, revision, id, true, Status.ALREADY_GRANTED, null);
        if (held) return granted(job, revision, id);
        if (!leveling.beginRoleGrant(job, revision, rule)) {
            return result(job, revision, id, true, Status.STALE, RoleAssignmentReason.SETTINGS_CHANGED);
        }
        Role role;
        try {
            role = permissions.target(guild, null, id);
            permissions.recipient(guild, member, role);
        } catch (RoleAssignmentFailure rejected) {
            return rejected(guild, job, revision, checked, id, intent, rejected.reason(), current);
        }
        try {
            change(guild, member, role, true, current);
        } catch (RuntimeException failure) {
            return failed(guild, member, job, revision, checked, role, true, intent, failure, current);
        }
        return granted(job, revision, id);
    }

    private Result remove(Guild guild, Member member, Job job, long revision, long id, boolean held, BooleanSupplier current) {
        if (!current.getAsBoolean()) return result(job, revision, id, false, Status.STALE, RoleAssignmentReason.SETTINGS_CHANGED);
        if (!held) {
            leveling.completeRoleChange(job.guildId(), job.userId(), id, false);
            return result(job, revision, id, false, Status.ALREADY_REMOVED, null);
        }
        Role role;
        try {
            role = permissions.target(guild, null, id);
            permissions.recipient(guild, member, role);
        } catch (RoleAssignmentFailure rejected) {
            return rejected(guild, job, revision, null, id, false, rejected.reason(), current);
        }
        try {
            change(guild, member, role, false, current);
        } catch (RuntimeException failure) {
            return failed(guild, member, job, revision, null, role, false, false, failure, current);
        }
        leveling.completeRoleChange(job.guildId(), job.userId(), id, false);
        return result(job, revision, id, false, Status.REMOVED, null);
    }

    private void change(Guild guild, Member member, Role role, boolean add, BooleanSupplier current) {
        var action = add ? guild.addRoleToMember(member, role) : guild.removeRoleFromMember(member, role);
        String path = "/guilds/" + guild.getIdLong() + "/members/" + member.getIdLong() + "/roles/" + role.getIdLong();
        var rejected = new AtomicReference<RoleAssignmentFailure>();
        try {
            DiscordRateLimitInterceptor.track(action, "LEVEL_REWARD_ROLE_CHANGE", true, false, add ? "PUT" : "DELETE", path)
                    .reason("NoRule leveling reward").setCheck(() -> {
                        if (!current.getAsBoolean()) return false;
                        try {
                            Role latest = permissions.target(guild, null, role.getIdLong());
                            permissions.recipient(guild, member, latest);
                            return true;
                        } catch (RoleAssignmentFailure invalid) {
                            rejected.set(invalid);
                            return false;
                        }
                    }).timeout(5, TimeUnit.SECONDS).complete();
        } catch (RuntimeException failure) {
            var validation = rejected.get();
            throw validation == null ? failure : validation;
        }
    }

    private Result rejected(Guild guild, Job job, long revision, RewardRule rule, long id,
                            boolean existingIntent, RoleAssignmentReason reason, BooleanSupplier current) {
        boolean add = rule != null;
        if (add && !existingIntent) leveling.discardRoleIntent(job.guildId(), job.userId(), id);
        if (reason == RoleAssignmentReason.MEMBER_HIERARCHY) {
            return new Result(job, revision, id, add, Status.CONFIGURATION_BLOCKED, reason, null, RewardWait.MEMBER);
        }
        Health health = healthFailure(guild, id, reason, current);
        if (add) {
            if (current.getAsBoolean()) update(job.guildId(), revision, rule, health);
            return unavailable(job, revision, id, health.state(), health.reason());
        }
        if (health.reason() == RoleAssignmentReason.MISSING) {
            leveling.completeRoleChange(job.guildId(), job.userId(), id, false);
            return result(job, revision, id, false, Status.ALREADY_REMOVED, null);
        }
        return new Result(job, revision, id, false, Status.CONFIGURATION_BLOCKED, reason, null, RewardWait.ACCESS);
    }

    private Result failed(Guild guild, Member member, Job job, long revision, RewardRule rule, Role role, boolean add,
                          boolean existingIntent, RuntimeException failure, BooleanSupplier current) {
        long id = role.getIdLong();
        ApiFailure api = apiFailure(failure);
        if (!current.getAsBoolean() || Thread.currentThread().isInterrupted()) {
            return result(job, revision, id, add, Status.CANCELLED, null);
        }
        if (failure instanceof RoleAssignmentFailure invalid) {
            return rejected(guild, job, revision, rule, id, existingIntent, invalid.reason(), current);
        }
        if (api == ApiFailure.CANCELLED) api = ApiFailure.TIMEOUT;
        if (add && !api.retryable() && !existingIntent) leveling.discardRoleIntent(job.guildId(), job.userId(), id);
        if (api == ApiFailure.UNKNOWN_ROLE) {
            if (!add) {
                leveling.completeRoleChange(job.guildId(), job.userId(), id, false);
                return result(job, revision, id, false, Status.ALREADY_REMOVED, null);
            }
            update(job.guildId(), revision, rule, new Health(RewardState.INVALID, RoleAssignmentReason.MISSING));
            return new Result(job, revision, id, true, Status.PERMANENT_FAILURE, RoleAssignmentReason.MISSING, api, null);
        }
        if (api == ApiFailure.MISSING_PERMISSIONS || api == ApiFailure.MISSING_ACCESS) {
            RoleAssignmentReason reason = permissions.changeFailure(guild, member, role, failure).reason();
            if (reason == RoleAssignmentReason.DISCORD_API) {
                reason = api == ApiFailure.MISSING_ACCESS ? RoleAssignmentReason.DISCORD_MISSING_ACCESS
                        : RoleAssignmentReason.DISCORD_MISSING_PERMISSIONS;
            }
            RewardWait waitFor = reason == RoleAssignmentReason.MEMBER_HIERARCHY ? RewardWait.MEMBER : RewardWait.ACCESS;
            if (rule != null && waitFor != RewardWait.MEMBER) {
                Health health = discordAccessIssue(reason) ? new Health(RewardState.BLOCKED, reason)
                        : healthFailure(guild, id, reason, current);
                if (current.getAsBoolean()) update(job.guildId(), revision, rule, health);
                return unavailable(job, revision, id, health.state(), health.reason());
            }
            return new Result(job, revision, id, add, Status.CONFIGURATION_BLOCKED, reason, api, waitFor);
        }
        return new Result(job, revision, id, add, api.retryable() ? Status.RETRYABLE_FAILURE : Status.PERMANENT_FAILURE,
                RoleAssignmentReason.DISCORD_API, api, api.retryable() ? RewardWait.TRANSIENT : null);
    }

    private static boolean discordAccessIssue(RoleAssignmentReason reason) {
        return reason == RoleAssignmentReason.DISCORD_MISSING_ACCESS || reason == RoleAssignmentReason.DISCORD_MISSING_PERMISSIONS;
    }

    private Result granted(Job job, long revision, long id) {
        String event = leveling.recordRewardGrant(job, id, revision);
        LOGGER.debug("LEVEL_REWARD_GRANTED guildId={} userId={} eventId={} roleId={} settingsRevision={} jobGeneration={}",
                job.guildId(), job.userId(), event == null ? job.key() : event, id, revision, job.generation());
        return result(job, revision, id, true, Status.GRANTED, null);
    }

    private static Result unavailable(Job job, long revision, long id, RewardState state, RoleAssignmentReason reason) {
        return switch (state) {
            case INVALID, DISABLED -> result(job, revision, id, true, Status.PERMANENT_FAILURE, reason);
            case BLOCKED -> new Result(job, revision, id, true, Status.CONFIGURATION_BLOCKED, reason, null, RewardWait.RULE);
            default -> new Result(job, revision, id, true, Status.RETRYABLE_FAILURE, null, null, RewardWait.RULE);
        };
    }

    private static Result result(Job job, long revision, long roleId, boolean add, Status status, RoleAssignmentReason reason) {
        return new Result(job, revision, roleId, add, status, reason, null, null);
    }

    private static boolean succeeded(Result result) {
        return switch (result.status()) {
            case GRANTED, REMOVED, ALREADY_GRANTED, ALREADY_REMOVED -> true;
            default -> false;
        };
    }

    private void finish(Job job, long revision, List<Result> results) {
        int waitFlags = 0;
        Instant retryAt = null;
        Map<Long, NoticeReason> outcomes = new HashMap<>();
        Set<Long> waitingRules = new HashSet<>();
        for (Result result : results) {
            if (result.waitFor() != null) waitFlags |= result.waitFor().bit();
            if (result.waitFor() == RewardWait.RULE) waitingRules.add(result.roleId());
            if (result.status() == Status.RETRYABLE_FAILURE && job.attempts() + 1 < MAX_ATTEMPTS) {
                retryAt = clock.instant().plusSeconds(5L << job.attempts());
            }
            if (result.add()) {
                NoticeReason reason = switch (result.status()) {
                    case ALREADY_GRANTED -> NoticeReason.REWARD_ALREADY_GRANTED;
                    case CONFIGURATION_BLOCKED -> NoticeReason.REWARD_PERMISSION_BLOCKED;
                    case PERMANENT_FAILURE -> result.reason() == RoleAssignmentReason.DISCORD_API
                            ? NoticeReason.REWARD_FAILED : NoticeReason.REWARD_INVALID;
                    case RETRYABLE_FAILURE -> job.attempts() + 1 < MAX_ATTEMPTS
                            ? NoticeReason.REWARD_PENDING : NoticeReason.REWARD_FAILED;
                    default -> null;
                };
                if (reason != null) outcomes.put(result.roleId(), reason);
                if (result.reason() == RoleAssignmentReason.MEMBER_HIERARCHY || result.reason() == RoleAssignmentReason.DISCORD_API) {
                    leveling.recordRewardFailure(job, result.roleId(), result.reason());
                }
            }
            if (!succeeded(result)) logFailure(result);
        }
        if (!leveling.finishRoles(job, revision, retryAt, waitFlags, waitingRules, outcomes)) {
            LOGGER.debug("LEVEL_OUTBOX_STALE guildId={} eventId={} jobGeneration={}", job.guildId(), job.key(), job.generation());
        } else if (retryAt != null) {
            LOGGER.warn("LEVEL_REWARD_RETRY guildId={} userId={} eventId={} attempt={} retryAt={}",
                    job.guildId(), job.userId(), job.key(), job.attempts() + 1, retryAt);
        } else if (waitFlags == 0 && job.attempts() != 0 && results.stream().allMatch(DiscordLevelRewards::succeeded)) {
            LOGGER.debug("LEVEL_REWARD_RECOVERY_COMPLETED guildId={} userId={} eventId={}", job.guildId(), job.userId(), job.key());
        }
        long failures = results.stream().filter(result -> !succeeded(result)).count();
        if (failures > 0 && failures < results.size() && results.stream().anyMatch(DiscordLevelRewards::warnFailure)) {
            LOGGER.warn("LEVEL_REWARD_PARTIAL_FAILURE guildId={} userId={} eventId={} failed={} total={}",
                    job.guildId(), job.userId(), job.key(), failures, results.size());
        }
    }

    private static void logFailure(Result result) {
        var job = result.job();
        var log = warnFailure(result) ? LOGGER.atWarn() : LOGGER.atDebug();
        log.log("LEVEL_REWARD_FAILED guildId={} userId={} eventId={} roleId={} operation={} status={} reason={} api={} retryable={} settingsRevision={} jobGeneration={}",
                job.guildId(), job.userId(), job.key(), result.roleId(), result.add() ? "ADD" : "REMOVE",
                result.status(), result.reason(), result.api(), result.status() == Status.RETRYABLE_FAILURE,
                result.revision(), job.generation());
        if (result.status() == Status.PERMANENT_FAILURE || result.status() == Status.CONFIGURATION_BLOCKED) {
            LOGGER.debug("LEVEL_REWARD_RETRY_SUPPRESSED guildId={} userId={} roleId={} reason={} status={}",
                    job.guildId(), job.userId(), result.roleId(), result.reason(), result.status());
        }
    }

    private static boolean warnFailure(Result result) {
        // Already invalid/blocked rules have a warning at the state transition.
        return result.api() != null || result.waitFor() == RewardWait.MEMBER || result.waitFor() == RewardWait.ACCESS;
    }

    static ApiFailure apiFailure(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof ErrorResponseException response) {
                if (response.getResponse().isRateLimit() || response.getResponse().code == 429) return ApiFailure.RATE_LIMITED;
                if (response.isServerError() || response.getResponse().code >= 500) return ApiFailure.SERVER;
                ErrorResponse error = response.getErrorResponse();
                return switch (error) {
                    case UNKNOWN_ROLE -> ApiFailure.UNKNOWN_ROLE;
                    case UNKNOWN_MEMBER, UNKNOWN_USER -> ApiFailure.UNKNOWN_MEMBER;
                    case MISSING_PERMISSIONS -> ApiFailure.MISSING_PERMISSIONS;
                    case MISSING_ACCESS -> ApiFailure.MISSING_ACCESS;
                    default -> response.getResponse().getException() instanceof IOException ? ApiFailure.NETWORK : ApiFailure.OTHER;
                };
            }
            if (cause instanceof RateLimitedException) return ApiFailure.RATE_LIMITED;
            if (cause instanceof TimeoutException || cause instanceof java.net.SocketTimeoutException) return ApiFailure.TIMEOUT;
            if (cause instanceof IOException) return ApiFailure.NETWORK;
            if (cause instanceof PermissionException) return ApiFailure.MISSING_PERMISSIONS;
            if (cause instanceof CancellationException || cause instanceof InterruptedException) return ApiFailure.CANCELLED;
        }
        return ApiFailure.OTHER;
    }
}
