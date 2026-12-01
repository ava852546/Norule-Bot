package com.norule.musicbot.service.selfrole;

import com.norule.musicbot.domain.selfrole.SelfRoleConfig.Panel;
import com.norule.musicbot.domain.selfrole.SelfRoleConfig.Settings;
import com.norule.musicbot.domain.selfrole.SelfRoleRuleEngine.Change;

import java.util.List;
import java.util.Map;
import java.util.Set;

public interface SelfRoleRepository {
    record Operation(String id, String guildId, String memberId, String panel, Change change, long startedAt) {}
    record Audit(String memberId, String panel, String roleId, boolean added, long at) {}
    record Totals(long added, long removed) {}
    record PanelMessage(String channelId, String messageId, String actorId, int attempts, long nextAttempt,
                        String reason) {
        public PanelMessage retryNow(String actor) {
            return new PanelMessage(channelId, messageId, actor, 0, 0, "");
        }
    }
    record PanelLifecycle(boolean messageLost, String deleteActor, List<PanelMessage> cleanup) {
        public PanelLifecycle {
            cleanup = List.copyOf(cleanup);
        }

        public static PanelLifecycle initial() {
            return new PanelLifecycle(false, "", List.of());
        }

        public boolean deleting() {
            return !deleteActor.isEmpty();
        }

        public long nextAttempt() {
            return cleanup.stream().mapToLong(PanelMessage::nextAttempt).min().orElse(Long.MAX_VALUE);
        }
    }
    record PanelWork(String guildId, String panelId) {}

    List<Panel> panels(String guild);
    Settings settings(String guild);
    void savePanel(String guild, Panel panel);
    void savePanel(String guild, Panel panel, PanelLifecycle lifecycle);
    Map<String, PanelLifecycle> panelLifecycles(String guild);
    void savePanelLifecycle(String guild, String panel, PanelLifecycle lifecycle);
    List<PanelWork> duePanelCleanup(long now, int limit);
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
