package com.norule.musicbot.discord.bot.ops.selfrole;

import com.norule.musicbot.domain.selfrole.SelfRoleConfig.*;
import com.norule.musicbot.storage.sqlite.SelfRoleSqliteRepository;
import com.norule.musicbot.storage.sqlite.SqliteDatabase;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.PermissionOverride;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.RoleMemberCounts;
import net.dv8tion.jda.api.entities.SelfMember;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.UserSnowflake;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.requests.restaction.AuditableRestAction;
import net.dv8tion.jda.api.requests.restaction.CacheRestAction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

class SelfRoleOpsTest {
    @TempDir Path directory;

    @Test
    void concurrentMembersCannotTakeTheSameSlot() throws Exception {
        try (var f = fixture(1); var threads = Executors.newFixedThreadPool(2)) {
            var start = new CountDownLatch(1);
            var a = threads.submit(() -> { start.await(); return f.claim("101", "201"); });
            var b = threads.submit(() -> { start.await(); return f.claim("102", "202"); });
            start.countDown();
            assertEquals(Set.of("added", "capacity"), Set.of(a.get(10, TimeUnit.SECONDS), b.get(10, TimeUnit.SECONDS)));
            assertEquals(1, f.holders());
            assertEquals(1, f.repository.audit("1", "", "", 0, 10).size());
        }
    }

    @Test
    void rejectsStaleAndCrossMessageBindingsWithoutDiscordChanges() {
        try (var f = fixture(0)) {
            assertEquals("stale", assertThrows(Rejected.class, () ->
                    f.ops.apply(f.guild, "101", "201", "20", "21", "games", 1, true, Set.of("11"))).code());
            assertEquals("stale", assertThrows(Rejected.class, () ->
                    f.ops.apply(f.guild, "101", "201", "20", "22", "games", 2, true, Set.of("11"))).code());
            assertEquals("stale", assertThrows(Rejected.class, () ->
                    f.ops.apply(f.guild, "101", "201", "20", "21", "games", 2, true, Set.of("99"))).code());
            assertTrue(f.changes.isEmpty());
        }
    }

    @Test
    void sensitiveOverridesAndHierarchyAreCheckedBeforeAnyRemoval() {
        try (var f = fixture(0)) {
            f.members.get("101").addAll(Set.of("12", "99"));
            f.protectedOverride = true;
            assertEquals("protected_role", f.claim("101", "201"));
            f.protectedOverride = false;
            f.hierarchyBlocked = true;
            assertEquals("protected_role", f.claim("101", "202"));
            assertTrue(f.changes.isEmpty());
            assertEquals(Set.of("12", "99"), f.members.get("101"));
        }
    }

    @Test
    void failedAddKeepsAJournalAndNeverReplacesUnrelatedRoles() {
        try (var f = fixture(0)) {
            f.members.get("101").addAll(Set.of("12", "99"));
            f.addFails = true;
            assertEquals("pending", f.claim("101", "201"));
            assertEquals(List.of("-12", "+11"), f.changes);
            assertEquals(Set.of("99"), f.members.get("101"));
            assertEquals("pending", f.claim("101", "202"));
            var pending = f.repository.pending("1", 1).getFirst();
            f.repository.finish(pending, f.members.get("101"));
            assertEquals(1, f.repository.audit("1", "", "", 0, 10).size());
            assertFalse(f.repository.audit("1", "", "", 0, 10).getFirst().added());
        }
    }

    @Test
    void incompleteCountsFailClosedAndDoNotRemoveCurrentSelection() {
        try (var f = fixture(1)) {
            f.members.get("101").add("12");
            f.countsAvailable = false;
            assertEquals("capacity_unknown", f.claim("101", "201"));
            assertEquals(Set.of("12"), f.members.get("101"));
            assertTrue(f.changes.isEmpty());
        }
    }

    private Fixture fixture(int capacity) {
        return new Fixture(new SelfRoleSqliteRepository(new SqliteDatabase(directory.resolve("roles.db"))), capacity);
    }

