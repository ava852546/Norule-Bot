package com.norule.musicbot.discord.bot.service.leveling;

import com.norule.musicbot.discord.bot.gateway.listener.MessageStatsListener;
import com.norule.musicbot.domain.leveling.LevelFormula;
import com.norule.musicbot.domain.leveling.LevelRepository;
import com.norule.musicbot.domain.leveling.LevelRepository.NoticeReason;
import com.norule.musicbot.domain.leveling.LevelRepository.NoticeStatus;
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
import java.util.concurrent.atomic.AtomicReference;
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
            await(() -> repository.managedRoles(rewardGranted, 1).equals(Set.of(98L)));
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

    @Test
    void confirmedRoleDeletionUnblocksRewardNoticeAndStopsCreatingRoleJobs(@TempDir Path temp) throws Exception {
        var database = new SqliteDatabase(temp.resolve("leveling.db"));
        var repository = new LevelingSqliteRepository(database);
        var discord = new FakeDiscord();
        Guild guild = discord.guild(1, 80, TextChannel.class, true);
        var notice = new LevelSettings.Notification(LevelSettings.Destination.ORIGINAL, 0, true,
                LevelSettings.NoticeWhen.REWARD, 1, 0x2B9D8F, "", false, "");
        repository.updateReward(1, 500, new LevelRepository.Reward(1, 98), true, NOW);
        enqueue(repository, 1, guild, notice, 80);
        var i18n = I18nService.load(temp, "en");
        try (var leveling = new LevelingService(repository, CLOCK)) {
            var verify = new DiscordLevelRewards(leveling, CLOCK, ignored -> Set.of(98L));
            verify.verify(guild, Set.of(), false, () -> true);
            assertEquals(LevelRepository.RewardState.UNVERIFIED, repository.rewardRules(1).getFirst().state());
            try (var delivery = new DiscordLevelingDelivery(leveling, CLOCK, () -> discord.jda, () -> i18n, ignored -> "en",
                    (ignored, id) -> fail("Unexpected channel verify"), ignored -> Set.of(98L))) {
                delivery.checkRewards(1, 98, null, 0);
                await(() -> repository.recentNotices(1).getFirst().reason() == NoticeReason.REWARD_INVALID);
                await(() -> repository.pendingJobs(NOW, 10).isEmpty());
                assertEquals(NoticeStatus.SKIPPED, repository.recentNotices(1).getFirst().status());
                assertTrue(discord.grantedRoles.isEmpty());
                assertTrue(discord.sent.isEmpty());
            }
        }
        var restarted = new LevelingSqliteRepository(database);
        var rule = restarted.rewardRules(1).getFirst();
        assertEquals(new LevelRepository.Reward(1, 98), rule.reward());
        assertEquals(LevelRepository.RewardState.INVALID, rule.state());
        assertEquals(RoleAssignmentReason.MISSING, rule.reason());
        long revision = restarted.settings(1).revision();
        restarted.award(List.of(new LevelRepository.Award(1, 2, 80, LevelRepository.Source.TEXT,
                "next-member", NOW, LocalDate.ofInstant(NOW, ZoneOffset.UTC), 105, 3_000, 0, 0, null, revision)));
        var pending = restarted.pendingJobs(NOW, 10);
        assertEquals(List.of(LevelRepository.JobKind.NOTIFICATION), pending.stream().map(LevelRepository.Job::kind).toList());
        assertEquals(NoticeReason.REWARD_INVALID, restarted.notificationRewardReason(pending.getFirst()));
    }

    @Test
    void aConfirmedDeletedRewardDoesNotSuppressTheOrdinaryNoticeOrResendItOnRestart() throws Exception {
        var database = new SqliteDatabase(temp.resolve("deleted-role-notice.db"));
        var repository = new LevelingSqliteRepository(database);
        var discord = new FakeDiscord();
        Guild guild = discord.guild(1, 80, TextChannel.class, true);
        repository.updateReward(1, 500, new LevelRepository.Reward(1, 98), true, NOW);
        enqueue(repository, 1, guild, LevelSettings.Destination.ORIGINAL, 80, 0);
        var i18n = I18nService.load(temp, "zh-TW");
        try (var leveling = new LevelingService(repository, CLOCK)) {
            var verify = new DiscordLevelRewards(leveling, CLOCK, ignored -> Set.of());
            verify.verify(guild, Set.of(98L), false, () -> true);
            assertEquals(LevelRepository.RewardState.INVALID, repository.rewardRules(1).getFirst().state());
            try (var delivery = new DiscordLevelingDelivery(leveling, CLOCK, () -> discord.jda, () -> i18n, ignored -> "zh-TW")) {
                await(() -> repository.recentNotices(1).getFirst().status() == NoticeStatus.SENT);
                await(() -> repository.pendingJobs(NOW, 10).isEmpty());
            }
        }
        assertEquals(105, repository.rank(1, 1).profile().totalXp());
        assertTrue(discord.grantedRoles.isEmpty());
        assertEquals(1, discord.nonces.size());
        var restarted = new LevelingSqliteRepository(database);
        assertEquals(NoticeStatus.SENT, restarted.recentNotices(1).getFirst().status());
        assertTrue(restarted.pendingJobs(NOW, 10).isEmpty());
    }

    @Test
    void retriesACommittedDiscordSendWithTheSameNonceAfterLocalCommitFailure(@TempDir Path temp) throws Exception {
        var database = new SqliteDatabase(temp.resolve("leveling.db"));
        var repository = new LevelingSqliteRepository(database);
        var discord = new FakeDiscord();
        discord.acceptNonceReplay = true;
        enqueue(repository, 1, discord.guild(1, 80, TextChannel.class, true), LevelSettings.Destination.ORIGINAL, 80, 0);
        database.write("test", "installTrigger", SqliteDatabase.Priority.CRITICAL, connection -> {
            try (var statement = connection.createStatement()) {
                statement.execute("""
                        CREATE TRIGGER fail_notice_commit BEFORE UPDATE ON level_notice_results
                        WHEN NEW.status = 'SENT' BEGIN SELECT RAISE(ABORT, 'simulated commit failure'); END
                        """);
            }
            return null;
        });
        var i18n = I18nService.load(temp, "en");
        try (var leveling = new LevelingService(repository, CLOCK);
             var delivery = new DiscordLevelingDelivery(leveling, CLOCK, () -> discord.jda, () -> i18n, ignored -> "en")) {
            await(() -> discord.sent.containsKey(1L));
        }
        assertEquals(NoticeStatus.QUEUED, repository.recentNotices(1).getFirst().status());
        assertEquals(1, repository.pendingJobs(NOW, 10).size());
        database.write("test", "removeTrigger", SqliteDatabase.Priority.CRITICAL, connection -> {
            try (var statement = connection.createStatement()) {
                statement.execute("DROP TRIGGER fail_notice_commit");
            }
            return null;
        });
        var restarted = new LevelingSqliteRepository(database);
        try (var leveling = new LevelingService(restarted, CLOCK);
             var delivery = new DiscordLevelingDelivery(leveling, CLOCK, () -> discord.jda, () -> i18n, ignored -> "en")) {
            await(() -> restarted.recentNotices(1).getFirst().status() == NoticeStatus.SENT);
            assertTrue(restarted.pendingJobs(NOW, 10).isEmpty());
        }
        assertEquals(1, discord.sent.size());
        assertTrue(discord.nonces.size() >= 2);
        assertEquals(1, Set.copyOf(discord.nonces).size());
        assertEquals(105, restarted.rank(1, 1).profile().totalXp());
    }

    @Test
    void aSlowRoleRequestDoesNotBlockOtherGuildsOrOrdinaryNotices(@TempDir Path temp) throws Exception {
        var repository = new LevelingSqliteRepository(new SqliteDatabase(temp.resolve("leveling.db")));
        var discord = new FakeDiscord();
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        discord.beforeGrant = guildId -> {
            if (guildId != 1) return;
            started.countDown();
            try {
                assertTrue(release.await(10, TimeUnit.SECONDS));
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                throw new java.util.concurrent.CancellationException();
            }
        };
        for (long id : List.of(1L, 2L)) {
            discord.roles.put(id, rewardRole(98));
            repository.updateReward(id, 500, new LevelRepository.Reward(1, 98), true, NOW);
            enqueue(repository, id, discord.guild(id, 80, TextChannel.class, true), LevelSettings.Destination.ORIGINAL, 80, 0);
        }
        var i18n = I18nService.load(temp, "en");
        try (var leveling = new LevelingService(repository, CLOCK);
             var delivery = new DiscordLevelingDelivery(leveling, CLOCK, () -> discord.jda, () -> i18n, ignored -> "en")) {
            assertTrue(started.await(8, TimeUnit.SECONDS));
            try {
                await(() -> repository.managedRoles(2, 1).equals(Set.of(98L))
                        && repository.recentNotices(1).getFirst().status() == NoticeStatus.SENT
                        && repository.recentNotices(2).getFirst().status() == NoticeStatus.SENT);
                assertFalse(discord.grantedRoles.containsKey(1L));
            } finally {
                release.countDown();
            }
            await(() -> repository.managedRoles(1, 1).equals(Set.of(98L)));
        }
    }

    @Test
    void restartReconcilesHeldRolesOnlyWhenAStoredGrantIntentExists(@TempDir Path temp) throws Exception {
        var database = new SqliteDatabase(temp.resolve("leveling.db"));
        var repository = new LevelingSqliteRepository(database);
        var discord = new FakeDiscord();
        for (long id : List.of(1L, 2L)) {
            discord.roles.put(id, rewardRole(98));
            discord.heldRoleGuilds.add(id);
            repository.updateReward(id, 500, new LevelRepository.Reward(1, 98), true, NOW);
            var notice = new LevelSettings.Notification(LevelSettings.Destination.ORIGINAL, 0, true,
                    LevelSettings.NoticeWhen.REWARD, 1, 0x2B9D8F, "", false, "");
            enqueue(repository, id, discord.guild(id, 80, TextChannel.class, true), notice, 80);
        }
        var job = repository.pendingJobs(NOW, 10).stream().filter(item -> item.guildId() == 1).findFirst().orElseThrow();
        long revision = repository.settings(1).revision();
        assertTrue(repository.updateRewardState(1, revision, repository.rewardRules(1).getFirst(),
                LevelRepository.RewardState.ACTIVE, null, NOW));
        assertTrue(repository.beginRoleGrant(job, revision, repository.rewardRules(1).getFirst()));
        assertTrue(repository.managedRoles(1, 1).isEmpty());
        assertEquals(Set.of(98L), repository.pendingRoleGrants(1, 1));

        var restarted = new LevelingSqliteRepository(database);
        var i18n = I18nService.load(temp, "en");
        try (var leveling = new LevelingService(restarted, CLOCK);
             var delivery = new DiscordLevelingDelivery(leveling, CLOCK, () -> discord.jda, () -> i18n, ignored -> "en")) {
            await(() -> restarted.recentNotices(1).getFirst().status() == NoticeStatus.SENT
                    && restarted.recentNotices(2).getFirst().reason() == NoticeReason.REWARD_ALREADY_GRANTED);
        }
        assertEquals(Set.of(98L), restarted.managedRoles(1, 1));
        assertTrue(restarted.pendingRoleGrants(1, 1).isEmpty());
        assertTrue(restarted.managedRoles(2, 1).isEmpty());
        assertTrue(discord.grantedRoles.isEmpty());
        assertEquals(105, restarted.rank(1, 1).profile().totalXp());
    }

    private static Role rewardRole(long id) {
        return rewardRole(id, () -> false);
    }

    private static Role rewardRole(long id, BooleanSupplier protectedRole) {
        return mock(Role.class, (self, method, args) -> switch (method.getName()) {
            case "getIdLong" -> id;
            case "getName" -> "Level one reward";
            case "isPublicRole", "isManaged" -> false;
            case "getPermissionsRaw" -> protectedRole.getAsBoolean()
                    ? net.dv8tion.jda.api.Permission.ADMINISTRATOR.getRawValue() : 0L;
            default -> throw new AssertionError(method);
        });
    }

    @Test
    void queuedRoleWriteIsCancelledIfTheRoleGainsProtectedPermissions(@TempDir Path temp) {
        var repository = new LevelingSqliteRepository(new SqliteDatabase(temp.resolve("leveling.db")));
        var discord = new FakeDiscord();
        var protectedRole = new java.util.concurrent.atomic.AtomicBoolean();
        discord.roles.put(1L, rewardRole(98, protectedRole::get));
        discord.beforeGrant = ignored -> protectedRole.set(true);
        Guild guild = discord.guild(1, 80, TextChannel.class, true);
        repository.saveSettings(1, 500, 0, LevelSettings.DEFAULT.withEnabled(true), NOW);
        repository.updateReward(1, 500, new LevelRepository.Reward(1, 98), true, NOW);
        repository.adjust(1, 500, 1, LevelRepository.Adjustment.SET, 150, "seed", NOW);
        try (var leveling = new LevelingService(repository, CLOCK)) {
            var job = repository.pendingJobs(NOW, 10).getFirst();
            var delivery = new DiscordLevelRewards(leveling, CLOCK, ignored -> Set.of(98L));
            delivery.sync(guild, discord.members.get(1L), leveling.active(1), job, 1, NOW, () -> repository.jobCurrent(job));
        }
        assertTrue(discord.grantedRoles.isEmpty());
        assertTrue(repository.pendingRoleGrants(1, 1).isEmpty());
        assertTrue(repository.pendingJobs(NOW.plusSeconds(300), 10).isEmpty());
        assertEquals(RoleAssignmentReason.PROTECTED_ROLE, repository.rewardRules(1).getFirst().reason());
    }

    @Test
    void transientRewardDeliveryExhaustsItsRetryBudgetAndReleasesRewardNotices(@TempDir Path temp) {
        var repository = new LevelingSqliteRepository(new SqliteDatabase(temp.resolve("leveling.db")));
        var discord = new FakeDiscord();
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        discord.roles.put(1L, rewardRole(98));
        discord.beforeGrant = ignored -> {
            attempts.incrementAndGet();
            throw new java.util.concurrent.CompletionException(new IOException("simulated connection failure"));
        };
        Guild guild = discord.guild(1, 80, TextChannel.class, true);
        var notice = new LevelSettings.Notification(LevelSettings.Destination.ORIGINAL, 0, true,
                LevelSettings.NoticeWhen.REWARD, 1, 0x2B9D8F, "", false, "");
        repository.updateReward(1, 500, new LevelRepository.Reward(1, 98), true, NOW);
        enqueue(repository, 1, guild, notice, 80);
        Instant horizon = NOW.plusSeconds(300);
        try (var leveling = new LevelingService(repository, CLOCK)) {
            var rewards = new DiscordLevelRewards(leveling, CLOCK, ignored -> Set.of(98L));
            for (int attempt = 0; attempt < 5; attempt++) {
                var job = repository.pendingJobs(horizon, 10).getFirst();
                assertEquals(LevelRepository.JobKind.ROLES, job.kind());
                assertEquals(attempt, job.attempts());
                if (attempt > 0) {
                    assertEquals(NOW.plusSeconds(5L << (attempt - 1)), job.dueAt());
                    assertEquals(NoticeReason.REWARD_PENDING, repository.recentNotices(1).getFirst().reason());
                }
                rewards.sync(guild, discord.members.get(1L), leveling.active(1), job, 1, NOW, () -> repository.jobCurrent(job));
            }
        }
        assertEquals(5, attempts.get());
        assertEquals(1, repository.outboxCounts().waiting());
        var jobs = repository.pendingJobs(horizon, 10);
        assertEquals(List.of(LevelRepository.JobKind.NOTIFICATION), jobs.stream().map(LevelRepository.Job::kind).toList());
        assertEquals(NoticeReason.REWARD_FAILED, repository.notificationRewardReason(jobs.getFirst()));
    }

    @Test
    void replacementKeepsTheExistingManagedRoleWhenTheNewRuleIsInvalid(@TempDir Path temp) {
        var repository = new LevelingSqliteRepository(new SqliteDatabase(temp.resolve("leveling.db")));
        var discord = new FakeDiscord();
        discord.roles.put(1L, rewardRole(77));
        discord.heldRoleGuilds.add(1L);
        Guild guild = discord.guild(1, 80, TextChannel.class, true);
        var defaults = LevelSettings.DEFAULT;
        var settings = new LevelSettings(true, defaults.zone(), defaults.formula(), defaults.text(), defaults.voice(),
                defaults.excludedChannels(), defaults.excludedRoles(), LevelSettings.RewardMode.REPLACE,
                defaults.notification(), defaults.options());
        repository.saveSettings(1, 500, 0, settings, NOW);
        repository.updateReward(1, 500, new LevelRepository.Reward(1, 77), true, NOW);
        repository.updateReward(1, 500, new LevelRepository.Reward(2, 98), true, NOW);
        repository.adjust(1, 500, 1, LevelRepository.Adjustment.SET, 300, "seed", NOW);
        repository.roleGrant(1, 1, 77, true);
        try (var leveling = new LevelingService(repository, CLOCK)) {
            var job = repository.pendingJobs(NOW, 10).getFirst();
            var version = leveling.active(1);
            var delivery = new DiscordLevelRewards(leveling, CLOCK, ignored -> Set.of(77L));
            delivery.sync(guild, discord.members.get(1L), version, job, 2, NOW, () -> repository.jobCurrent(job));
        }
        assertEquals(LevelRepository.RewardState.INVALID, repository.rewardRules(1).getLast().state());
        assertEquals(Set.of(77L), repository.managedRoles(1, 1));
        assertTrue(repository.pendingJobs(NOW.plusSeconds(300), 10).isEmpty());
        assertTrue(discord.grantedRoles.isEmpty());
    }

    private static final class FakeDiscord {
        final Map<Long, Guild> guilds = new HashMap<>();
        final Map<Long, Member> members = new HashMap<>();
        final Map<Long, Role> roles = new HashMap<>();
        final Map<Long, Map<Long, Object>> channels = new ConcurrentHashMap<>();
        final Map<Long, RuntimeException> rejectedSends = new ConcurrentHashMap<>();
        final Map<Long, Long> grantedRoles = new ConcurrentHashMap<>();
        final Map<Long, MessageCreateData> sent = new ConcurrentHashMap<>();
        final java.util.concurrent.CopyOnWriteArrayList<String> nonces = new java.util.concurrent.CopyOnWriteArrayList<>();
        final Set<Long> heldRoleGuilds = ConcurrentHashMap.newKeySet();
        boolean acceptNonceReplay;
        java.util.function.LongConsumer beforeGrant = ignored -> {};
        final JDA jda = mock(JDA.class, (self, method, args) -> switch (method.getName()) {
            case "getStatus" -> JDA.Status.CONNECTED;
            case "getGuildById" -> guilds.get((Long) args[0]);
            case "getUnavailableGuilds" -> Set.of();
            default -> throw new AssertionError(method);
        });

        void addChannel(long guildId, long channelId, Class<?> type) {
            var union = mock(MessageChannelUnion.class, (self, method, args) -> channelId);
            var message = mock(Message.class, (self, method, args) -> union);
            Object channel = mock(type, (self, method, args) -> switch (method.getName()) {
                case "canTalk" -> true;
                case "isArchived", "isLocked" -> false;
                case "getGuild" -> guilds.get(guildId);
                case "sendMessage" -> {
                    var nonce = new AtomicReference<String>();
                    yield mock(MessageCreateAction.class, (action, called, parameters) -> {
                        if ("setNonce".equals(called.getName())) nonce.set((String) parameters[0]);
                        if ("submit".equals(called.getName())) {
                            var rejection = rejectedSends.remove(guildId);
                            if (rejection != null) return CompletableFuture.failedFuture(rejection);
                            if (nonce.get() != null) nonces.add(nonce.get());
                            var first = sent.putIfAbsent(guildId, (MessageCreateData) args[0]);
                            if (!acceptNonceReplay) assertNull(first);
                            return CompletableFuture.completedFuture(message);
                        }
                        return action;
                    });
                }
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
                case "getRoles" -> heldRoleGuilds.contains(guildId) ? List.of(roles.get(guildId)) : List.of();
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
                case "addRoleToMember" -> {
                    var check = new AtomicReference<BooleanSupplier>(() -> true);
                    yield mock(AuditableRestAction.class, (action, called, parameters) -> {
                        if ("setCheck".equals(called.getName())) check.set((BooleanSupplier) parameters[0]);
                        if ("complete".equals(called.getName())) {
                            beforeGrant.accept(guildId);
                            if (!check.get().getAsBoolean()) throw new java.util.concurrent.CancellationException();
                            assertNull(grantedRoles.putIfAbsent(guildId, ((Role) args[1]).getIdLong()));
                            return null;
                        }
                        return action;
                    });
                }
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
