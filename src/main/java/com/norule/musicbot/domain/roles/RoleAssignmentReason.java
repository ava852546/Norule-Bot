package com.norule.musicbot.domain.roles;

public enum RoleAssignmentReason {
    MISSING, EVERYONE, MANAGED, PROTECTED_ROLE, BOT_PERMISSION, BOT_HIERARCHY,
    ACTOR_PERMISSION, ACTOR_HIERARCHY, MEMBER_HIERARCHY, DISCORD_API, SETTINGS_CHANGED;

    public String code() {
        return "ROLE_ASSIGNMENT_" + name();
    }
}
