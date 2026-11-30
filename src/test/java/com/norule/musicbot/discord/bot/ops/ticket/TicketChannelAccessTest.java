package com.norule.musicbot.discord.bot.ops.ticket;

import com.norule.musicbot.config.BotConfig;
import com.norule.musicbot.config.GuildSettingsService;
import com.norule.musicbot.config.domain.GuildDomainConfigAdapter;
import com.norule.musicbot.i18n.I18nService;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.PermissionOverride;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.SelfMember;
import net.dv8tion.jda.api.entities.channel.concrete.Category;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.managers.channel.concrete.TextChannelManager;
import net.dv8tion.jda.api.requests.restaction.MessageCreateAction;
import net.dv8tion.jda.api.requests.restaction.PermissionOverrideAction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class TicketChannelAccessTest {
    private static final long GUILD = 100, CHANNEL = 101, OWNER = 102, BOT = 103;
    private static final long SUPPORT = 104, MANAGER = 105, OTHER_ROLE = 106, OTHER_MEMBER = 107;
    private static final long OPEN_CATEGORY = 108, CLOSED_CATEGORY = 109;
    private static final long VIEW = Permission.VIEW_CHANNEL.getRawValue();
    private static final long SEND = Permission.MESSAGE_SEND.getRawValue();
    private static final long HISTORY = Permission.MESSAGE_HISTORY.getRawValue();
    private static final long REACTIONS = Permission.MESSAGE_ADD_REACTION.getRawValue();

    @TempDir Path temp;

    @Test
    void closesOnlyAfterDiscordRemovesNonStaffAccessWithoutAnOwnerInTheMemberCache() {
        try (var fixture = new Fixture()) {
            fixture.overrides.put(GUILD, new Access(false, VIEW, 0));
            fixture.overrides.put(OWNER, new Access(true, VIEW | SEND | HISTORY, 0));
            fixture.overrides.put(OTHER_ROLE, new Access(false, VIEW, REACTIONS));
            fixture.overrides.put(OTHER_MEMBER, new Access(true, VIEW, 0));
            fixture.onComplete = () -> assertFalse(fixture.record().isClosed());

            fixture.closeTicket();

            assertTrue(fixture.record().isClosed());
            assertEquals(List.of("ticket.closed_title"), fixture.replies);
            assertEquals(CLOSED_CATEGORY, fixture.parentId);
            assertEquals(new Access(false, 0, VIEW), fixture.overrides.get(GUILD));
            assertFalse(fixture.overrides.containsKey(OWNER));
            assertFalse(fixture.overrides.containsKey(OTHER_MEMBER));
            assertEquals(new Access(false, 0, REACTIONS), fixture.overrides.get(OTHER_ROLE));
            for (long staffId : List.of(BOT, MANAGER, SUPPORT)) {
                assertEquals(VIEW | SEND | HISTORY, fixture.overrides.get(staffId).allowed & (VIEW | SEND | HISTORY));
            }
        }
    }

    @Test
    void failedDiscordUpdatesLeaveCloseAndReopenStatesIntact() {
        try (var fixture = new Fixture()) {
            fixture.onComplete = () -> { throw new IllegalStateException("Discord request cancelled"); };
            fixture.closeTicket();
            assertFalse(fixture.record().isClosed());
            fixture.store.closeTicket(GUILD, CHANNEL, "previous close");
            fixture.reopenTicket();
            assertTrue(fixture.record().isClosed());
            assertEquals(List.of("ticket.channel_update_failed", "ticket.channel_update_failed"), fixture.replies);
        }
    }

    @Test
    void repairingALegacyClosedTicketClearsOwnerDenialsSoSupportRoleAccessCanApply() {
        try (var fixture = new Fixture()) {
            fixture.store.closeTicket(GUILD, CHANNEL, "previous close");
            fixture.store.setTranscriptPath(GUILD, CHANNEL, "existing-transcript.html");
            var closed = fixture.record();
            fixture.overrides.put(OWNER, new Access(true, 0, VIEW | SEND | HISTORY));

            fixture.closeTicket();

            assertEquals(List.of("ticket.closed_access_updated"), fixture.replies);
            assertSame(closed, fixture.record());
            assertFalse(fixture.overrides.containsKey(OWNER));
            assertEquals(VIEW, fixture.overrides.get(SUPPORT).allowed & VIEW);
            assertEquals(0, fixture.messages);
        }
    }

    @Test
    void reopensWithTheOwnerAccessRestoredAndPublicAccessStillDenied() {
        try (var fixture = new Fixture()) {
            fixture.store.closeTicket(GUILD, CHANNEL, "previous close");
            fixture.overrides.put(OWNER, new Access(true, 0, VIEW | SEND | HISTORY | REACTIONS));
            fixture.onComplete = () -> assertTrue(fixture.record().isClosed());

            fixture.reopenTicket();

            assertFalse(fixture.record().isClosed());
            assertEquals(List.of("ticket.reopened"), fixture.replies);
            assertEquals(OPEN_CATEGORY, fixture.parentId);
            assertEquals(VIEW | SEND | HISTORY, fixture.overrides.get(OWNER).allowed & (VIEW | SEND | HISTORY));
            assertEquals(REACTIONS, fixture.overrides.get(OWNER).denied);
            assertEquals(VIEW, fixture.overrides.get(GUILD).denied);
        }
    }

    @Test
    void onlyAuthorizedMembersCanAddParticipantsAndClosingRemovesTheirAccess() {
        try (var fixture = new Fixture()) {
            Member owner = fixture.member(OWNER);
            Member participant = fixture.member(OTHER_MEMBER);
            assertEquals("ticket.add_no_permission", fixture.service.addTicketMember(
                    fixture.guild, fixture.channel, participant, fixture.member(1081)));

            assertEquals("ticket.add_success", fixture.service.addTicketMember(
                    fixture.guild, fixture.channel, owner, participant));
            assertEquals(VIEW | SEND | HISTORY, fixture.overrides.get(OTHER_MEMBER).allowed & (VIEW | SEND | HISTORY));

            fixture.closeTicket();

            assertTrue(fixture.record().isClosed());
            assertEquals(0, fixture.overrides.get(OTHER_MEMBER).allowed & VIEW);
            assertEquals("ticket.add_closed", fixture.service.addTicketMember(
                    fixture.guild, fixture.channel, owner, participant));
        }
    }

    private record Access(boolean member, long allowed, long denied) {}

    private final class Fixture implements AutoCloseable {
        private final com.norule.musicbot.TicketService store = new com.norule.musicbot.TicketService(
                temp.resolve("tickets"), temp.resolve("transcripts")) {
            @Override
            public Path writeTranscriptHtml(long guildId, String guildName, TextChannel channel,
                                            TicketRecord record, String closedByTag) {
                return null;
            }
        };
        private final TicketService service;
        private final List<String> replies = new ArrayList<>();
        private final Map<Long, Access> overrides = new HashMap<>();
        private final Map<Long, Access> pending = new HashMap<>();
        private Runnable onComplete = () -> {};
        private long parentId;
        private int messages;
        private final TextChannelManager manager = proxy(TextChannelManager.class, (proxy, method, args) -> {
            switch (method.getName()) {
                case "putMemberPermissionOverride", "putRolePermissionOverride" -> pending.put((Long) args[0],
                        new Access(method.getName().equals("putMemberPermissionOverride"), (Long) args[1], (Long) args[2]));
                case "removePermissionOverride" -> pending.put((Long) args[0], null);
                case "setParent" -> parentId = ((Category) args[0]).getIdLong();
                case "timeout" -> { }
                case "complete" -> {
                    onComplete.run();
                    pending.forEach((id, access) -> overrides.compute(id, (key, previous) -> access));
                    pending.clear();
                    return null;
                }
                default -> throw new AssertionError(method.getName());
            }
            return proxy;
        });
        private final Guild guild = proxy(Guild.class, (proxy, method, args) -> switch (method.getName()) {
            case "getIdLong" -> GUILD;
            case "getName" -> "Test guild";
            case "getPublicRole" -> role(GUILD);
            case "getRoles" -> List.of(role(GUILD), role(SUPPORT), role(MANAGER), role(OTHER_ROLE));
            case "getSelfMember" -> proxy(SelfMember.class, (self, memberMethod, memberArgs) ->
                    memberMethod.getName().equals("getIdLong") ? BOT : null);
            case "getCategoryById" -> proxy(Category.class, (category, categoryMethod, categoryArgs) ->
                    categoryMethod.getName().equals("getIdLong") ? args[0] : null);
            default -> throw new AssertionError(method.getName());
        });
        private final TextChannel channel = proxy(TextChannel.class, (proxy, method, args) -> switch (method.getName()) {
            case "getIdLong" -> CHANNEL;
            case "getManager" -> manager;
            case "getPermissionOverrides" -> overrides.entrySet().stream().map(entry -> override(entry.getKey(), entry.getValue())).toList();
            case "upsertPermissionOverride" -> memberOverride(((Member) args[0]).getIdLong());
            case "sendMessage", "sendMessageEmbeds" -> {
                messages++;
                yield proxy(MessageCreateAction.class, (action, actionMethod, actionArgs) -> null);
            }
            default -> throw new AssertionError(method.getName());
        });

        private Fixture() {
            var defaults = new BotConfig("", null, "&", false, null, null, null, null, "en", 0, 0,
                    null, null, null, null, null, null, null, null, null, null, null, null, null);
            var settings = new GuildSettingsService(temp.resolve("guilds"), defaults);
            settings.updateSettings(GUILD, current -> current.withTicket(current.getTicket()
                    .withOpenCategoryId(OPEN_CATEGORY).withClosedCategoryId(CLOSED_CATEGORY).withSupportRoleIds(List.of(SUPPORT))));
            service = new TicketService(new GuildDomainConfigAdapter(settings, null), store,
                    I18nService.load(temp.resolve("lang"), "en"));
            store.createTicket(GUILD, CHANNEL, OWNER, "Test", "Summary");
        }

        private com.norule.musicbot.TicketService.TicketRecord record() {
            return store.getTicket(GUILD, CHANNEL);
        }

        private Member member(long id) {
            return proxy(Member.class, (proxy, method, args) -> switch (method.getName()) {
                case "getIdLong" -> id;
                case "getGuild" -> guild;
                case "getRoles" -> List.of();
                case "hasPermission" -> false;
                default -> throw new AssertionError(method.getName());
            });
        }

        private PermissionOverrideAction memberOverride(long id) {
            return proxy(PermissionOverrideAction.class, (proxy, method, args) -> switch (method.getName()) {
                case "grant" -> {
                    pending.put(id, new Access(true, (Long) args[0], 0));
                    yield proxy;
                }
                case "timeout" -> proxy;
                case "complete" -> {
                    overrides.put(id, pending.remove(id));
                    yield override(id, overrides.get(id));
                }
                default -> throw new AssertionError(method.getName());
            });
        }

        private void closeTicket() {
            service.closeTicketChannel(guild, channel, record(), "Closer", OWNER, "Reason", false, replies::add);
        }

        private void reopenTicket() {
            service.reopenTicketChannel(guild, channel, record(), replies::add);
        }

        @Override
        public void close() {
            service.close();
        }
    }

    private static Role role(long id) {
        return proxy(Role.class, (proxy, method, args) -> switch (method.getName()) {
            case "getIdLong" -> id;
            case "isPublicRole" -> id == GUILD;
            case "hasPermission" -> id == MANAGER && ((Permission[]) args[0])[0] == Permission.MANAGE_CHANNEL;
            default -> throw new AssertionError(method.getName());
        });
    }

    private static PermissionOverride override(long id, Access access) {
        return proxy(PermissionOverride.class, (proxy, method, args) -> switch (method.getName()) {
            case "getIdLong" -> id;
            case "isMemberOverride" -> access.member;
            case "getAllowedRaw" -> access.allowed;
            case "getDeniedRaw" -> access.denied;
            default -> throw new AssertionError(method.getName());
        });
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }
}
