package com.norule.musicbot.service.selfrole;

import com.norule.musicbot.domain.selfrole.SelfRoleConfig.*;
import com.norule.musicbot.domain.selfrole.SelfRoleRuleEngine;
import com.norule.musicbot.domain.selfrole.SelfRoleRuleEngine.Change;
import com.norule.musicbot.service.selfrole.SelfRoleRepository.PanelLifecycle;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.norule.musicbot.domain.selfrole.SelfRoleConfig.require;

public final class SelfRoleService {
    public record Snapshot(List<Panel> panels, Settings settings, Map<String, PanelLifecycle> lifecycles) {
        public Panel panel(String id) {
            Panel panel = findPanel(id);
            require(panel != null, "not_found");
            return panel;
        }

        public Panel findPanel(String id) {
            return panels.stream().filter(panel -> panel.id().equals(id)).findFirst().orElse(null);
        }

        public PanelLifecycle lifecycle(String id) {
            return lifecycles.getOrDefault(id, PanelLifecycle.initial());
        }

        public List<Panel> availablePanels() {
            return panels.stream().filter(panel -> !lifecycle(panel.id()).deleting()).toList();
        }

        public String panelStatus(Panel panel) {
            var state = lifecycle(panel.id());
            if (state.deleting()) return state.nextAttempt() == Long.MAX_VALUE ? "delete_failed" : "deleting";
            if (state.messageLost()) return "message_lost";
            if (!panel.enabled()) return "disabled";
            return panel.messageId().isEmpty() ? "draft" : "published";
        }
    }

    private static final int CACHE_LIMIT = 128;
    private final SelfRoleRepository repository;
    private final SelfRoleRuleEngine rules = new SelfRoleRuleEngine();
    private final LinkedHashMap<String, Snapshot> snapshots = new LinkedHashMap<>(16, 0.75f, true);

    public SelfRoleService(SelfRoleRepository repository) {
        this.repository = repository;
    }

    public Snapshot snapshot(String guild) {
        synchronized (snapshots) {
            Snapshot cached = snapshots.get(guild);
            if (cached != null) return cached;
        }
        Snapshot loaded = new Snapshot(repository.panels(guild), repository.settings(guild), repository.panelLifecycles(guild));
        // Calls that load or mutate a guild snapshot run under the same guild lock.
        synchronized (snapshots) {
            snapshots.put(guild, loaded);
            if (snapshots.size() > CACHE_LIMIT) snapshots.pollFirstEntry();
        }
        return loaded;
    }

    public boolean mayHaveBinding(String guild, String channel, Set<String> messages) {
        synchronized (snapshots) {
            Snapshot snapshot = snapshots.get(guild);
            return snapshot == null || snapshot.panels().stream().anyMatch(panel ->
                    matchesBinding(channel, messages, panel.channelId(), panel.messageId()))
                    || snapshot.lifecycles().values().stream().flatMap(state -> state.cleanup().stream())
                    .anyMatch(binding -> matchesBinding(channel, messages, binding.channelId(), binding.messageId()));
        }
    }

    public static boolean matchesBinding(String channel, Set<String> messages, String boundChannel, String boundMessage) {
        return channel.equals(boundChannel) && !boundMessage.isEmpty()
                && (messages.isEmpty() || messages.contains(boundMessage));
    }

    public boolean mayReconcile(String guild, Set<String> changedRoles) {
        synchronized (snapshots) {
            Snapshot cached = snapshots.get(guild);
            return cached == null || (cached.settings().removeUnqualified()
                    && cached.settings().rules().stream().anyMatch(rule -> rule.requires().stream().anyMatch(changedRoles::contains)));
        }
    }

    public void save(String guild, Panel panel) {
        repository.savePanel(guild, panel);
        invalidate(guild);
    }

    public void save(String guild, Panel panel, PanelLifecycle lifecycle) {
        repository.savePanel(guild, panel, lifecycle);
        invalidate(guild);
    }

    public void saveLifecycle(String guild, String panel, PanelLifecycle lifecycle) {
        repository.savePanelLifecycle(guild, panel, lifecycle);
        invalidate(guild);
    }

    public void save(String guild, Settings settings) {
        repository.saveSettings(guild, settings);
        invalidate(guild);
    }

    public void delete(String guild, String panel) {
        repository.deletePanel(guild, panel);
        invalidate(guild);
    }

    public void invalidate(String guild) {
        synchronized (snapshots) {
            snapshots.remove(guild);
        }
    }

    public Change choose(Snapshot snapshot, Panel panel, Set<String> held, Set<String> selected, boolean button) {
        var panels = snapshot.availablePanels();
        var change = rules.choose(panel, panels, snapshot.settings(), held, selected, button);
        require(SelfRoleRuleEngine.managedRoles(panels).containsAll(change.remove()), "conflict");
        return change;
    }

    public Change reconcile(Snapshot snapshot, Set<String> held) {
        return rules.reconcile(snapshot.availablePanels(), snapshot.settings(), held);
    }

    public Map<String, Integer> capacities(Snapshot snapshot, Set<String> additions) {
        Map<String, Integer> limits = new LinkedHashMap<>();
        snapshot.availablePanels().forEach(panel -> panel.items().forEach(item -> {
            if (item.enabled() && item.capacity() > 0 && additions.contains(item.roleId())) {
                limits.merge(item.roleId(), item.capacity(), Math::min);
            }
        }));
        return limits;
    }

    public SelfRoleRepository repository() {
        return repository;
    }
}
