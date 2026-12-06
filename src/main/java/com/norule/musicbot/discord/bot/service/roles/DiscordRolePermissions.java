package com.norule.musicbot.discord.bot.service.roles;

import com.norule.musicbot.domain.leveling.LevelRepository.RewardRule;
import com.norule.musicbot.domain.leveling.LevelRepository.RewardState;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.channel.attribute.IPermissionContainer;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.exceptions.PermissionException;
import net.dv8tion.jda.api.requests.ErrorResponse;

import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;

import static com.norule.musicbot.domain.roles.RoleAssignmentReason.*;

public final class DiscordRolePermissions {
    private static final long PROTECTED = Permission.getRaw(
            Permission.ADMINISTRATOR, Permission.MANAGE_SERVER, Permission.MANAGE_ROLES,
            Permission.MANAGE_CHANNEL, Permission.MANAGE_WEBHOOKS, Permission.BAN_MEMBERS,
            Permission.KICK_MEMBERS, Permission.MODERATE_MEMBERS, Permission.NICKNAME_MANAGE,
            Permission.VIEW_AUDIT_LOGS, Permission.MANAGE_EVENTS, Permission.MANAGE_GUILD_EXPRESSIONS,
            Permission.MESSAGE_MANAGE, Permission.MESSAGE_MENTION_EVERYONE, Permission.MANAGE_THREADS,
            Permission.VOICE_MOVE_OTHERS, Permission.VOICE_MUTE_OTHERS, Permission.VOICE_DEAF_OTHERS,
            Permission.PIN_MESSAGES, Permission.BYPASS_SLOWMODE);

    public void manager(Member actor) {
        manager(actor, 0, null);
    }

    private void manager(Member actor, long id, Role role) {
        if (!canManageSettings(actor) || !actor.hasPermission(Permission.MANAGE_ROLES)) {
            throw new RoleAssignmentFailure(ACTOR_PERMISSION, id, role);
        }
    }

    public static boolean canManageSettings(Member actor) {
        return actor != null && actor.hasPermission(Permission.MANAGE_SERVER);
    }

    public void editReward(Guild guild, Member actor, long id, boolean add) {
        Role role = guild.getRoleById(id);
        manager(actor, id, role);
        actorHierarchy(actor, id, role);
        if (add) assignable(guild, id, role);
    }

    public void actorHierarchy(Guild guild, Member actor, long id) {
        actorHierarchy(actor, id, guild.getRoleById(id));
    }

    private void actorHierarchy(Member actor, long id, Role role) {
        if (role != null && actor != null && !actor.canInteract(role)) {
            throw new RoleAssignmentFailure(ACTOR_HIERARCHY, id, role);
        }
    }

    public Role target(Guild guild, Member actor, long id) {
        Role role = assignable(guild, id, guild.getRoleById(id));
        actorHierarchy(actor, id, role);
        return role;
    }

    public RewardRule inspectReward(Guild guild, RewardRule rule) {
        if (rule.state() == RewardState.DISABLED || rule.reason() != null) return rule;
        try {
            target(guild, null, rule.reward().roleId());
            return rule;
        } catch (RoleAssignmentFailure failure) {
            return switch (failure.reason()) {
                case MISSING -> new RewardRule(rule.reward(), rule.version(), RewardState.UNVERIFIED, null);
                case BOT_PERMISSION, BOT_HIERARCHY ->
                        new RewardRule(rule.reward(), rule.version(), RewardState.BLOCKED, failure.reason());
                default -> new RewardRule(rule.reward(), rule.version(), RewardState.INVALID, failure.reason());
            };
        }
    }

    private Role assignable(Guild guild, long id, Role role) {
        if (role == null) throw new RoleAssignmentFailure(MISSING, id, null);
        if (role.isPublicRole()) throw new RoleAssignmentFailure(EVERYONE, id, role);
        if (role.isManaged()) throw new RoleAssignmentFailure(MANAGED, id, role);
        Member bot = guild.getSelfMember();
        if (!bot.hasPermission(Permission.MANAGE_ROLES)) throw new RoleAssignmentFailure(BOT_PERMISSION, id, role);
        if (!bot.canInteract(role)) throw new RoleAssignmentFailure(BOT_HIERARCHY, id, role);
        if ((role.getPermissionsRaw() & PROTECTED) != 0) throw new RoleAssignmentFailure(PROTECTED_ROLE, id, role);
        for (var channel : guild.getChannels()) {
            if (channel instanceof IPermissionContainer permissions) {
                var override = permissions.getPermissionOverride(role);
                if (override != null && (override.getAllowedRaw() & PROTECTED) != 0) {
                    throw new RoleAssignmentFailure(PROTECTED_ROLE, id, role);
                }
            }
        }
        return role;
    }

    public void recipient(Guild guild, Member member, Role role) {
        if (!guild.getSelfMember().canInteract(member)) {
            throw new RoleAssignmentFailure(MEMBER_HIERARCHY, role == null ? 0 : role.getIdLong(), role);
        }
    }

    public RoleAssignmentFailure changeFailure(Guild guild, Member member, Role role, RuntimeException failure) {
        long id = role.getIdLong();
        Throwable cause = failure;
        while ((cause instanceof CompletionException || cause instanceof ExecutionException) && cause.getCause() != null) {
            cause = cause.getCause();
        }
        if (cause instanceof ErrorResponseException response && response.getErrorResponse() == ErrorResponse.UNKNOWN_ROLE) {
            return new RoleAssignmentFailure(MISSING, id, role);
        }
        if (cause instanceof PermissionException || cause instanceof CancellationException
                || cause instanceof ErrorResponseException response && response.getErrorResponse() == ErrorResponse.MISSING_PERMISSIONS) {
            try {
                Role current = target(guild, null, id);
                recipient(guild, member, current);
            } catch (RoleAssignmentFailure blocked) {
                return new RoleAssignmentFailure(blocked.reason(), id, role);
            }
        }
        return new RoleAssignmentFailure(DISCORD_API, id, role);
    }
}
