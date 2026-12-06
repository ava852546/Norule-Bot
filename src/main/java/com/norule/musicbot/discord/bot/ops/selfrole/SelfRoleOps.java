package com.norule.musicbot.discord.bot.ops.selfrole;

import com.norule.musicbot.discord.bot.service.roles.DiscordRolePermissions;
import com.norule.musicbot.discord.bot.service.roles.RoleAssignmentFailure;
import com.norule.musicbot.domain.selfrole.SelfRoleConfig.*;
import com.norule.musicbot.domain.selfrole.SelfRoleRuleEngine;
import com.norule.musicbot.domain.selfrole.SelfRoleRuleEngine.Change;
import com.norule.musicbot.service.selfrole.SelfRoleRepository;
import com.norule.musicbot.service.selfrole.SelfRoleRepository.PanelLifecycle;
import com.norule.musicbot.service.selfrole.SelfRoleRepository.PanelMessage;
import com.norule.musicbot.service.selfrole.SelfRoleService;
import com.norule.musicbot.service.selfrole.SelfRoleService.Snapshot;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.channel.middleman.GuildMessageChannel;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.requests.ErrorResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static com.norule.musicbot.domain.selfrole.SelfRoleConfig.MAX_PANELS;
import static com.norule.musicbot.domain.selfrole.SelfRoleConfig.require;
import static com.norule.musicbot.service.selfrole.SelfRoleService.matchesBinding;

