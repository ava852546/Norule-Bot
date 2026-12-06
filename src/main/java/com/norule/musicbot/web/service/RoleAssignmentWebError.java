package com.norule.musicbot.web.service;

import com.norule.musicbot.discord.bot.service.roles.RoleAssignmentFailure;
import com.norule.musicbot.domain.roles.RoleAssignmentReason;
import net.dv8tion.jda.api.utils.data.DataObject;

final class RoleAssignmentWebError {
    private RoleAssignmentWebError() {}

    static int status(RoleAssignmentReason reason) {
        return switch (reason) {
            case MISSING -> 404;
            case BOT_PERMISSION, BOT_HIERARCHY, ACTOR_PERMISSION, ACTOR_HIERARCHY, MEMBER_HIERARCHY,
                 DISCORD_MISSING_ACCESS, DISCORD_MISSING_PERMISSIONS -> 403;
            case SETTINGS_CHANGED -> 409;
            case DISCORD_API -> 502;
            default -> 400;
        };
    }

    static DataObject body(RoleAssignmentFailure failure) {
        DataObject body = DataObject.empty().put("errorCode", failure.reason().code());
        if (failure.roleId() != 0) body.put("roleId", Long.toUnsignedString(failure.roleId())).put("roleName", failure.roleName());
        return body;
    }
}
