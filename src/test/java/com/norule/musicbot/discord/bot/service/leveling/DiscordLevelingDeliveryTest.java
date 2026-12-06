package com.norule.musicbot.discord.bot.service.leveling;

import com.norule.musicbot.domain.leveling.LevelRepository;
import com.norule.musicbot.domain.leveling.LevelRepository.Reward;
import com.norule.musicbot.domain.leveling.LevelSettings;
import com.norule.musicbot.domain.roles.RoleAssignmentReason;
import com.norule.musicbot.i18n.I18nService;
import com.norule.musicbot.service.leveling.LevelingService;
import com.norule.musicbot.storage.sqlite.LevelingSqliteRepository;
import com.norule.musicbot.storage.sqlite.SqliteDatabase;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.SelfMember;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.entities.channel.unions.MessageChannelUnion;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.requests.ErrorResponse;
import net.dv8tion.jda.api.requests.Response;
import net.dv8tion.jda.api.requests.restaction.AuditableRestAction;
import net.dv8tion.jda.api.requests.restaction.CacheRestAction;
import net.dv8tion.jda.api.requests.restaction.MessageCreateAction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

class DiscordLevelingDeliveryTest {
    @Test
    void discordRateLimitsAndTransportErrorsAreRetryableButAccessErrorsAreNot() {
        var rateLimited = new net.dv8tion.jda.api.exceptions.RateLimitedException("/guilds/1/members/2/roles/8", 1000);
        for (Throwable error : List.of(rateLimited, new java.net.SocketTimeoutException(), new IOException())) {
            assertTrue(DiscordLevelRewards.apiFailure(new java.util.concurrent.CompletionException(error)).retryable());
        }
        var missing = ErrorResponseException.create(ErrorResponse.MISSING_ACCESS,
                new Response(null, 403, "simulated missing access", 0, Set.of()));
        assertEquals(DiscordLevelRewards.ApiFailure.MISSING_ACCESS, DiscordLevelRewards.apiFailure(missing));
        assertFalse(DiscordLevelRewards.apiFailure(missing).retryable());
    }

