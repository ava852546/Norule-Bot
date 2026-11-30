package com.norule.musicbot.domain.selfrole;

import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static com.norule.musicbot.domain.selfrole.SelfRoleConfig.*;

public final class SelfRoleRuleEngine {
    public record Change(Set<String> add, Set<String> remove) {
        public Change {
            add = Set.copyOf(add);
            remove = Set.copyOf(remove);
        }
        public boolean empty() { return add.isEmpty() && remove.isEmpty(); }
    }

    public Change choose(Panel panel, Collection<Panel> panels, Settings settings,
                         Set<String> held, Set<String> selected, boolean button) {
        Set<String> offered = panel.roleIds();
        require(offered.containsAll(selected) && (!button || selected.size() == 1), "stale");
        Set<String> target = new HashSet<>(held);
        switch (panel.mode()) {
            case ADD_ONLY -> target.addAll(selected);
            case REMOVE_ONLY -> target.removeAll(selected);
            case TOGGLE -> {
                for (String role : selected) if (!target.remove(role)) target.add(role);
            }
            case SINGLE, MULTIPLE -> {
                if (button) {
                    String role = selected.iterator().next();
                    if (!target.remove(role)) {
                        if (panel.mode() == Mode.SINGLE) target.removeAll(offered);
                        target.add(role);
                    }
                } else {
                    target.removeAll(offered);
                    target.addAll(selected);
                }
            }
        }
        Set<String> requested = difference(target, held);
        for (Group group : settings.groups()) enforceGroup(group, held, target, requested);
        if (settings.removeUnqualified()) removeUnqualified(settings, managedRoles(panels), target, requested);
        Set<String> existing = difference(target, requested);
        for (Rule rule : settings.rules()) {
            if (requested.contains(rule.roleId())) {
                require(matches(rule, existing) && matches(rule, target), "prerequisite");
            }
        }
        for (Panel other : panels) {
            if (other.enabled()) enforceCount(other.roleIds(), held, target, other.min(), other.max(), "panel_limit");
        }
        if (settings.globalLimit() > 0) {
            enforceCount(managedRoles(panels), held, target, 0, settings.globalLimit(), "global_limit");
        }
        return new Change(difference(target, held), difference(held, target));
    }

    public Change reconcile(Collection<Panel> panels, Settings settings, Set<String> held) {
        Set<String> target = new HashSet<>(held);
        if (settings.removeUnqualified()) removeUnqualified(settings, managedRoles(panels), target, Set.of());
        return new Change(Set.of(), difference(held, target));
    }

    public static Set<String> managedRoles(Collection<Panel> panels) {
        Set<String> result = new HashSet<>();
        panels.stream().filter(Panel::enabled).forEach(panel -> result.addAll(panel.roleIds()));
        return result;
    }

    private static void enforceGroup(Group group, Set<String> held, Set<String> target, Set<String> requested) {
        long incoming = requested.stream().filter(group.roleIds()::contains).count();
        long size = group.roleIds().stream().filter(target::contains).count();
        if (incoming == 0 || size <= group.max()) return;
        require(group.conflict() == Conflict.REPLACE && incoming <= group.max(), "conflict");
        List<String> replace = group.roleIds().stream().filter(held::contains).filter(target::contains).sorted()
                .limit(size - group.max()).toList();
        target.removeAll(replace);
    }

    private static void enforceCount(Set<String> roles, Set<String> held, Set<String> target,
                                     int min, int max, String key) {
        long before = roles.stream().filter(held::contains).count();
        long after = roles.stream().filter(target::contains).count();
        boolean adds = roles.stream().anyMatch(role -> target.contains(role) && !held.contains(role));
        require((after >= min || after >= before) && (after <= max || !adds), key);
    }

    private static void removeUnqualified(Settings settings, Set<String> managed, Set<String> target,
                                          Set<String> requested) {
        boolean changed;
        do {
            changed = false;
            for (Rule rule : settings.rules()) {
                if (managed.contains(rule.roleId()) && !requested.contains(rule.roleId())
                        && target.contains(rule.roleId()) && !matches(rule, target)) {
                    changed |= target.remove(rule.roleId());
                }
            }
        } while (changed);
    }

    private static boolean matches(Rule rule, Set<String> roles) {
        return switch (rule.condition()) {
            case ALL -> roles.containsAll(rule.requires());
            case ANY -> rule.requires().stream().anyMatch(roles::contains);
            case NONE -> rule.requires().stream().noneMatch(roles::contains);
        };
    }

    private static Set<String> difference(Set<String> left, Set<String> right) {
        var result = new HashSet<>(left);
        result.removeAll(right);
        return result;
    }
}
