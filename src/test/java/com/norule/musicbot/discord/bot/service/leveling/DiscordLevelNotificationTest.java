package com.norule.musicbot.discord.bot.service.leveling;

import com.norule.musicbot.discord.bot.gateway.listener.MessageStatsListener;
import com.norule.musicbot.domain.leveling.LevelFormula;
import com.norule.musicbot.domain.leveling.LevelRepository;
import com.norule.musicbot.domain.leveling.LevelRepository.NoticeReason;
import com.norule.musicbot.domain.leveling.LevelRepository.NoticeStatus;
import com.norule.musicbot.domain.leveling.LevelSettings;
import com.norule.musicbot.i18n.I18nService;
import com.norule.musicbot.service.leveling.LevelingService;
import com.norule.musicbot.storage.sqlite.LevelingSqliteRepository;
import com.norule.musicbot.storage.sqlite.SqliteDatabase;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.SelfMember;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.channel.ChannelType;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.entities.channel.concrete.ThreadChannel;
import net.dv8tion.jda.api.entities.channel.concrete.VoiceChannel;
import net.dv8tion.jda.api.entities.channel.unions.ChannelUnion;
import net.dv8tion.jda.api.entities.channel.unions.GuildChannelUnion;
import net.dv8tion.jda.api.entities.channel.unions.MessageChannelUnion;
import net.dv8tion.jda.api.events.channel.ChannelDeleteEvent;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.requests.ErrorResponse;
import net.dv8tion.jda.api.requests.Response;
import net.dv8tion.jda.api.requests.restaction.AuditableRestAction;
import net.dv8tion.jda.api.requests.restaction.CacheRestAction;
import net.dv8tion.jda.api.requests.restaction.MessageCreateAction;
import net.dv8tion.jda.api.utils.messages.MessageCreateData;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

