package com.norule.musicbot.discord.bot.ops.selfrole;

import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.channel.attribute.IPermissionContainer;

import static com.norule.musicbot.domain.selfrole.SelfRoleConfig.require;

public final class SelfRolePermissionValidator {
    private static final long PROTECTED = Permission.getRaw(
            Permission.ADMINISTRATOR, Permission.MANAGE_SERVER, Permission.MANAGE_ROLES,
            Permission.MANAGE_CHANNEL, Permission.MANAGE_WEBHOOKS, Permission.BAN_MEMBERS,
            Permission.KICK_MEMBERS, Permission.MODERATE_MEMBERS, Permission.NICKNAME_MANAGE,
            Permission.VIEW_AUDIT_LOGS, Permission.MANAGE_EVENTS, Permission.MANAGE_GUILD_EXPRESSIONS,
            Permission.MESSAGE_MANAGE, Permission.MESSAGE_MENTION_EVERYONE, Permission.MANAGE_THREADS,
            Permission.VOICE_MOVE_OTHERS, Permission.VOICE_MUTE_OTHERS, Permission.VOICE_DEAF_OTHERS,
            Permission.PIN_MESSAGES, Permission.BYPASS_SLOWMODE);

    public void manager(Member actor) {
        require(actor != null && actor.hasPermission(Permission.MANAGE_SERVER)
                && actor.hasPermission(Permission.MANAGE_ROLES), "permission");
    }

    public Role target(Guild guild, Member actor, String id) {
        Role role = guild.getRoleById(id);
        require(role != null, "missing_role");
        Member bot = guild.getSelfMember();
        require(bot.hasPermission(Permission.MANAGE_ROLES) && !role.isPublicRole() && !role.isManaged()
                && bot.canInteract(role) && (actor == null || actor.canInteract(role))
                && (role.getPermissionsRaw() & PROTECTED) == 0, "protected_role");
        for (var channel : guild.getChannels()) {
            if (channel instanceof IPermissionContainer permissions) {
                var override = permissions.getPermissionOverride(role);
                require(override == null || (override.getAllowedRaw() & PROTECTED) == 0, "protected_role");
            }
        }
        return role;
    }
}
