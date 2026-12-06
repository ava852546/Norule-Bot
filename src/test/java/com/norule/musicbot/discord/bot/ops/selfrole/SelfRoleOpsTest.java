package com.norule.musicbot.discord.bot.ops.selfrole;

import com.norule.musicbot.discord.bot.service.roles.RoleAssignmentFailure;
import com.norule.musicbot.domain.selfrole.SelfRoleConfig.*;
import com.norule.musicbot.domain.selfrole.SelfRoleRuleEngine.Change;
import com.norule.musicbot.service.selfrole.SelfRoleRepository.Operation;
import com.norule.musicbot.service.selfrole.SelfRoleRepository.PanelLifecycle;
import com.norule.musicbot.service.selfrole.SelfRoleRepository.PanelMessage;
import com.norule.musicbot.storage.sqlite.SelfRoleSqliteRepository;
import com.norule.musicbot.storage.sqlite.SqliteDatabase;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.PermissionOverride;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.RoleMemberCounts;
import net.dv8tion.jda.api.entities.SelfMember;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.UserSnowflake;
import net.dv8tion.jda.api.entities.channel.ChannelType;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.requests.ErrorResponse;
import net.dv8tion.jda.api.requests.Response;
import net.dv8tion.jda.api.requests.RestAction;
import net.dv8tion.jda.api.requests.restaction.AuditableRestAction;
import net.dv8tion.jda.api.requests.restaction.CacheRestAction;
import net.dv8tion.jda.api.requests.restaction.MessageCreateAction;
import net.dv8tion.jda.api.requests.restaction.MessageEditAction;
import net.dv8tion.jda.api.utils.messages.MessageEditData;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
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
            assertEquals("panel_expired", assertThrows(Rejected.class, () ->
                    f.ops.apply(f.guild, "101", "201", "20", "21", "games", 1, true, Set.of("11"))).code());
            assertEquals("panel_expired", assertThrows(Rejected.class, () ->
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
            assertEquals("ROLE_ASSIGNMENT_PROTECTED_ROLE", f.claim("101", "201"));
            f.protectedOverride = false;
            f.hierarchyBlocked = true;
            assertEquals("ROLE_ASSIGNMENT_BOT_HIERARCHY", f.claim("101", "202"));
            assertTrue(f.changes.isEmpty());
            assertEquals(Set.of("12", "99"), f.members.get("101"));
        }
    }

    @Test
    void failedAddKeepsAJournalAndNeverReplacesUnrelatedRoles() {
        try (var f = fixture(0)) {
            f.members.get("101").addAll(Set.of("12", "99"));
            f.addFails = true;
            assertEquals("ROLE_ASSIGNMENT_DISCORD_API", f.claim("101", "201"));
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

    @Test
    void deletionClosesInteractionsBeforeRestAndResumesAllBindingsAfterRestart() throws Exception {
        try (var f = fixture(0)) {
            var panel = f.repository.panels("1").getFirst();
            f.repository.savePanel("2", panel);
            f.repository.savePanelLifecycle("1", "games", new PanelLifecycle(false, "", List.of(
                    new PanelMessage("30", "31", "100", 0, 0, ""),
                    new PanelMessage("30", "32", "100", 0, 0, ""),
                    new PanelMessage("40", "41", "100", 0, 0, ""))));
            f.published.put("31", f.message("30", "31", 900));
            f.restFailures.put("41", ErrorResponse.UNKNOWN_CHANNEL);
            f.members.get("101").add("11");
            assertFalse(f.ops.delete(f.manager, "games", 2));
            assertFalse(f.ops.delete(f.manager, "games", 2));
            assertEquals("deleting", f.ops.view(f.guild).panelStatus(panel));
            assertEquals("panel_expired", f.claim("101", "201"));
            assertEquals(4, f.repository.panelLifecycles("1").get("games").cleanup().size());
            assertTrue(f.published.containsKey("21"));
            f.ops.close();

            f.connected = true;
            var reopened = repository();
            try (var resumed = new SelfRoleOps(reopened)) {
                resumed.maintain(f.jda);
                await(() -> reopened.panels("1").isEmpty());
                assertTrue(resumed.delete(f.manager, "games", 2));
                assertTrue(resumed.view(f.guild).panels().isEmpty());
            }
            assertTrue(f.published.isEmpty());
            assertTrue(reopened.panelLifecycles("1").isEmpty());
            assertEquals(List.of(panel), reopened.panels("2"));
            assertEquals(Set.of("11"), f.members.get("101"));
            assertTrue(f.changes.isEmpty());
        }
    }

    @Test
    void terminalDiscordFailurePreservesBindingsUntilManagerRetries() throws Exception {
        try (var f = fixture(0)) {
            f.connected = true;
            f.restFailures.put("21", ErrorResponse.MISSING_ACCESS);
            assertFalse(f.ops.delete(f.manager, "games", 2));
            await(() -> "delete_failed".equals(f.ops.view(f.guild).panelStatus(f.ops.view(f.guild).panel("games"))));
            var job = f.repository.panelLifecycles("1").get("games").cleanup().getFirst();
            assertEquals("delete_missing_access", job.reason());
            assertEquals("21", f.repository.panels("1").getFirst().messageId());
            assertTrue(f.published.containsKey("21"));
            assertEquals("deleting", assertThrows(Rejected.class, () ->
                    f.ops.publish(f.manager, "games", "30", Function.identity())).code());
            f.restFailures.clear();
            f.ops.retryCleanup(f.manager, "games");
            await(() -> f.repository.panels("1").isEmpty());
            assertTrue(f.published.isEmpty());
        }
    }

    @Test
    void transientFailureRetainsBindingAndStopsAfterThirdAttempt() throws Exception {
        try (var f = fixture(0)) {
            f.connected = true;
            f.restFailures.put("21", ErrorResponse.SERVER_ERROR);
            f.repository.savePanelLifecycle("1", "games", new PanelLifecycle(false, "100",
                    List.of(new PanelMessage("20", "21", "100", 1, 0, ""))));
            f.ops.maintain(f.jda);
            await(() -> f.repository.panelLifecycles("1").get("games").cleanup().getFirst().attempts() == 2);
            var job = f.repository.panelLifecycles("1").get("games").cleanup().getFirst();
            assertTrue(job.nextAttempt() > 0 && job.nextAttempt() < Long.MAX_VALUE);
            f.ops.close();

            var reopened = repository();
            reopened.savePanelLifecycle("1", "games", new PanelLifecycle(false, "100",
                    List.of(new PanelMessage("20", "21", "100", job.attempts(), 0, job.reason()))));
            try (var resumed = new SelfRoleOps(reopened)) {
                resumed.maintain(f.jda);
                await(() -> reopened.panelLifecycles("1").get("games").cleanup().getFirst().attempts() == 3);
                assertEquals("delete_failed", resumed.view(f.guild).panelStatus(resumed.view(f.guild).panel("games")));
                assertTrue(reopened.duePanelCleanup(System.currentTimeMillis(), 8).isEmpty());
            }
            assertTrue(f.published.containsKey("21"));
        }
    }

    @Test
    void editDisableEnableAndSameChannelPublishReuseTheOriginalMessage() {
        try (var f = fixture(0)) {
            var edited = f.ops.edit(f.manager, "games", 2,
                    old -> old.configured("games", "Renamed", true, old.items()), Function.identity());
            assertEquals("21", edited.messageId());
            assertEquals("Renamed", f.lastEdit.getEmbeds().getFirst().getTitle());
            f.ops.toggle(f.manager, "games", false, Function.identity());
            assertTrue(f.lastEdit.toData().getArray("components").isEmpty());
            f.ops.toggle(f.manager, "games", true, Function.identity());
            assertFalse(f.lastEdit.toData().getArray("components").isEmpty());
            assertEquals("21", f.ops.publish(f.manager, "games", "20", Function.identity()).messageId());
            assertEquals(Set.of("21"), f.published.keySet());
            assertEquals(0, f.sent.get());
        }
    }

    @Test
    void movingThenDeletingClearsOldAndNewMessagesWithoutChangingRoles() throws Exception {
        try (var f = fixture(0); var threads = Executors.newFixedThreadPool(2)) {
            var sending = new CountDownLatch(1);
            var allowSend = new CountDownLatch(1);
            f.beforeSend = () -> {
                sending.countDown();
                try {
                    assertTrue(allowSend.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException failure) {
                    throw new AssertionError(failure);
                }
            };
            var move = threads.submit(() -> f.ops.publish(f.manager, "games", "30", Function.identity()));
            assertTrue(sending.await(5, TimeUnit.SECONDS));
            var deletion = threads.submit(() -> f.ops.delete(f.manager, "games", 0));
            assertTrue(f.published.containsKey("21"));
            allowSend.countDown();
            var panel = move.get(5, TimeUnit.SECONDS);
            assertFalse(deletion.get(5, TimeUnit.SECONDS));
            assertEquals("30", panel.channelId());
            assertEquals(Set.of("21", panel.messageId()), f.published.keySet());
            f.connected = true;
            f.ops.maintain(f.jda);
            await(() -> f.repository.panels("1").isEmpty());
            assertTrue(f.published.isEmpty());
            assertTrue(f.changes.isEmpty());
        }
    }

    @Test
    void gatewayInvalidatesManualDeletionAndStaleCleanupChecksOwnershipAndBinding() throws Exception {
        try (var f = fixture(0)) {
            f.published.put("22", f.message("20", "22", 900));
            f.published.put("23", f.message("20", "23", 999));
            f.ops.cleanupExpiredMessage(f.guild, f.published.get("21"), "games", "101");
            f.ops.cleanupExpiredMessage(f.guild, f.published.get("23"), "games", "101");
            f.ops.cleanupExpiredMessage(f.guild, f.published.get("22"), "games", "101");
            await(() -> !f.published.containsKey("22"));
            assertEquals(Set.of("21", "23"), f.published.keySet());
            f.published.remove("21");
            f.ops.bindingDeleted(f.guild, "20", Set.of("21"));
            await(() -> f.repository.panels("1").getFirst().messageId().isEmpty());
            assertEquals("message_lost", f.ops.view(f.guild).panelStatus(f.ops.view(f.guild).panel("games")));
            assertTrue(f.ops.delete(f.manager, "games", 3));
        }
    }

    @Test
    void maintenanceContinuesToOtherGuildsWhenDeferringAFailureAlsoFails() throws Exception {
        try (var f = fixture(0)) {
            long started = System.currentTimeMillis() - TimeUnit.MINUTES.toMillis(5);
            var change = new Change(Set.of("11"), Set.of());
            assertTrue(f.repository.begin(new Operation("broken", "2", "101", "games", change, started)));
            assertTrue(f.repository.begin(new Operation("healthy", "1", "102", "games", change, started + 1)));
            var database = new SqliteDatabase(directory.resolve("roles.db"));
            database.write("test", "installTrigger", SqliteDatabase.Priority.CRITICAL, connection -> {
                try (var statement = connection.createStatement()) {
                    statement.execute("""
                            CREATE TRIGGER fail_self_role_defer BEFORE UPDATE ON self_role_operations
                            WHEN OLD.id = 'broken' BEGIN SELECT RAISE(ABORT, 'simulated deferred write failure'); END
                            """);
                }
                return null;
            });
            var jda = proxy(JDA.class, (method, args) -> switch (method) {
                case "getStatus" -> JDA.Status.CONNECTED;
                case "getGuildById" -> "1".equals(args[0]) ? f.guild : null;
                default -> throw new AssertionError(method);
            });
            f.ops.maintain(jda);
            await(() -> !f.repository.hasPending("1", "102"));
            assertTrue(f.repository.hasPending("2", "101"));
            assertEquals(1, f.repository.panels("1").size());
        }
    }

    private static void await(BooleanSupplier ready) throws InterruptedException {
        long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!ready.getAsBoolean() && System.nanoTime() < limit) Thread.sleep(15);
        assertTrue(ready.getAsBoolean());
    }

    private SelfRoleSqliteRepository repository() {
        return new SelfRoleSqliteRepository(new SqliteDatabase(directory.resolve("roles.db")));
    }

    private Fixture fixture(int capacity) {
        return new Fixture(repository(), capacity);
    }

    private static final class Fixture implements AutoCloseable {
        final SelfRoleSqliteRepository repository;
        final SelfRoleOps ops;
        final Guild guild;
        final JDA jda;
        final Member manager;
        final Map<String, Message> published = new ConcurrentHashMap<>();
        final Map<String, ErrorResponse> restFailures = new ConcurrentHashMap<>();
        final AtomicInteger sent = new AtomicInteger();
        final Map<String, Set<String>> members = new HashMap<>();
        final Map<String, Role> roles = new HashMap<>();
        final List<String> changes = new ArrayList<>();
        boolean protectedOverride;
        boolean hierarchyBlocked;
        boolean addFails;
        boolean countsAvailable = true;
        volatile boolean connected;
        volatile MessageEditData lastEdit;
        Runnable beforeSend = () -> {};

        Fixture(SelfRoleSqliteRepository repository, int capacity) {
            this.repository = repository;
            this.ops = new SelfRoleOps(repository);
            for (String id : List.of("11", "12", "99")) {
                roles.put(id, proxy(Role.class, (method, args) -> switch (method) {
                    case "getId" -> id;
                    case "getIdLong" -> Long.parseLong(id);
                    case "getName" -> "Role " + id;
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
            var channel = Map.of("20", channel("20", override), "30", channel("30", override), "40", channel("40", override));
            guild = proxy(Guild.class, (method, args) -> switch (method) {
                case "getId" -> "1";
                case "getJDA" -> jda();
                case "getSelfMember" -> bot;
                case "getRoleById" -> roles.get(args[0].toString());
                case "getGuildChannelById" -> channel.get(args[0]);
                case "getChannels" -> List.copyOf(channel.values());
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
            jda = proxy(JDA.class, (method, args) -> switch (method) {
                case "getStatus" -> connected ? JDA.Status.CONNECTED : JDA.Status.DISCONNECTED;
                case "getGuildById" -> "1".equals(args[0]) ? guild : null;
                case "getSelfUser" -> user(900, net.dv8tion.jda.api.entities.SelfUser.class);
                default -> throw new AssertionError(method);
            });
            manager = proxy(Member.class, (method, args) -> switch (method) {
                case "getGuild" -> guild;
                case "getId" -> "100";
                case "hasPermission", "canInteract" -> true;
                default -> throw new AssertionError(method);
            });
            published.put("21", message("20", "21", 900));
            var entries = List.of(new Item("11", "", Style.PRIMARY, "", true, capacity),
                    new Item("12", "", Style.PRIMARY, "", true, 0));
            repository.saveSettings("1", new Settings(1, 0, 90, false, List.of(), List.of(), 0));
            repository.savePanel("1", Panel.draft("games", "Games", Layout.BUTTONS, Mode.SINGLE)
                    .configured("games", "Games", true, entries).binding(2, "20", "21"));
        }

        private JDA jda() { return jda; }

        private TextChannel channel(String channelId, PermissionOverride override) {
            return proxy(TextChannel.class, (method, args) -> switch (method) {
                case "getType" -> ChannelType.TEXT;
                case "canTalk" -> true;
                case "getPermissionOverride" -> protectedOverride && args[0] == roles.get("11") ? override : null;
                case "retrieveMessageById" -> action(RestAction.class, () -> {
                    String id = (String) args[0];
                    var failure = restFailures.get(id);
                    if (failure != null) throw discord(failure);
                    var message = published.get(id);
                    if (message == null || !channelId.equals(message.getChannelId())) throw discord(ErrorResponse.UNKNOWN_MESSAGE);
                    return message;
                });
                case "sendMessage" -> action(MessageCreateAction.class, () -> {
                    beforeSend.run();
                    String id = Integer.toString(50 + sent.incrementAndGet());
                    Message message = message(channelId, id, 900);
                    published.put(id, message);
                    return message;
                });
                default -> throw new AssertionError(method);
            });
        }

        private Message message(String channel, String id, long author) {
            return proxy(Message.class, (method, args) -> switch (method) {
                case "getId" -> id;
                case "getChannelId" -> channel;
                case "getAuthor" -> user(author, User.class);
                case "delete" -> action(AuditableRestAction.class, () -> {
                    published.remove(id);
                    return null;
                });
                case "editMessage" -> action(MessageEditAction.class, () -> {
                    lastEdit = (MessageEditData) args[0];
                    return published.get(id);
                });
                default -> throw new AssertionError(method);
            });
        }

        private static <T extends User> T user(long id, Class<T> type) {
            return proxy(type, (method, args) -> switch (method) {
                case "getIdLong" -> id;
                case "getId" -> Long.toString(id);
                default -> throw new AssertionError(method);
            });
        }

        private static ErrorResponseException discord(ErrorResponse response) {
            return ErrorResponseException.create(response, new Response(new IOException("simulated"), Set.of()));
        }

        int holders() {
            return (int) members.values().stream().filter(roles -> roles.contains("11")).count();
        }

        String claim(String member, String interaction) {
            try {
                return ops.apply(guild, member, interaction, "20", "21", "games", 2, true, Set.of("11"));
            } catch (RoleAssignmentFailure failure) {
                return failure.reason().code();
            } catch (Rejected failure) {
                return failure.code();
            }
        }

        Member member(String id) {
            return proxy(Member.class, (method, args) -> switch (method) {
                case "getId" -> id;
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
                    case "hashCode" -> System.identityHashCode(self);
                    case "equals" -> self == args[0];
                    default -> throw new AssertionError(method.getName());
                });
    }

    private static <T> T proxy(Class<T> type, BiFunction<String, Object[], Object> handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type},
                (object, method, args) -> handler.apply(method.getName(), args)));
    }
}
