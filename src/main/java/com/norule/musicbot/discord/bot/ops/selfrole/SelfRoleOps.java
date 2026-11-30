package com.norule.musicbot.discord.bot.ops.selfrole;

import com.norule.musicbot.domain.selfrole.SelfRoleConfig.*;
import com.norule.musicbot.domain.selfrole.SelfRoleRuleEngine;
import com.norule.musicbot.domain.selfrole.SelfRoleRuleEngine.Change;
import com.norule.musicbot.service.selfrole.SelfRoleRepository;
import com.norule.musicbot.service.selfrole.SelfRoleService;
import com.norule.musicbot.service.selfrole.SelfRoleService.Snapshot;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.requests.ErrorResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import net.dv8tion.jda.api.entities.UserSnowflake;

import static com.norule.musicbot.domain.selfrole.SelfRoleConfig.MAX_PANELS;
import static com.norule.musicbot.domain.selfrole.SelfRoleConfig.require;

public final class SelfRoleOps implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(SelfRoleOps.class);
    private static final int REST_SECONDS = 5;
    private final SelfRolePermissionValidator permissions = new SelfRolePermissionValidator();
    private final SelfRolePanelService messages = new SelfRolePanelService();
    private final SelfRoleService service;
    private final ReentrantLock[] guildLocks = new ReentrantLock[128];
    private final AtomicBoolean maintenanceQueued = new AtomicBoolean();
    private final java.util.LinkedHashMap<MemberKey, Long> cooldowns = new java.util.LinkedHashMap<>();

    private record MemberKey(String guild, String member) {}
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(4, 4, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(64), Thread.ofPlatform().daemon().name("self-role-", 0).factory());
    private volatile long nextPrune;

    public SelfRoleOps(SelfRoleRepository repository) {
        this.service = new SelfRoleService(repository);
        Arrays.setAll(guildLocks, ignored -> new ReentrantLock(true));
    }

    public void submit(Runnable task) {
        try {
            workers.execute(task);
        } catch (RejectedExecutionException failure) {
            throw new Rejected("busy");
        }
    }

    @Override
    public void close() {
        workers.shutdownNow();
    }

    public void left(String guild) {
        service.invalidate(guild);
        synchronized (cooldowns) {
            cooldowns.keySet().removeIf(key -> key.guild().equals(guild));
        }
    }

    public Snapshot view(Guild guild) {
        return locked(guild, () -> service.snapshot(guild.getId()));
    }

    public Set<String> status(Guild guild, String memberId) {
        return locked(guild, () -> {
            var held = new HashSet<>(rolesOf(member(guild, memberId)));
            held.retainAll(SelfRoleRuleEngine.managedRoles(service.snapshot(guild.getId()).panels()));
            return held;
        });
    }

    public List<Role> assignable(Member actor) {
        permissions.manager(actor);
        Guild guild = actor.getGuild();
        return guild.getRoles().stream().filter(role -> {
            try {
                permissions.target(guild, actor, role.getId());
                return true;
            } catch (Rejected ignored) {
                return false;
            }
        }).toList();
    }

    public Panel create(Member actor, Panel draft) {
        permissions.manager(actor);
        Guild guild = actor.getGuild();
        return locked(guild, () -> createLocked(actor, draft));
    }

    private Panel createLocked(Member actor, Panel draft) {
        Guild guild = actor.getGuild();
        var panels = service.snapshot(guild.getId()).panels();
        require(panels.stream().noneMatch(panel -> panel.id().equals(draft.id())), "exists");
        require(panels.size() < MAX_PANELS, "panel_limit");
        validatePanel(actor, draft);
        Panel created = draft.binding(1, draft.channelId(), "");
        service.save(guild.getId(), created);
        return created;
    }

    public Panel edit(Member actor, String id, int version, Function<Panel, Panel> edit) {
        permissions.manager(actor);
        Guild guild = actor.getGuild();
        return locked(guild, () -> {
            Panel old = service.snapshot(guild.getId()).panel(id);
            require(version == 0 || old.version() == version, "stale");
            checkHierarchy(guild, actor, old);
            Panel draft = edit.apply(old);
            require(id.equals(draft.id()), "invalid");
            validatePanel(actor, draft);
            boolean sameChannel = old.channelId().equals(draft.channelId());
            Panel saved = draft.binding(old.version() + 1, draft.channelId(), sameChannel ? old.messageId() : "");
            service.save(guild.getId(), saved);
            if (!sameChannel || !saved.enabled()) messages.retire(guild, old);
            return saved;
        });
    }

    public Panel clone(Member actor, String source, String id, String name) {
        permissions.manager(actor);
        Guild guild = actor.getGuild();
        return locked(guild, () -> {
            Panel old = service.snapshot(guild.getId()).panel(source);
            return createLocked(actor, old.configured(id, name, old.enabled(), old.items()).binding(1, "", ""));
        });
    }

    public Panel toggle(Member actor, String id, boolean active) {
        permissions.manager(actor);
        Guild guild = actor.getGuild();
        return locked(guild, () -> {
            Panel old = service.snapshot(guild.getId()).panel(id);
            checkHierarchy(guild, actor, old);
            if (old.enabled() == active) return old;
            Panel saved = old.configured(id, old.name(), active, old.items())
                    .binding(old.version() + 1, old.channelId(), old.messageId());
            service.save(guild.getId(), saved);
            if (!active) messages.retire(guild, old);
            return saved;
        });
    }

    public void delete(Member actor, String id) {
        permissions.manager(actor);
        Guild guild = actor.getGuild();
        locked(guild, () -> {
            Panel old = service.snapshot(guild.getId()).panel(id);
            checkHierarchy(guild, actor, old);
            service.delete(guild.getId(), id);
            messages.retire(guild, old);
            return null;
        });
    }

    public Panel publish(Member actor, String id, String channelId, Function<String, String> text) {
        permissions.manager(actor);
        Guild guild = actor.getGuild();
        return locked(guild, () -> {
            Panel old = service.snapshot(guild.getId()).panel(id);
            checkHierarchy(guild, actor, old);
            Panel clean = missingRolesDisabled(guild, old);
            String channel = channelId.isBlank() ? old.channelId() : channelId;
            boolean sameChannel = old.channelId().equals(channel);
            Panel staged = clean.binding(old.version() + 1, channel, sameChannel ? old.messageId() : "");
            validatePanel(actor, staged);
            var published = messages.publish(guild, actor, staged, text);
            Panel saved = staged.binding(staged.version(), channel, published.getId());
            try {
                service.save(guild.getId(), saved);
            } catch (RuntimeException failure) {
                if (!published.getId().equals(old.messageId())) messages.retire(guild, saved);
                throw failure;
            }
            if (!sameChannel) messages.retire(guild, old);
            return saved;
        });
    }

    private static Panel missingRolesDisabled(Guild guild, Panel panel) {
        var items = panel.items().stream().map(item -> guild.getRoleById(item.roleId()) == null
                ? new Item(item.roleId(), item.label(), item.style(), item.emoji(), false, item.capacity()) : item).toList();
        return panel.configured(panel.id(), panel.name(), panel.enabled(), items);
    }

    public Settings configure(Member actor, Function<Settings, Settings> edit) {
        permissions.manager(actor);
        Guild guild = actor.getGuild();
        return locked(guild, () -> {
            Snapshot snapshot = service.snapshot(guild.getId());
            Settings old = snapshot.settings();
            Settings proposed = edit.apply(old);
            require(proposed.revision() == old.revision(), "stale");
            Set<String> configured = new HashSet<>();
            snapshot.panels().forEach(panel -> panel.items().forEach(item -> configured.add(item.roleId())));
            proposed.groups().stream().filter(group -> !old.groups().contains(group)).forEach(group -> {
                require(configured.containsAll(group.roleIds()), "missing_role");
                group.roleIds().forEach(role -> permissions.target(guild, actor, role));
            });
            proposed.rules().stream().filter(rule -> !old.rules().contains(rule)).forEach(rule -> {
                require(configured.contains(rule.roleId()), "missing_role");
                permissions.target(guild, actor, rule.roleId());
                require(rule.requires().stream().allMatch(role -> guild.getRoleById(role) != null
                        && !guild.getRoleById(role).isPublicRole()), "missing_role");
            });
            old.groups().stream().filter(group -> !proposed.groups().contains(group))
                    .flatMap(group -> group.roleIds().stream()).forEach(role -> checkHierarchy(guild, actor, role));
            old.rules().stream().filter(rule -> !proposed.rules().contains(rule))
                    .forEach(rule -> checkHierarchy(guild, actor, rule.roleId()));
            if (proposed.removeUnqualified() != old.removeUnqualified()) {
                Stream.concat(old.rules().stream(), proposed.rules().stream()).map(Rule::roleId).distinct()
                        .forEach(role -> checkHierarchy(guild, actor, role));
            }
            var saved = new Settings(old.revision() + 1, proposed.globalLimit(), proposed.retentionDays(),
                    proposed.removeUnqualified(), proposed.groups(), proposed.rules(), proposed.cooldownSeconds());
            service.save(guild.getId(), saved);
            return saved;
        });
    }

    public List<SelfRoleRepository.Audit> audit(Member actor, String memberId, String roleId, long since, int limit) {
        permissions.manager(actor);
        return service.repository().audit(actor.getGuild().getId(), memberId, roleId, since, limit);
    }

    public SelfRoleRepository.Totals totals(Member actor, long since) {
        permissions.manager(actor);
        return service.repository().totals(actor.getGuild().getId(), since);
    }

    public String apply(Guild guild, String memberId, String interactionId, String channelId, String messageId,
                        String id, int version, boolean button, Set<String> selected) {
        return locked(guild, () -> {
            Snapshot snapshot = service.snapshot(guild.getId());
            Panel panel = snapshot.panel(id);
            require(panel.enabled() && panel.version() == version && channelId.equals(panel.channelId())
                    && messageId.equals(panel.messageId()) && button == (panel.layout() == Layout.BUTTONS), "stale");
            require(panel.roleIds().containsAll(selected), "stale");
            require(!service.repository().hasPending(guild.getId(), memberId), "pending");
            rateLimit(guild.getId(), memberId, snapshot.settings().cooldownSeconds());
            Member member = member(guild, memberId);
            require(!member.getUser().isBot() && !member.isPending() && !member.isTimedOut(), "permission");
            Set<String> held = rolesOf(member);
            Change change = service.choose(snapshot, panel, held, selected, button);
            if (change.empty()) return "unchanged";
            var limits = service.capacities(snapshot, change.add());
            if (!limits.isEmpty()) {
                require(service.repository().pending(guild.getId(), 1).isEmpty(), "capacity_unknown");
                var counts = roleCounts(guild);
                limits.forEach((role, limit) -> {
                    require(counts.contains(role), "capacity_unknown");
                    require(counts.get(role) < limit, "capacity");
                });
            }
            return execute(guild, memberId, interactionId, id, change);
        });
    }

    private void rateLimit(String guild, String member, int seconds) {
        if (seconds == 0) return;
        var key = new MemberKey(guild, member);
        long now = System.nanoTime();
        synchronized (cooldowns) {
            if (cooldowns.containsKey(key)) require(now - cooldowns.get(key) >= 0, "cooldown");
            cooldowns.remove(key);
            if (cooldowns.size() >= 4096) cooldowns.pollFirstEntry();
            cooldowns.put(key, now + TimeUnit.SECONDS.toNanos(seconds));
        }
    }

    private static net.dv8tion.jda.api.entities.RoleMemberCounts roleCounts(Guild guild) {
        try {
            return guild.retrieveRoleMemberCounts().timeout(REST_SECONDS, TimeUnit.SECONDS).complete();
        } catch (RuntimeException failure) {
            throw new Rejected("capacity_unknown");
        }
    }

    private String execute(Guild guild, String memberId, String operationId, String panel, Change change) {
        var removal = change.remove().stream().sorted().map(role -> permissions.target(guild, null, role)).toList();
        var additions = change.add().stream().sorted().map(role -> permissions.target(guild, null, role)).toList();
        var operation = new SelfRoleRepository.Operation(operationId, guild.getId(), memberId, panel, change,
                System.currentTimeMillis());
        require(service.repository().begin(operation), "duplicate");
        // Role-specific edits preserve unrelated roles even if an administrator edits the member concurrently.
        // Remove conflicting roles before any grants. Failed or ambiguous requests are reconciled from Discord.
        long deadline = System.currentTimeMillis() + 35_000;
        UserSnowflake user = UserSnowflake.fromId(memberId);
        try {
            for (Role role : removal) changeRole(guild, user, role, false, deadline);
            for (Role role : additions) changeRole(guild, user, role, true, deadline);
        } catch (RuntimeException failure) {
            LOGGER.warn("Self-role update interrupted guild={} operation={} reason={}", guild.getId(), operationId,
                    failure.getClass().getSimpleName());
            // Leave the journal pending; an ambiguous network result may arrive after this worker returns.
            throw new Rejected("pending");
        }
        Set<String> actual;
        try {
            actual = rolesOf(member(guild, memberId));
            service.repository().finish(operation, actual);
        } catch (RuntimeException failure) {
            throw new Rejected("pending");
        }
        require(actual.containsAll(change.add()) && change.remove().stream().noneMatch(actual::contains), "partial");
        if (change.remove().isEmpty()) return "added";
        return change.add().isEmpty() ? "removed" : "changed";
    }

    private void changeRole(Guild guild, UserSnowflake user, Role role, boolean add, long deadline) {
        require(!Thread.currentThread().isInterrupted() && System.currentTimeMillis() < deadline, "pending");
        var current = permissions.target(guild, null, role.getId());
        var request = add ? guild.addRoleToMember(user, current) : guild.removeRoleFromMember(user, current);
        request.reason("NoRule Self Role").deadline(Math.min(deadline, System.currentTimeMillis() + REST_SECONDS * 1000L))
                .setCheck(() -> {
                    try {
                        permissions.target(guild, null, role.getId());
                        return !workers.isShutdown();
                    } catch (Rejected failure) {
                        return false;
                    }
                }).complete();
    }

    public void bindingDeleted(Guild guild, String channel, Set<String> messageIds) {
        if (!service.mayHaveBinding(guild.getId(), channel, messageIds)) return;
        maintenanceEvent(guild, () -> {
            for (Panel panel : service.snapshot(guild.getId()).panels()) {
                if (channel.equals(panel.channelId()) && !panel.messageId().isEmpty()
                        && (messageIds.isEmpty() || messageIds.contains(panel.messageId()))) {
                    service.save(guild.getId(), panel.binding(panel.version() + 1, channel, ""));
                }
            }
        });
    }

    public void roleDeleted(Guild guild, String role) {
        maintenanceEvent(guild, () -> {
            for (Panel panel : service.snapshot(guild.getId()).panels()) {
                if (!panel.roleIds().contains(role)) continue;
                Panel repaired = missingRolesDisabled(guild, panel);
                service.save(guild.getId(), repaired.binding(panel.version() + 1, panel.channelId(), panel.messageId()));
                messages.retire(guild, panel);
            }
        });
    }

    private void maintenanceEvent(Guild guild, Runnable work) {
        try {
            submit(() -> {
                try {
                    locked(guild, () -> {
                        work.run();
                        return null;
                    });
                } catch (RuntimeException failure) {
                    LOGGER.debug("Self-role event maintenance failed guild={} reason={}", guild.getId(),
                            failure.getClass().getSimpleName());
                }
            });
        } catch (Rejected failure) {
            LOGGER.debug("Self-role event maintenance queue full guild={}", guild.getId());
        }
    }

    public void memberRolesChanged(Guild guild, String memberId, Set<String> changedRoles) {
        if (!service.mayReconcile(guild.getId(), changedRoles)) return;
        try {
            submit(() -> {
                try {
                    locked(guild, () -> {
                        Snapshot snapshot = service.snapshot(guild.getId());
                        if (!snapshot.settings().removeUnqualified()
                                || service.repository().hasPending(guild.getId(), memberId)) return null;
                        Change change = service.reconcile(snapshot, rolesOf(member(guild, memberId)));
                        if (!change.empty()) execute(guild, memberId, UUID.randomUUID().toString(), "", change);
                        return null;
                    });
                } catch (Rejected failure) {
                    LOGGER.debug("Self-role prerequisite reconciliation skipped guild={} reason={}", guild.getId(), failure.code());
                } catch (RuntimeException failure) {
                    LOGGER.warn("Self-role prerequisite reconciliation failed guild={} reason={}", guild.getId(),
                            failure.getClass().getSimpleName());
                }
            });
        } catch (Rejected failure) {
            LOGGER.warn("Self-role prerequisite reconciliation queue full guild={}", guild.getId());
        }
    }

    public void maintain(JDA jda) {
        if (jda == null || jda.getStatus() != JDA.Status.CONNECTED || !maintenanceQueued.compareAndSet(false, true)) return;
        try {
            submit(() -> {
                try {
                    long now = System.currentTimeMillis();
                    for (var operation : service.repository().due(now, 8)) {
                        if (Thread.currentThread().isInterrupted()) break;
                        Guild guild = jda.getGuildById(operation.guildId());
                        if (guild == null) {
                            service.repository().defer(operation, now + TimeUnit.HOURS.toMillis(6));
                            continue;
                        }
                        try {
                            locked(guild, () -> {
                                service.repository().finish(operation, actualRoles(guild, operation.memberId()));
                                return null;
                            });
                        } catch (RuntimeException failure) {
                            service.repository().defer(operation, now + TimeUnit.MINUTES.toMillis(2));
                            LOGGER.debug("Self-role operation still pending guild={} operation={}", operation.guildId(), operation.id());
                        }
                    }
                    if (now >= nextPrune) {
                        service.repository().prune(now);
                        nextPrune = now + TimeUnit.HOURS.toMillis(12);
                    }
                } catch (RuntimeException failure) {
                    LOGGER.warn("Self-role maintenance failed reason={}", failure.getClass().getSimpleName());
                } finally {
                    maintenanceQueued.set(false);
                }
            });
        } catch (Rejected failure) {
            maintenanceQueued.set(false);
        }
    }

    private static Set<String> actualRoles(Guild guild, String id) {
        try {
            return rolesOf(member(guild, id));
        } catch (ErrorResponseException failure) {
            if (failure.getErrorResponse() == ErrorResponse.UNKNOWN_MEMBER) return Set.of();
            throw failure;
        }
    }

    private void validatePanel(Member actor, Panel panel) {
        Guild guild = actor.getGuild();
        for (Item item : panel.items()) {
            SelfRolePanelService.validateEmoji(item);
            if (item.enabled()) permissions.target(guild, actor, item.roleId());
            checkHierarchy(guild, actor, item.roleId());
        }
        if (!panel.channelId().isEmpty()) messages.channel(guild, actor, panel.channelId());
    }

    private static void checkHierarchy(Guild guild, Member actor, Panel panel) {
        for (Item item : panel.items()) checkHierarchy(guild, actor, item.roleId());
    }

    private static void checkHierarchy(Guild guild, Member actor, String roleId) {
        Role role = guild.getRoleById(roleId);
        require(role == null || actor.canInteract(role), "protected_role");
    }

    private static Member member(Guild guild, String id) {
        return guild.retrieveMemberById(id).useCache(false).timeout(REST_SECONDS, TimeUnit.SECONDS).complete();
    }

    private static Set<String> rolesOf(Member member) {
        return member.getRoles().stream().map(Role::getId).collect(Collectors.toUnmodifiableSet());
    }

    private <T> T locked(Guild guild, Supplier<T> action) {
        ReentrantLock lock = guildLocks[(guild.getId().hashCode() & Integer.MAX_VALUE) % guildLocks.length];
        try {
            require(lock.tryLock(5, TimeUnit.SECONDS), "busy");
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new Rejected("busy");
        }
        try {
            return action.get();
        } finally {
            lock.unlock();
        }
    }
}