    @Test
    void partialFailureKeepsXpValidGrantsAndTheOrdinaryNoticeAndAllowsRetry(@TempDir Path temp) throws Exception {
        var database = new SqliteDatabase(temp.resolve("leveling.db"));
        var repository = new LevelingSqliteRepository(database);
        var now = new AtomicReference<>(Instant.parse("2026-12-01T12:00:00Z"));
        Clock clock = new Clock() {
            @Override public ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(ZoneId zone) { return Clock.fixed(instant(), zone); }
            @Override public Instant instant() { return now.get(); }
        };
        var phase = new AtomicInteger();
        var notices = new AtomicInteger();
        var held = ConcurrentHashMap.<Long>newKeySet();
        var guildRef = new AtomicReference<Guild>();
        var roles = Map.of(8L, role(8), 9L, role(9), 10L, role(10));
        var bot = proxy(SelfMember.class, (self, method, args) -> switch (method.getName()) {
            case "hasPermission" -> true;
            case "canInteract" -> args[0] instanceof Role role ? role.getIdLong() != 10 || phase.get() >= 2 : phase.get() != 1;
            default -> throw new AssertionError(method);
        });
        var user = proxy(User.class, (self, method, args) -> switch (method.getName()) {
            case "getName" -> "alex";
            case "isBot" -> false;
            default -> throw new AssertionError(method);
        });
        var member = proxy(Member.class, (self, method, args) -> switch (method.getName()) {
            case "getIdLong" -> 2L;
            case "getUser" -> user;
            case "getGuild" -> guildRef.get();
            case "getEffectiveName" -> "Alex";
            case "getEffectiveAvatarUrl" -> "https://example.com/avatar.png";
            case "getRoles" -> held.stream().map(roles::get).toList();
            default -> throw new AssertionError(method);
        });
        var messageChannel = proxy(MessageChannelUnion.class, (self, method, args) -> 7L);
        var message = proxy(Message.class, (self, method, args) -> messageChannel);
        var channel = proxy(TextChannel.class, (self, method, args) -> switch (method.getName()) {
            case "getGuild" -> guildRef.get();
            case "canTalk" -> true;
            case "sendMessage" -> proxy(MessageCreateAction.class, (action, call, values) -> {
                if (!call.getName().equals("submit")) return action;
                notices.incrementAndGet();
                return CompletableFuture.completedFuture(message);
            });
            default -> throw new AssertionError(method);
        });
        var jda = proxy(JDA.class, (self, method, args) -> switch (method.getName()) {
            case "getStatus" -> JDA.Status.CONNECTED;
            case "getGuildById" -> guildRef.get();
            case "getUnavailableGuilds" -> Set.of();
            default -> throw new AssertionError(method);
        });
        guildRef.set(proxy(Guild.class, (self, method, args) -> switch (method.getName()) {
            case "getIdLong" -> 1L;
            case "getName" -> "Test guild";
            case "getJDA" -> jda;
            case "getSelfMember" -> bot;
            case "getRoleById" -> roles.get(args[0]);
            case "getGuildChannelById" -> channel;
            case "getChannels" -> List.of();
            case "retrieveMemberById" -> action(CacheRestAction.class, () -> member);
            case "addRoleToMember" -> action(AuditableRestAction.class, () -> {
                long id = ((Role) args[1]).getIdLong();
                if (id == 8 && phase.get() == 0) {
                    throw ErrorResponseException.create(ErrorResponse.SERVER_ERROR,
                            new Response(new IOException("simulated Discord failure"), Set.of()));
                }
                held.add(id);
                return null;
            });
            default -> throw new AssertionError(method);
        }));
        try (var leveling = new LevelingService(repository, clock)) {
            var version = leveling.saveSettings(1, 5, 0, LevelSettings.DEFAULT.withEnabled(true));
            for (long id : roles.keySet()) leveling.updateReward(1, 5, new Reward(1, id), true);
            repository.award(List.of(new LevelRepository.Award(1, 2, 7, LevelRepository.Source.TEXT, "message",
                    clock.instant(), LocalDate.now(clock), 150, 3_000, 0, 0, null, version.revision())));
            var i18n = I18nService.load(temp.resolve("lang"), "en");
            try (var delivery = new DiscordLevelingDelivery(leveling, clock, () -> jda, () -> i18n, ignored -> "en")) {
                await(() -> repository.recentNotices(1).stream().anyMatch(notice -> notice.status() == LevelRepository.NoticeStatus.SENT));
                await(() -> repository.rewardFailures(1).get(8L) == RoleAssignmentReason.DISCORD_API && held.contains(9L));
                assertEquals(1, notices.get());
                assertEquals(Set.of(9L), held);
                assertEquals(150, leveling.rank(1, 2).profile().totalXp());
                assertEquals(1, leveling.rank(1, 2).profile().level());
                assertEquals(Map.of(8L, RoleAssignmentReason.DISCORD_API), new LevelingSqliteRepository(database).rewardFailures(1));

                phase.set(1);
                now.updateAndGet(time -> time.plusSeconds(6));
                await(() -> repository.rewardFailures(1).get(8L) == RoleAssignmentReason.MEMBER_HIERARCHY
                        && repository.pendingJobs(clock.instant().plusSeconds(300), 10).isEmpty());
                assertEquals(RoleAssignmentReason.MEMBER_HIERARCHY, repository.rewardFailures(1).get(8L));
                assertEquals(Set.of(9L), held);
                phase.set(2);
                now.updateAndGet(time -> time.plusSeconds(11));
                delivery.checkRewards(1, 0, null, LevelRepository.RewardWait.MEMBER.bit());
                await(() -> leveling.managedRoles(1, 2).equals(roles.keySet()));
                assertEquals(roles.keySet(), held);
                assertTrue(repository.rewardFailures(1).isEmpty());
                assertEquals(1, notices.get());
            }
        }
    }

    private static Role role(long id) {
        return proxy(Role.class, (self, method, args) -> switch (method.getName()) {
            case "getIdLong" -> id;
            case "getName" -> "Reward " + id;
            case "isManaged", "isPublicRole" -> false;
            case "getPermissionsRaw" -> 0L;
            default -> throw new AssertionError(method);
        });
    }

    private static <T> T action(Class<T> type, java.util.function.Supplier<?> result) {
        return proxy(type, (self, method, args) -> method.getName().equals("complete") ? result.get() : self);
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(25);
        assertTrue(condition.getAsBoolean());
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }
}