class DiscordLevelNotificationTest {
    private static final Instant NOW = Instant.parse("2026-12-01T12:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    @TempDir Path temp;

    @Test
    void outboxWorkerSendsToGuildChannelsAndGrantsRewardsWithoutShowingThem() throws InterruptedException {
        var database = new SqliteDatabase(temp.resolve("outbox.db"));
        var repository = new LevelingSqliteRepository(database);
        var discord = new FakeDiscord();
        int original = 10;
        int selected = 11;
        int rewardGranted = 12;
        int denied = 13;
        int missing = 14;
        int rewardFails = 15;
        int voiceSource = 16;
        int threadSource = 17;
        enqueue(repository, original, discord.guild(original, 80, TextChannel.class, true), LevelSettings.Destination.ORIGINAL, 80, 0);
        enqueue(repository, selected, discord.guild(selected, 81, TextChannel.class, true), LevelSettings.Destination.CHANNEL, 80, 81);
        discord.roles.put((long) rewardGranted, mock(Role.class, (self, method, args) -> switch (method.getName()) {
            case "getIdLong" -> 98L;
            case "getName" -> "Level one reward";
            case "isPublicRole", "isManaged" -> false;
            case "getPermissionsRaw" -> 0L;
            default -> throw new AssertionError(method);
        }));
        repository.updateReward(rewardGranted, 500, new LevelRepository.Reward(1, 98), true, NOW);
        enqueue(repository, rewardGranted, discord.guild(rewardGranted, 86, TextChannel.class, true),
                LevelSettings.Destination.ORIGINAL, 86, 0);
        enqueue(repository, denied, discord.guild(denied, 83, TextChannel.class, false), LevelSettings.Destination.ORIGINAL, 83, 0);
        enqueue(repository, missing, discord.guild(missing, 84, TextChannel.class, true), LevelSettings.Destination.ORIGINAL, 91, 0);
        repository.updateReward(rewardFails, 500, new LevelRepository.Reward(1, 999), true, NOW);
        enqueue(repository, rewardFails, discord.guild(rewardFails, 85, TextChannel.class, true),
                LevelSettings.Destination.ORIGINAL, 85, 0);
        enqueue(repository, voiceSource, discord.guild(voiceSource, 87, VoiceChannel.class, true),
                LevelSettings.Destination.ORIGINAL, 87, 0);
        enqueue(repository, threadSource, discord.guild(threadSource, 88, ThreadChannel.class, true),
                LevelSettings.Destination.ORIGINAL, 88, 0);

        try (var leveling = new LevelingService(new LevelingSqliteRepository(database), CLOCK);
             var delivery = new DiscordLevelingDelivery(leveling, CLOCK, () -> discord.jda,
                     () -> I18nService.load(temp, "en"), ignored -> "en", (guild, id) -> assertEquals(91L, id))) {
            List<Integer> delivered = List.of(original, selected, rewardGranted, rewardFails, voiceSource, threadSource);
            await(() -> delivered.stream().allMatch(guildId -> repository.recentNotices(guildId).getFirst().status() == NoticeStatus.SENT));
            for (int guildId : delivered) {
                assertEquals(NoticeStatus.SENT, repository.recentNotices(guildId).getFirst().status(), "guild " + guildId);
                assertEquals(105, repository.rank(guildId, 1).profile().totalXp());
                var message = discord.sent.get((long) guildId);
                assertEquals("Congratulations Alex! **Lv. 0 → Lv. 1**.", message.getEmbeds().getFirst().getDescription());
                var embed = message.getEmbeds().getFirst();
                assertEquals("https://example.com/avatar.png", embed.getThumbnail().getUrl());
                assertEquals(List.of("105", "#1", "░░░░░░░░░░ 3%"),
                        embed.getFields().stream().map(field -> field.getValue()).toList());
                assertEquals("", message.toData().getString("content", ""));
                assertMentionsDisabled(message);
            }
            assertEquals(80, repository.recentNotices(original).getFirst().channelId());
            assertEquals(81, repository.recentNotices(selected).getFirst().channelId());
            assertEquals(Set.of(98L), repository.managedRoles(rewardGranted, 1));
            assertEquals(Map.of((long) rewardGranted, 98L), discord.grantedRoles);
            assertEquals(NoticeStatus.FAILED, repository.recentNotices(denied).getFirst().status());
            assertEquals(NoticeReason.MISSING_EMBED_PERMISSION, repository.recentNotices(denied).getFirst().reason());
            assertEquals(105, repository.rank(denied, 1).profile().totalXp());
            assertEquals(NoticeStatus.RETRY, repository.recentNotices(missing).getFirst().status());
            assertEquals(NoticeReason.CHANNEL_MISSING, repository.recentNotices(missing).getFirst().reason());
            assertFalse(discord.sent.containsKey((long) denied));
            assertFalse(discord.sent.containsKey((long) missing));
        }
    }

    @Test
    void gatewayDeletionResetsOnlyTheMatchingDestinationAndCommitsQueuedXp() throws Exception {
        var database = new SqliteDatabase(temp.resolve("gateway.db"));
        var repository = new LevelingSqliteRepository(database);
        var discord = new FakeDiscord();
        Guild guild = discord.guild(21, 100, TextChannel.class, true);
        var notice = customNotice(101);
        var original = LevelSettings.DEFAULT.withEnabled(true).withNotification(notice);
        var published = new java.util.concurrent.CopyOnWriteArrayList<Long>();
        try (var leveling = new LevelingService(repository, CLOCK, published::add);
             var listener = new MessageStatsListener(null, null,
                     new DiscordLevelingEvents(leveling, CLOCK, () -> I18nService.load(temp, "en"), ignored -> "en"))) {
            var previous = leveling.saveSettings(21, 500, 0, original);
            listener.onChannelDelete(deletion(discord.jda, guild, 102, ChannelType.TEXT));
            assertSame(previous, leveling.active(21));
            leveling.text(21, 1, 100, 0, Set.of(), 1, NOW, "queued experience");

            listener.onChannelDelete(deletion(discord.jda, guild, 101, ChannelType.GUILD_PUBLIC_THREAD));
            listener.onChannelDelete(deletion(discord.jda, guild, 101, ChannelType.GUILD_PUBLIC_THREAD));

            await(() -> published.size() == 1);
            var saved = leveling.active(21);
            assertEquals(previous.revision() + 1, saved.revision());
            assertEquals(original.withNotification(notice.withDestination(LevelSettings.Destination.ORIGINAL, 0)), saved.settings());
            assertEquals(saved, new LevelingSqliteRepository(database).settings(21));
            assertTrue(repository.rank(21, 1).profile().textXp() > 0);
            assertEquals(List.of(21L), published);

            var disabled = leveling.saveSettings(21, 500, saved.revision(), original.withEnabled(false));
            listener.onChannelDelete(deletion(discord.jda, guild, 101, ChannelType.TEXT));
            await(() -> repository.settings(21).revision() == disabled.revision() + 1);
            assertNull(leveling.active(21));
            assertEquals(disabled.revision() + 1, repository.settings(21).revision());
            assertEquals(saved.settings().notification(), repository.settings(21).settings().notification());
        }
    }

    @Test
    void confirmsMissingChannelFromLookupOrSendAndDeliversOnceToTheAllowedOriginal() throws Exception {
        var repository = new LevelingSqliteRepository(new SqliteDatabase(temp.resolve("fallback.db")));
        var discord = new FakeDiscord();
        for (long guildId : List.of(21L, 22L, 23L, 24L)) {
            long source = guildId == 24 ? 101 : 100;
            var guild = discord.guild(guildId, 100, TextChannel.class, guildId != 23);
            enqueue(repository, guildId, guild, customNotice(101), source);
        }
        discord.addChannel(22, 101, TextChannel.class);
        discord.rejectedSends.put(22L, discordError(ErrorResponse.UNKNOWN_CHANNEL));
        var lookedUp = ConcurrentHashMap.<Long>newKeySet();
        try (var leveling = new LevelingService(repository, CLOCK);
             var delivery = new DiscordLevelingDelivery(leveling, CLOCK, () -> discord.jda,
                     () -> I18nService.load(temp, "en"), ignored -> "en", (guild, id) -> {
                         assertEquals(101L, id);
                         assertTrue(lookedUp.add(guild.getIdLong()));
                         throw discordError(ErrorResponse.UNKNOWN_CHANNEL);
                     })) {
            await(() -> List.of(21L, 22L, 23L, 24L).stream().allMatch(guildId ->
                    repository.recentNotices(guildId).getFirst().status() != NoticeStatus.QUEUED));
            assertEquals(Set.of(21L, 23L, 24L), lookedUp);
            assertEquals(Set.of(21L, 22L), discord.sent.keySet());
            for (long guildId : List.of(21L, 22L, 23L, 24L)) {
                var saved = leveling.active(guildId);
                assertEquals(2, saved.revision());
                assertEquals(customNotice(101).withDestination(LevelSettings.Destination.ORIGINAL, 0), saved.settings().notification());
                assertEquals(saved, repository.settings(guildId));
                assertEquals(105, repository.rank(guildId, 1).profile().totalXp());
            }
            for (long guildId : List.of(21L, 22L)) {
                var result = repository.recentNotices(guildId).getFirst();
                assertEquals(NoticeStatus.SENT, result.status());
                assertEquals(100, result.channelId());
                var embed = discord.sent.get(guildId).getEmbeds().getFirst();
                assertEquals("New level 1", embed.getTitle());
                assertEquals("Alex is now level 1", embed.getDescription());
                assertEquals(0x123456, embed.getColorRaw());
                assertEquals("https://example.com/image.png", embed.getImage().getUrl());
            }
            assertEquals(NoticeReason.MISSING_EMBED_PERMISSION, repository.recentNotices(23).getFirst().reason());
            assertEquals(NoticeStatus.FAILED, repository.recentNotices(24).getFirst().status());
            assertEquals(NoticeReason.CHANNEL_MISSING, repository.recentNotices(24).getFirst().reason());
            assertTrue(repository.pendingJobs(NOW.plusSeconds(300), 20).isEmpty());
        }
    }

    @Test
    void uncertainLookupFailuresAndConcurrentAdminEditKeepTheSelectedDestination() throws Exception {
        var repository = new LevelingSqliteRepository(new SqliteDatabase(temp.resolve("concurrent.db")));
        var discord = new FakeDiscord();
        for (long guildId : List.of(21L, 22L, 23L, 24L, 25L)) {
            enqueue(repository, guildId, discord.guild(guildId, 100, TextChannel.class, true), customNotice(101), 100);
        }
        var entered = new CountDownLatch(1);
        var confirmDeletion = new CountDownLatch(1);
        try (var leveling = new LevelingService(repository, CLOCK);
             var delivery = new DiscordLevelingDelivery(leveling, CLOCK, () -> discord.jda,
                     () -> I18nService.load(temp, "en"), ignored -> "en", (guild, id) -> {
                         assertEquals(101L, id);
                         switch ((int) guild.getIdLong()) {
                             case 21 -> throw discordError(ErrorResponse.MISSING_ACCESS);
                             case 22 -> throw new CompletionException(new TimeoutException());
                             case 23 -> throw new CompletionException(new IOException("connection lost"));
                             case 24 -> { return; } // Discord still knows about the uncached channel.
                             case 25 -> {
                                 entered.countDown();
                                 try {
                                     assertTrue(confirmDeletion.await(8, TimeUnit.SECONDS));
                                 } catch (InterruptedException stopped) {
                                     Thread.currentThread().interrupt();
                                     throw new AssertionError(stopped);
                                 }
                                 throw discordError(ErrorResponse.UNKNOWN_CHANNEL);
                             }
                             default -> throw new AssertionError(guild.getIdLong());
                         }
                     })) {
            try {
                assertTrue(entered.await(8, TimeUnit.SECONDS));
                var old = leveling.active(25);
                discord.addChannel(25, 103, TextChannel.class);
                leveling.saveSettings(25, 500, old.revision(), old.settings().withNotification(customNotice(103)));
            } finally {
                confirmDeletion.countDown();
            }
            await(() -> repository.recentNotices(25).getFirst().status() == NoticeStatus.SENT);
            for (long guildId : List.of(21L, 22L, 23L, 24L)) {
                assertEquals(1, leveling.active(guildId).revision());
                assertEquals(customNotice(101), repository.settings(guildId).settings().notification());
                assertFalse(discord.sent.containsKey(guildId));
            }
            assertEquals(NoticeReason.DISCORD_PERMISSION, repository.recentNotices(21).getFirst().reason());
            assertEquals(NoticeReason.TIMEOUT, repository.recentNotices(22).getFirst().reason());
            assertEquals(NoticeReason.DISCORD_ERROR, repository.recentNotices(23).getFirst().reason());
            assertEquals(NoticeReason.CHANNEL_MISSING, repository.recentNotices(24).getFirst().reason());
            assertEquals(customNotice(103), repository.settings(25).settings().notification());
            assertEquals(2, repository.settings(25).revision());
            assertEquals(103, repository.recentNotices(25).getFirst().channelId());
        }
    }

    @Test
    void sampleAndDeliveryShareRenderingAndOnlyTheLevelingMemberCanBePinged() {
        var discord = new FakeDiscord();
        discord.guild(20, 90, TextChannel.class, true);
        Member member = discord.members.get(20L);
        var i18n = I18nService.load(temp, "en");
        for (boolean embed : List.of(false, true)) {
            var notice = new LevelSettings.Notification(LevelSettings.Destination.ORIGINAL, 0, embed,
                    LevelSettings.NoticeWhen.EVERY_LEVEL, 1, 0x123456, "https://example.com/image.png", true,
                    "@everyone @here <@&2> <@3> {user} {username} {old_level} {level} {xp} {rank} {role} {server}",
                    "New level {level}", true, true, true, true, true, 30, Set.of());
            var sample = DiscordLevelNotification.sample(notice, member, LevelFormula.DEFAULT, i18n, "en");
            var actual = DiscordLevelNotification.render(notice, member, 2, 3, 573, 3, LevelFormula.DEFAULT,
                    "Sample reward", i18n, "en", false);
            var allowed = actual.toData().getObject("allowed_mentions");
            assertEquals(0, allowed.getArray("parse").length());
            assertEquals(1, allowed.getArray("users").length());
            assertEquals("1", allowed.getArray("users").getString(0));
            assertFalse(allowed.hasKey("roles"));
            assertTrue(actual.getContent().startsWith("<@1>"));
            assertEquals("Level-up test notification\n" + actual.getContent(), sample.getContent());
            if (embed) {
                assertEquals(actual.toData().getArray("embeds").toString(), sample.toData().getArray("embeds").toString());
                var card = actual.getEmbeds().getFirst();
                assertEquals("New level 3", card.getTitle());
                assertEquals("https://example.com/image.png", card.getImage().getUrl());
                assertEquals("https://example.com/avatar.png", card.getThumbnail().getUrl());
                assertEquals(List.of("573", "#3", "███░░░░░░░ 33%", "Sample reward"),
                        card.getFields().stream().map(field -> field.getValue()).toList());
            }
        }
        for (String lang : List.of("zh-TW", "zh-CN", "en")) {
            var card = DiscordLevelNotification.sample(LevelSettings.Notification.DEFAULT, member, LevelFormula.DEFAULT, i18n, lang);
            assertTrue(card.getEmbeds().getFirst().getDescription().contains("Lv. 2 → Lv. 3"));
            assertEquals(3, card.getEmbeds().getFirst().getFields().size());
            assertNotEquals("leveling.notification_test", card.getContent());
            assertMentionsDisabled(card);
        }
    }

    @Test
    void plainTemplateCannotPingOrRevealRewardsWhenTogglesAreOff() {
        var discord = new FakeDiscord();
        discord.guild(20, 90, TextChannel.class, true);
        var notice = new LevelSettings.Notification(LevelSettings.Destination.ORIGINAL, 0, false,
                LevelSettings.NoticeWhen.EVERY_LEVEL, 1, 0x2B9D8F, "", false, "@everyone <@1> {user} {role}");
        var message = DiscordLevelNotification.render(notice, discord.members.get(20L), 2, 3, 573, 3,
                LevelFormula.DEFAULT, "Earned reward", I18nService.load(temp, "en"), "en", false);
        assertTrue(message.getContent().startsWith("@everyone <@1> Alex\n"));
        assertFalse(message.getContent().contains("Earned reward"));
        assertMentionsDisabled(message);
    }

    private static void assertMentionsDisabled(MessageCreateData message) {
        var allowed = message.toData().getObject("allowed_mentions");
        assertEquals(0, allowed.getArray("parse").length());
        assertFalse(allowed.hasKey("users"));
        assertFalse(allowed.hasKey("roles"));
    }

    private static void enqueue(LevelingSqliteRepository repository, long guildId, Guild guild,
                                LevelSettings.Destination destination, long source, long target) {
        var notice = new LevelSettings.Notification(destination, target, true, LevelSettings.NoticeWhen.EVERY_LEVEL,
                1, 0x2B9D8F, "", false, "");
        enqueue(repository, guildId, guild, notice, source);
    }

    private static void enqueue(LevelingSqliteRepository repository, long guildId, Guild guild,
                                LevelSettings.Notification notice, long source) {
        assertNotNull(guild);
        var settings = LevelSettings.DEFAULT.withEnabled(true).withNotification(notice);
        long revision = repository.saveSettings(guildId, 500, 0, settings, NOW).revision();
        repository.adjust(guildId, 500, 1, LevelRepository.Adjustment.SET, 82, "seed", NOW);
        repository.award(List.of(new LevelRepository.Award(guildId, 1, source, LevelRepository.Source.TEXT,
                "text:1", NOW, LocalDate.ofInstant(NOW, ZoneOffset.UTC), 23, 3_000, 60, 0, null, revision)));
    }

    private static LevelSettings.Notification customNotice(long channelId) {
        return new LevelSettings.Notification(LevelSettings.Destination.CHANNEL, channelId, true,
                LevelSettings.NoticeWhen.SPECIFIC, 2, 0x123456, "https://example.com/image.png", true,
                "{user} is now level {level}", "New level {level}", false, true, false, true, true, 0, Set.of(1, 4));
    }

    private static ChannelDeleteEvent deletion(JDA jda, Guild guild, long id, ChannelType type) {
        InvocationHandler handler = (self, method, args) -> switch (method.getName()) {
            case "getType" -> type;
            case "getIdLong" -> id;
            case "getGuild" -> guild;
            default -> throw new AssertionError(method);
        };
        var channel = (ChannelUnion) Proxy.newProxyInstance(ChannelUnion.class.getClassLoader(),
                new Class<?>[]{ChannelUnion.class, GuildChannelUnion.class}, handler);
        return new ChannelDeleteEvent(jda, 1, channel);
    }

    private static ErrorResponseException discordError(ErrorResponse reason) {
        return ErrorResponseException.create(reason, new Response(new IOException("simulated Discord response"), Set.of()));
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(12).toNanos();
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(25);
        assertTrue(condition.getAsBoolean(), "expected the outbox worker to finish");
    }

    private static final class FakeDiscord {
        final Map<Long, Guild> guilds = new HashMap<>();
        final Map<Long, Member> members = new HashMap<>();
        final Map<Long, Role> roles = new HashMap<>();
        final Map<Long, Map<Long, Object>> channels = new ConcurrentHashMap<>();
        final Map<Long, RuntimeException> rejectedSends = new ConcurrentHashMap<>();
        final Map<Long, Long> grantedRoles = new ConcurrentHashMap<>();
        final Map<Long, MessageCreateData> sent = new ConcurrentHashMap<>();
        final JDA jda = mock(JDA.class, (self, method, args) -> guilds.get((Long) args[0]));

        void addChannel(long guildId, long channelId, Class<?> type) {
            var union = mock(MessageChannelUnion.class, (self, method, args) -> channelId);
            var message = mock(Message.class, (self, method, args) -> union);
            Object channel = mock(type, (self, method, args) -> switch (method.getName()) {
                case "canTalk" -> true;
                case "isArchived", "isLocked" -> false;
                case "getGuild" -> guilds.get(guildId);
                case "sendMessage" -> mock(MessageCreateAction.class, (action, called, parameters) -> {
                    if ("submit".equals(called.getName())) {
                        var rejection = rejectedSends.remove(guildId);
                        if (rejection != null) return CompletableFuture.failedFuture(rejection);
                        assertNull(sent.putIfAbsent(guildId, (MessageCreateData) args[0]));
                        return CompletableFuture.completedFuture(message);
                    }
                    return action;
                });
                default -> throw new AssertionError(method);
            });
            channels.computeIfAbsent(guildId, ignored -> new ConcurrentHashMap<>()).put(channelId, channel);
        }

        Guild guild(long guildId, long channelId, Class<?> type, boolean embedPermission) {
            addChannel(guildId, channelId, type);
            var user = mock(User.class, (self, method, args) -> switch (method.getName()) {
                case "isBot" -> false;
                case "getName" -> "alex";
                default -> throw new AssertionError(method);
            });
            var member = mock(Member.class, (self, method, args) -> switch (method.getName()) {
                case "getUser" -> user;
                case "getEffectiveName" -> "Alex";
                case "getEffectiveAvatarUrl" -> "https://example.com/avatar.png";
                case "getAsMention" -> "<@1>";
                case "getId" -> "1";
                case "getIdLong" -> 1L;
                case "getGuild" -> guilds.get(guildId);
                case "getRoles" -> List.of();
                default -> throw new AssertionError(method);
            });
            Guild guild = mock(Guild.class, (self, method, args) -> switch (method.getName()) {
                case "getIdLong" -> guildId;
                case "getName" -> "Test server";
                case "getJDA" -> jda;
                case "getGuildChannelById" -> {
                    Object channel = channels.get(guildId).get((long) args[0]);
                    yield channel instanceof ThreadChannel ? null : channel;
                }
                case "getThreadChannelById" -> {
                    Object channel = channels.get(guildId).get((long) args[0]);
                    yield channel instanceof ThreadChannel ? channel : null;
                }
                case "getSelfMember" -> mock(SelfMember.class, (bot, permission, parameters) -> embedPermission);
                case "getChannels" -> List.of();
                case "getRoleById" -> {
                    Role role = roles.get(guildId);
                    yield role != null && role.getIdLong() == Long.parseLong(args[0].toString()) ? role : null;
                }
                case "addRoleToMember" -> mock(AuditableRestAction.class, (action, called, parameters) -> {
                    if ("complete".equals(called.getName())) {
                        assertNull(grantedRoles.putIfAbsent(guildId, ((Role) args[1]).getIdLong()));
                        return null;
                    }
                    return action;
                });
                case "retrieveMemberById" -> mock(CacheRestAction.class, (action, called, parameters) ->
                        "complete".equals(called.getName()) ? member : action);
                default -> throw new AssertionError(method);
            });
            guilds.put(guildId, guild);
            members.put(guildId, member);
            return guild;
        }
    }

    private static <T> T mock(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }
}
