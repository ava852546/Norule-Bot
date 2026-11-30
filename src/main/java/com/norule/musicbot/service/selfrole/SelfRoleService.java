package com.norule.musicbot.service.selfrole;

import com.norule.musicbot.domain.selfrole.SelfRoleConfig.*;
import com.norule.musicbot.domain.selfrole.SelfRoleRuleEngine;
import com.norule.musicbot.domain.selfrole.SelfRoleRuleEngine.Change;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.norule.musicbot.domain.selfrole.SelfRoleConfig.require;

public final class SelfRoleService {
    public record Snapshot(List<Panel> panels, Settings settings) {
        public Panel panel(String id) {
            return panels.stream().filter(panel -> panel.id().equals(id)).findFirst().orElseThrow(() -> new Rejected("not_found"));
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
        Snapshot loaded = new Snapshot(repository.panels(guild), repository.settings(guild));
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
                    channel.equals(panel.channelId()) && !panel.messageId().isEmpty()
                            && (messages.isEmpty() || messages.contains(panel.messageId())));
        }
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
        var change = rules.choose(panel, snapshot.panels(), snapshot.settings(), held, selected, button);
        require(SelfRoleRuleEngine.managedRoles(snapshot.panels()).containsAll(change.remove()), "conflict");
        return change;
    }

    public Change reconcile(Snapshot snapshot, Set<String> held) {
        return rules.reconcile(snapshot.panels(), snapshot.settings(), held);
    }

    public Map<String, Integer> capacities(Snapshot snapshot, Set<String> additions) {
        Map<String, Integer> limits = new LinkedHashMap<>();
        snapshot.panels().forEach(panel -> panel.items().forEach(item -> {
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