    private static final class Fixture implements AutoCloseable {
        final SelfRoleSqliteRepository repository;
        final SelfRoleOps ops;
        final Guild guild;
        final Map<String, Set<String>> members = new HashMap<>();
        final Map<String, Role> roles = new HashMap<>();
        final List<String> changes = new ArrayList<>();
        boolean protectedOverride;
        boolean hierarchyBlocked;
        boolean addFails;
        boolean countsAvailable = true;

        Fixture(SelfRoleSqliteRepository repository, int capacity) {
            this.repository = repository;
            this.ops = new SelfRoleOps(repository);
            for (String id : List.of("11", "12", "99")) {
                roles.put(id, proxy(Role.class, (method, args) -> switch (method) {
                    case "getId" -> id;
                    case "getIdLong" -> Long.parseLong(id);
                    case "getPermissionsRaw" -> 0L;
                    case "isPublicRole", "isManaged" -> false;
                    default -> throw new AssertionError(method);
                }));
            }
            members.put("101", new HashSet<>());
            members.put("102", new HashSet<>());
            SelfMember bot = proxy(SelfMember.class, (method, args) -> switch (method) {
                case "hasPermission" -> true;
                case "canInteract" -> !hierarchyBlocked || args[0] != roles.get("12");
                default -> throw new AssertionError(method);
            });
            var override = proxy(PermissionOverride.class, (method, args) -> Permission.MANAGE_WEBHOOKS.getRawValue());
            var channel = proxy(TextChannel.class, (method, args) ->
                    protectedOverride && args[0] == roles.get("11") ? override : null);
            guild = proxy(Guild.class, (method, args) -> switch (method) {
                case "getId" -> "1";
                case "getSelfMember" -> bot;
                case "getRoleById" -> roles.get(args[0]);
                case "getChannels" -> List.of(channel);
                case "retrieveMemberById" -> action(CacheRestAction.class, () -> member((String) args[0]));
                case "retrieveRoleMemberCounts" -> action(net.dv8tion.jda.api.requests.RestAction.class, () ->
                        proxy(RoleMemberCounts.class, (name, values) -> switch (name) {
                            case "contains" -> countsAvailable;
                            case "get" -> holders();
                            default -> throw new AssertionError(name);
                        }));
                case "addRoleToMember", "removeRoleFromMember" -> action(AuditableRestAction.class, () -> {
                    boolean add = method.equals("addRoleToMember");
                    var member = members.get(((UserSnowflake) args[0]).getId());
                    String role = ((Role) args[1]).getId();
                    changes.add((add ? "+" : "-") + role);
                    if (add && addFails) throw new IllegalStateException("simulated Discord failure");
                    if (add) member.add(role);
                    else member.remove(role);
                    return null;
                });
                default -> throw new AssertionError(method);
            });
            var entries = List.of(new Item("11", "", Style.PRIMARY, "", true, capacity),
                    new Item("12", "", Style.PRIMARY, "", true, 0));
            repository.saveSettings("1", new Settings(1, 0, 90, false, List.of(), List.of(), 0));
            repository.savePanel("1", Panel.draft("games", "Games", Layout.BUTTONS, Mode.SINGLE)
                    .configured("games", "Games", true, entries).binding(2, "20", "21"));
        }

        int holders() {
            return (int) members.values().stream().filter(roles -> roles.contains("11")).count();
        }

        String claim(String member, String interaction) {
            try {
                return ops.apply(guild, member, interaction, "20", "21", "games", 2, true, Set.of("11"));
            } catch (Rejected failure) {
                return failure.code();
            }
        }

        Member member(String id) {
            return proxy(Member.class, (method, args) -> switch (method) {
                case "getUser" -> proxy(User.class, (name, values) -> false);
                case "isPending", "isTimedOut" -> false;
                case "getRoles" -> members.get(id).stream().map(roles::get).toList();
                default -> throw new AssertionError(method);
            });
        }

        public void close() { ops.close(); }
    }

    private static Object action(Class<?> type, Supplier<?> result) {
        return Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, (self, method, args) ->
                switch (method.getName()) {
                    case "deadline", "timeout", "useCache", "reason", "setCheck" -> self;
                    case "complete" -> result.get();
                    default -> throw new AssertionError(method.getName());
                });
    }

    private static <T> T proxy(Class<T> type, BiFunction<String, Object[], Object> handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type},
                (object, method, args) -> handler.apply(method.getName(), args)));
    }
}