public final class SelfRoleOps implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(SelfRoleOps.class);
    private static final int REST_SECONDS = 5;
    private final DiscordRolePermissions permissions = new DiscordRolePermissions();
    private final SelfRolePanelService messages = new SelfRolePanelService();
    private final SelfRoleService service;
    private final SelfRolePanelCleanup panelCleanup;
    private final ReentrantLock[] guildLocks = new ReentrantLock[128];
    private final AtomicBoolean maintenanceQueued = new AtomicBoolean();
    private final AtomicBoolean panelCleanupQueued = new AtomicBoolean();
    private final AtomicBoolean panelCleanupRequested = new AtomicBoolean();
    private final Set<String> sendingPanel = ConcurrentHashMap.newKeySet();
    private final java.util.LinkedHashMap<MemberKey, Long> cooldowns = new java.util.LinkedHashMap<>();
    private final LinkedHashMap<MaintenanceFailure, FailureLog> maintenanceFailures = new LinkedHashMap<>();

    private record MemberKey(String guild, String member) {}
    private record MaintenanceFailure(String phase, String guildId, String cause) {}
    private record FailureLog(long nextLog, long suppressed) {}
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(4, 4, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(64), Thread.ofPlatform().daemon().name("self-role-", 0).factory());
    private volatile long nextPrune;

    public SelfRoleOps(SelfRoleRepository repository) {
        this.service = new SelfRoleService(repository);
        this.panelCleanup = new SelfRolePanelCleanup(service, messages);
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
            held.retainAll(SelfRoleRuleEngine.managedRoles(service.snapshot(guild.getId()).availablePanels()));
            return held;
        });
    }

    public List<Role> assignable(Member actor) {
        permissions.manager(actor);
        Guild guild = actor.getGuild();
        return guild.getRoles().stream().filter(role -> {
            try {
                permissions.target(guild, actor, role.getIdLong());
                return true;
            } catch (RoleAssignmentFailure unavailable) {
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
        validateItems(actor, draft);
        if (!draft.channelId().isEmpty()) messages.channel(guild, actor, draft.channelId());
        Panel created = draft.binding(1, draft.channelId(), "");
        service.save(guild.getId(), created);
        return created;
    }

    public Panel edit(Member actor, String id, int version, Function<Panel, Panel> edit,
                      Function<String, String> text) {
        return update(actor, id, version, edit, false, true, text);
    }

    public Panel clone(Member actor, String source, String id, String name) {
        permissions.manager(actor);
        Guild guild = actor.getGuild();
        return locked(guild, () -> {
            var snapshot = service.snapshot(guild.getId());
            Panel old = snapshot.panel(source);
            require(!snapshot.lifecycle(source).deleting(), "deleting");
            return createLocked(actor, old.configured(id, name, old.enabled(), old.items()).binding(1, "", ""));
        });
    }

    public Panel toggle(Member actor, String id, boolean active, Function<String, String> text) {
        return update(actor, id, 0, old -> old.configured(id, old.name(), active, old.items()), false, active, text);
    }

    public boolean delete(Member actor, String id, int version) {
        permissions.manager(actor);
        Guild guild = actor.getGuild();
        boolean complete = locked(guild, () -> {
            var snapshot = service.snapshot(guild.getId());
            Panel old = snapshot.findPanel(id);
            if (old == null) return true;
            require(version == 0 || old.version() == version, "stale");
            checkHierarchy(guild, actor, old);
            return panelCleanup.request(guild.getId(), old, snapshot.lifecycle(id), actor.getId());
        });
        if (!complete) maintainPanelCleanup(guild.getJDA());
        return complete;
    }

    public void retryCleanup(Member actor, String id) {
        permissions.manager(actor);
        Guild guild = actor.getGuild();
        locked(guild, () -> {
            var snapshot = service.snapshot(guild.getId());
            checkHierarchy(guild, actor, snapshot.panel(id));
            panelCleanup.retry(guild.getId(), id, snapshot.lifecycle(id), actor.getId());
            return null;
        });
        maintainPanelCleanup(guild.getJDA());
    }

    public Panel publish(Member actor, String id, String channelId, Function<String, String> text) {
        return update(actor, id, 0, old -> old.binding(old.version(),
                channelId.isBlank() ? old.channelId() : channelId, ""), true, true, text);
    }

    public Panel publish(Member actor, Panel draft, Function<String, String> text) {
        return update(actor, draft.id(), draft.version(), old -> draft, true, true, text);
    }

    private Panel update(Member actor, String id, int version, Function<Panel, Panel> edit, boolean publish,
                         boolean validateRoles, Function<String, String> text) {
        permissions.manager(actor);
        Guild guild = actor.getGuild();
        return locked(guild, () -> {
            var snapshot = service.snapshot(guild.getId());
            Panel old = snapshot.panel(id);
            PanelLifecycle state = snapshot.lifecycle(id);
            require(!state.deleting(), "deleting");
            require(version == 0 || old.version() == version, "stale");
            checkHierarchy(guild, actor, old);
            Panel draft = edit.apply(old);
            require(id.equals(draft.id()), "invalid");
            if (publish) draft = missingRolesDisabled(guild, draft);
            if (validateRoles) validateItems(actor, draft);
            if (publish && draft.enabled()) {
                require(!draft.roleIds().isEmpty(), "empty");
                require(draft.roleIds().size() >= draft.min(), "panel_limit");
            }
            return synchronize(guild, actor, old, draft, state, publish, text);
        });
    }

    private Panel synchronize(Guild guild, Member actor, Panel old, Panel draft, PanelLifecycle state,
                              boolean publish, Function<String, String> text) {
        String guildId = guild.getId();
        String channel = draft.channelId();
        boolean bound = !old.messageId().isEmpty();
        boolean moved = !old.channelId().equals(channel);
        if (bound && moved) require(!channel.isEmpty(), "channel");
        if (moved && !channel.isEmpty()) messages.channel(guild, actor, channel);
        if (!moved && bound && guild.getGuildChannelById(channel) instanceof GuildMessageChannel current) {
            require(current.canTalk(actor), "channel");
        }
        Panel staged = draft.binding(old.version() + 1, channel, bound && !moved ? old.messageId() : "");
        if (bound && !moved) {
            if (messages.edit(guild, staged, text)) {
                service.save(guildId, staged);
                return staged;
            }
            staged = staged.binding(staged.version(), channel, "");
            state = new PanelLifecycle(true, "", state.cleanup());
            service.save(guildId, old.binding(old.version() + 1, old.channelId(), ""), state);
            SelfRolePanelCleanup.log("BINDING_INVALIDATED", guildId, old.id(),
                    SelfRolePanelCleanup.binding(old, actor.getId()), "message_missing");
        }
        if (!publish && !(bound && moved)) {
            service.save(guildId, staged, state);
            return staged;
        }
        return sendPanel(guild, actor, old, staged, state, bound && moved, text);
    }

    private Panel sendPanel(Guild guild, Member actor, Panel old, Panel staged, PanelLifecycle state,
                            boolean retire, Function<String, String> text) {
        String guildId = guild.getId();
        sendingPanel.add(guildId);
        try {
            var published = messages.send(guild, actor, staged, text);
            Panel saved = staged.binding(staged.version(), staged.channelId(), published.getId());
            var previous = SelfRolePanelCleanup.binding(old, actor.getId());
            var retired = retire ? Stream.concat(state.cleanup().stream(), Stream.of(previous)).toList() : state.cleanup();
            try {
                service.save(guildId, saved, new PanelLifecycle(false, "", retired));
            } catch (RuntimeException failure) {
                recoverUncommittedMessage(guild, published, saved, state, actor.getId());
                throw failure;
            }
            if (retire) {
                SelfRolePanelCleanup.log("BINDING_INVALIDATED", guildId, old.id(), previous, "channel_changed");
                maintainPanelCleanup(guild.getJDA());
            }
            return saved;
        } finally {
            sendingPanel.remove(guildId);
        }
    }

    private void recoverUncommittedMessage(Guild guild, Message published, Panel saved, PanelLifecycle state, String actor) {
        var job = SelfRolePanelCleanup.binding(saved, actor);
        try {
            var jobs = Stream.concat(state.cleanup().stream(), Stream.of(job)).toList();
            service.saveLifecycle(guild.getId(), saved.id(), new PanelLifecycle(state.messageLost(), "", jobs));
            maintainPanelCleanup(guild.getJDA());
        } catch (RuntimeException storageFailure) {
            try {
                messages.deleteOwned(published);
            } catch (RuntimeException discordFailure) {
                SelfRolePanelCleanup.log("DELETE_FAILED", guild.getId(), saved.id(), job, "publish_commit_failed");
            }
        }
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
                group.roleIds().forEach(role -> permissions.target(guild, actor, Long.parseUnsignedLong(role)));
            });
            proposed.rules().stream().filter(rule -> !old.rules().contains(rule)).forEach(rule -> {
                require(configured.contains(rule.roleId()), "missing_role");
                permissions.target(guild, actor, Long.parseUnsignedLong(rule.roleId()));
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
            Panel panel = snapshot.findPanel(id);
            require(panel != null && !snapshot.lifecycle(id).deleting() && panel.enabled() && panel.version() == version
                    && channelId.equals(panel.channelId()) && messageId.equals(panel.messageId())
                    && button == (panel.layout() == Layout.BUTTONS), "panel_expired");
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
            return execute(guild, member, interactionId, id, change);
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

    private String execute(Guild guild, Member member, String operationId, String panel, Change change) {
        String memberId = member.getId();
        var removal = change.remove().stream().sorted().map(role -> permissions.target(guild, null, Long.parseUnsignedLong(role))).toList();
        var additions = change.add().stream().sorted().map(role -> permissions.target(guild, null, Long.parseUnsignedLong(role))).toList();
        var operation = new SelfRoleRepository.Operation(operationId, guild.getId(), memberId, panel, change,
                System.currentTimeMillis());
        require(service.repository().begin(operation), "duplicate");
        // Role-specific edits preserve unrelated roles even if an administrator edits the member concurrently.
        // Remove conflicting roles before any grants. Failed or ambiguous requests are reconciled from Discord.
        long deadline = System.currentTimeMillis() + 35_000;
        try {
            for (Role role : removal) changeRole(guild, member, role, false, deadline);
            for (Role role : additions) changeRole(guild, member, role, true, deadline);
        } catch (RoleAssignmentFailure failure) {
            // Keep the journal pending so reconciliation can account for earlier or ambiguous changes.
            LOGGER.warn("Self-role update interrupted guild={} operation={} roleId={} reason={}",
                    guild.getId(), operationId, failure.roleId(), failure.reason());
            throw failure;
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

    private void changeRole(Guild guild, Member member, Role role, boolean add, long deadline) {
        require(!Thread.currentThread().isInterrupted() && System.currentTimeMillis() < deadline, "pending");
        var current = permissions.target(guild, null, role.getIdLong());
        var rejected = new AtomicReference<RoleAssignmentFailure>();
        try {
            var request = add ? guild.addRoleToMember(member, current) : guild.removeRoleFromMember(member, current);
            request.reason("NoRule Self Role").deadline(Math.min(deadline, System.currentTimeMillis() + REST_SECONDS * 1000L))
                    .setCheck(() -> {
                        if (workers.isShutdown()) return false;
                        try {
                            permissions.target(guild, null, role.getIdLong());
                            return true;
                        } catch (RoleAssignmentFailure blocked) {
                            rejected.set(blocked);
                            return false;
                        }
                    }).complete();
        } catch (RuntimeException failure) {
            RoleAssignmentFailure blocked = rejected.get();
            if (blocked != null) throw blocked;
            throw permissions.changeFailure(guild, member, current, failure);
        }
    }

    public void bindingDeleted(Guild guild, String channel, Set<String> messageIds) {
        String guildId = guild.getId();
        if (!sendingPanel.contains(guildId) && !service.mayHaveBinding(guildId, channel, messageIds)) return;
        maintenanceEvent(guild, () -> {
            var snapshot = service.snapshot(guildId);
            String reason = messageIds.isEmpty() ? "channel_deleted" : "message_deleted";
            for (Panel panel : snapshot.panels()) {
                PanelLifecycle state = snapshot.lifecycle(panel.id());
                for (var job : state.cleanup()) {
                    if (matchesBinding(channel, messageIds, job.channelId(), job.messageId())) {
                        panelCleanup.record(guildId, panel.id(), service.snapshot(guildId).lifecycle(panel.id()), job,
                                new SelfRolePanelCleanup.Result(reason, true, false));
                    }
                }
                if (!state.deleting() && matchesBinding(channel, messageIds, panel.channelId(), panel.messageId())) {
                    var current = service.snapshot(guildId).lifecycle(panel.id());
                    service.save(guildId, panel.binding(panel.version() + 1, channel, ""),
                            new PanelLifecycle(true, "", current.cleanup()));
                    SelfRolePanelCleanup.log("BINDING_INVALIDATED", guildId, panel.id(),
                            SelfRolePanelCleanup.binding(panel, ""), reason);
                }
            }
        });
    }

    public void cleanupExpiredMessage(Guild guild, Message message, String id, String actor) {
        maintenanceEvent(guild, () -> {
            var snapshot = service.snapshot(guild.getId());
            String channelId = message.getChannelId();
            var ids = Set.of(message.getId());
            boolean known = snapshot.panels().stream()
                    .anyMatch(panel -> matchesBinding(channelId, ids, panel.channelId(), panel.messageId()))
                    || snapshot.lifecycles().values().stream().flatMap(state -> state.cleanup().stream())
                    .anyMatch(job -> matchesBinding(channelId, ids, job.channelId(), job.messageId()));
            if (known || !SelfRolePanelService.owned(guild, message)) return;
            var binding = new PanelMessage(channelId, message.getId(), actor, 0, 0, "");
            try {
                messages.deleteOwned(message);
                SelfRolePanelCleanup.log("MESSAGE_DELETED", guild.getId(), id, binding, "expired_interaction");
            } catch (RuntimeException failure) {
                if (!(failure instanceof ErrorResponseException discord && SelfRolePanelService.gone(discord))) {
                    SelfRolePanelCleanup.log("DELETE_FAILED", guild.getId(), id, binding,
                            SelfRolePanelCleanup.classify(failure).reason());
                }
            }
        });
        maintainPanelCleanup(guild.getJDA());
    }

    public void roleDeleted(Guild guild, String role, Function<String, String> text) {
        maintenanceEvent(guild, () -> {
            for (Panel panel : service.snapshot(guild.getId()).availablePanels()) {
                if (!panel.roleIds().contains(role)) continue;
                Panel repaired = missingRolesDisabled(guild, panel)
                        .binding(panel.version() + 1, panel.channelId(), panel.messageId());
                if (panel.messageId().isEmpty() || messages.edit(guild, repaired, text)) {
                    service.save(guild.getId(), repaired);
                } else {
                    var state = service.snapshot(guild.getId()).lifecycle(panel.id());
                    service.save(guild.getId(), repaired.binding(repaired.version(), repaired.channelId(), ""),
                            new PanelLifecycle(true, "", state.cleanup()));
                    SelfRolePanelCleanup.log("BINDING_INVALIDATED", guild.getId(), panel.id(),
                            SelfRolePanelCleanup.binding(panel, ""), "message_missing");
                }
            }
        });
    }

    private void maintenanceEvent(Guild guild, Runnable work) {
        try {
            submit(() -> {
                try {
                    locked(guild.getId(), 30, () -> {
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
                        Member member = member(guild, memberId);
                        Change change = service.reconcile(snapshot, rolesOf(member));
                        if (!change.empty()) execute(guild, member, UUID.randomUUID().toString(), "", change);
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
        maintainPanelCleanup(jda);
        if (jda == null || jda.getStatus() != JDA.Status.CONNECTED || !maintenanceQueued.compareAndSet(false, true)) return;
        try {
            submit(() -> {
                long started = System.nanoTime();
                String phase = "load_operations";
                try {
                    long now = System.currentTimeMillis();
                    for (var operation : service.repository().due(now, 8)) {
                        if (Thread.currentThread().isInterrupted()) break;
                        maintainOperation(jda, operation, now);
                    }
                    if (now >= nextPrune) {
                        phase = "prune";
                        service.repository().prune(now);
                        nextPrune = now + TimeUnit.HOURS.toMillis(12);
                    }
                } catch (RuntimeException failure) {
                    logMaintenanceFailure(phase, null, null, "repository", null, started, failure);
                } finally {
                    maintenanceQueued.set(false);
                }
            });
        } catch (Rejected failure) {
            maintenanceQueued.set(false);
        }
    }

    private void maintainOperation(JDA jda, SelfRoleRepository.Operation operation, long now) {
        long started = System.nanoTime();
        String[] phase = {"find_guild"};
        try {
            Guild guild = jda.getGuildById(operation.guildId());
            if (guild == null) {
                phase[0] = "defer_unavailable_guild";
                service.repository().defer(operation, now + TimeUnit.HOURS.toMillis(6));
                return;
            }
            phase[0] = "lock_guild";
            locked(guild, () -> {
                phase[0] = "retrieve_member_roles";
                var held = actualRoles(guild, operation.memberId());
                phase[0] = "finish_operation";
                service.repository().finish(operation, held);
                return null;
            });
        } catch (RuntimeException failure) {
            logMaintenanceFailure(phase[0], operation.guildId(), operation.panel(), "reconcile", operation.id(), started, failure);
            if (Thread.currentThread().isInterrupted() || phase[0].equals("defer_unavailable_guild")) return;
            try {
                service.repository().defer(operation, now + TimeUnit.MINUTES.toMillis(2));
            } catch (RuntimeException deferFailure) {
                logMaintenanceFailure("defer_operation", operation.guildId(), operation.panel(), "reconcile",
                        operation.id(), started, deferFailure);
            }
        }
    }

    private void maintainPanelCleanup(JDA jda) {
        if (jda == null || jda.getStatus() != JDA.Status.CONNECTED || workers.isShutdown()) return;
        panelCleanupRequested.set(true);
        if (!panelCleanupQueued.compareAndSet(false, true)) return;
        try {
            submit(() -> {
                long started = System.nanoTime();
                try {
                    panelCleanupRequested.set(false);
                    long now = System.currentTimeMillis();
                    for (var work : service.repository().duePanelCleanup(now, 8)) {
                        if (Thread.currentThread().isInterrupted()) break;
                        long panelStarted = System.nanoTime();
                        try {
                            cleanPanelMessages(jda, work, now);
                        } catch (RuntimeException failure) {
                            logMaintenanceFailure("reconcile_panel_messages", work.guildId(), work.panelId(),
                                    "panel_cleanup", null, panelStarted, failure);
                        }
                    }
                } catch (RuntimeException failure) {
                    logMaintenanceFailure("load_panel_cleanup", null, null, "panel_cleanup", null, started, failure);
                } finally {
                    panelCleanupQueued.set(false);
                    if (panelCleanupRequested.get()) maintainPanelCleanup(jda);
                }
            });
        } catch (Rejected failure) {
            panelCleanupQueued.set(false);
        }
    }

    private void logMaintenanceFailure(String phase, String guildId, String panelId, String operation, String correlationId,
                                       long started, RuntimeException failure) {
        Throwable root = failure;
        while (root.getCause() != null && root.getCause() != root) root = root.getCause();
        String cause = root.getClass().getSimpleName();
        if (root instanceof java.sql.SQLException sql) cause += ":" + sql.getErrorCode();
        if (root instanceof ErrorResponseException discord) cause += ":" + discord.getErrorResponse().name();
        var key = new MaintenanceFailure(phase, guildId, cause);
        long suppressed;
        synchronized (maintenanceFailures) {
            long now = System.currentTimeMillis();
            FailureLog previous = maintenanceFailures.get(key);
            if (previous != null && now < previous.nextLog()) {
                maintenanceFailures.put(key, new FailureLog(previous.nextLog(), previous.suppressed() + 1));
                return;
            }
            if (maintenanceFailures.size() >= 256 && previous == null) maintenanceFailures.pollFirstEntry();
            suppressed = previous == null ? 0 : previous.suppressed();
            maintenanceFailures.put(key, new FailureLog(now + TimeUnit.MINUTES.toMillis(10), 0));
        }
        boolean retryable = !Thread.currentThread().isInterrupted()
                && (!(root instanceof ErrorResponseException discord)
                || discord.isServerError() || discord.getResponse().isRateLimit());
        LOGGER.warn("SELF_ROLE_MAINTENANCE_FAILED maintenancePhase={} guildId={} panelId={} operation={} rootCause={} durationMs={} retryable={} correlationId={} suppressed={}\n{}",
                phase, guildId, panelId, operation, cause, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started),
                retryable, correlationId == null ? UUID.randomUUID() : correlationId, suppressed, maintenanceStack(failure));
    }

    private static String maintenanceStack(Throwable root) {
        // External exception messages can contain request details. Keep the exception chain and frames.
        var trace = new StringBuilder();
        appendStack(trace, root, "", java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>()));
        return trace.toString();
    }

    private static void appendStack(StringBuilder trace, Throwable failure, String prefix, Set<Throwable> seen) {
        if (failure == null || !seen.add(failure)) return;
        trace.append(prefix).append(failure.getClass().getName()).append('\n');
        for (var frame : failure.getStackTrace()) trace.append("\tat ").append(frame).append('\n');
        for (var suppressed : failure.getSuppressed()) appendStack(trace, suppressed, "Suppressed: ", seen);
        appendStack(trace, failure.getCause(), "Caused by: ", seen);
    }

    private void cleanPanelMessages(JDA jda, SelfRoleRepository.PanelWork work, long now) {
        String guildId = work.guildId();
        String id = work.panelId();
        Guild guild = jda.getGuildById(guildId);
        List<PanelMessage> jobs = locked(guildId, 5, () -> {
            var state = service.snapshot(guildId).lifecycle(id);
            if (guild != null) {
                return state.cleanup().stream().filter(job -> job.nextAttempt() <= now).limit(8).toList();
            }
            var waiting = state.cleanup().stream().map(job -> job.nextAttempt() > now ? job :
                    new PanelMessage(job.channelId(), job.messageId(), job.actorId(), job.attempts(),
                            now + TimeUnit.MINUTES.toMillis(2), job.reason())).toList();
            if (!waiting.equals(state.cleanup())) {
                service.saveLifecycle(guildId, id, new PanelLifecycle(state.messageLost(), state.deleteActor(), waiting));
            }
            return List.of();
        });
        for (PanelMessage job : jobs) {
            if (Thread.currentThread().isInterrupted() || jda.getStatus() != JDA.Status.CONNECTED) return;
            var result = panelCleanup.remove(guild, job);
            locked(guildId, 5, () -> {
                panelCleanup.record(guildId, id, service.snapshot(guildId).lifecycle(id), job, result);
                return null;
            });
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

    private void validateItems(Member actor, Panel panel) {
        Guild guild = actor.getGuild();
        for (Item item : panel.items()) {
            SelfRolePanelService.validateEmoji(item);
            if (item.enabled()) permissions.target(guild, actor, Long.parseUnsignedLong(item.roleId()));
            checkHierarchy(guild, actor, item.roleId());
        }
    }

    private void checkHierarchy(Guild guild, Member actor, Panel panel) {
        for (Item item : panel.items()) checkHierarchy(guild, actor, item.roleId());
    }

    private void checkHierarchy(Guild guild, Member actor, String roleId) {
        permissions.actorHierarchy(guild, actor, Long.parseUnsignedLong(roleId));
    }

    private static Member member(Guild guild, String id) {
        return guild.retrieveMemberById(id).useCache(false).timeout(REST_SECONDS, TimeUnit.SECONDS).complete();
    }

    private static Set<String> rolesOf(Member member) {
        return member.getRoles().stream().map(Role::getId).collect(Collectors.toUnmodifiableSet());
    }

    private <T> T locked(Guild guild, Supplier<T> action) {
        return locked(guild.getId(), 5, action);
    }

    private <T> T locked(String guild, int seconds, Supplier<T> action) {
        ReentrantLock lock = guildLocks[(guild.hashCode() & Integer.MAX_VALUE) % guildLocks.length];
        try {
            require(lock.tryLock(seconds, TimeUnit.SECONDS), "busy");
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
