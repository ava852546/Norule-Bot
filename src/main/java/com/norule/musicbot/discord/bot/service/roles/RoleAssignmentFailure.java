package com.norule.musicbot.discord.bot.service.roles;

import com.norule.musicbot.domain.roles.RoleAssignmentReason;
import com.norule.musicbot.i18n.I18nService;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.utils.MarkdownSanitizer;

import java.util.Locale;

public final class RoleAssignmentFailure extends RuntimeException {
    private final RoleAssignmentReason reason;
    private final long roleId;
    private final String roleName;

    public RoleAssignmentFailure(RoleAssignmentReason reason, long roleId, Role role) {
        super(reason.code());
        this.reason = reason;
        this.roleId = roleId;
        this.roleName = role == null || role.getName() == null ? "" : role.getName();
    }

    public RoleAssignmentReason reason() { return reason; }
    public long roleId() { return roleId; }
    public String roleName() { return roleName; }

    public String text(I18nService i18n, String lang, boolean markdown) {
        String key = "role_assignment." + reason.name().toLowerCase(Locale.ROOT);
        String message = i18n.t(lang, key);
        if (message.isBlank() || message.equals(key)) message = "The role operation failed. Check the server's role settings and try again.";
        if (roleId == 0) return message;
        String role = roleName.isBlank() ? Long.toUnsignedString(roleId) : roleName;
        if (markdown) role = MarkdownSanitizer.escape(role);
        String label = i18n.t(lang, "role_assignment.role");
        if (label.isBlank() || label.equals("role_assignment.role")) label = "Role {role}";
        return label.replace("{role}", role) + "\n" + message;
    }
}
