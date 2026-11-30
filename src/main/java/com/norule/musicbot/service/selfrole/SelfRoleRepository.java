package com.norule.musicbot.service.selfrole;

import com.norule.musicbot.domain.selfrole.SelfRoleConfig.Panel;
import com.norule.musicbot.domain.selfrole.SelfRoleConfig.Settings;
import com.norule.musicbot.domain.selfrole.SelfRoleRuleEngine.Change;

import java.util.List;
import java.util.Set;

public interface SelfRoleRepository {
    record Operation(String id, String guildId, String memberId, String panel, Change change, long startedAt) {}
    record Audit(String memberId, String panel, String roleId, boolean added, long at) {}
    record Totals(long added, long removed) {}

    List<Panel> panels(String guild);
    Settings settings(String guild);
    void savePanel(String guild, Panel panel);
    void deletePanel(String guild, String panel);
    void saveSettings(String guild, Settings settings);
    boolean begin(Operation operation);
    boolean hasPending(String guild, String member);
    void finish(Operation operation, Set<String> actual);
    List<Operation> pending(String guild, int limit);
    List<Operation> due(long now, int limit);
    void defer(Operation operation, long until);
    List<Audit> audit(String guild, String member, String role, long since, int limit);
    Totals totals(String guild, long since);
    void prune(long now);
}
