package com.norule.musicbot.discord.bot.service.leveling;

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
import net.dv8tion.jda.api.entities.channel.concrete.PrivateChannel;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.entities.channel.concrete.ThreadChannel;
import net.dv8tion.jda.api.entities.channel.concrete.VoiceChannel;
import net.dv8tion.jda.api.entities.channel.unions.MessageChannelUnion;
import net.dv8tion.jda.api.requests.restaction.CacheRestAction;
import net.dv8tion.jda.api.requests.restaction.MessageCreateAction;
import net.dv8tion.jda.api.utils.messages.MessageCreateData;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.*;

class DiscordLevelNotificationTest {
    private static final Instant NOW = Instant.parse("2026-12-01T12:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    @TempDir Path temp;

    @Test
    void outboxWorkerSendsOriginalSelectedAndDirectAndRecordsPermissionFailures() throws InterruptedException {
        var database = new SqliteDatabase(temp.resolve("outbox.db"));
        var repository = new LevelingSqliteRepository(database);
        var discord = new FakeDiscord();
        int original = 10;
        int selected = 11;
        int direct = 12;
        int denied = 13;
        int missing = 14;
        int rewardFails = 15;
        int voiceSource = 16;
        int threadSource = 17;
        enqueue(repository, original, discord.guild(original, 80, TextChannel.class, true), LevelSettings.Destination.ORIGINAL, 80, 0);
        enqueue(repository, selected, discord.guild(selected, 81, TextChannel.class, true), LevelSettings.Destination.CHANNEL, 80, 81);
        enqueue(repository, direct, discord.guild(direct, 86, PrivateChannel.class, true), LevelSettings.Destination.DIRECT, 80, 0);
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
                     () -> I18nService.load(temp, "en"), ignored -> "en")) {
            List<Integer> delivered = List.of(original, selected, direct, rewardFails, voiceSource, threadSource);
            long deadline = System.nanoTime() + java.time.Duration.ofSeconds(12).toNanos();
            while (delivered.stream().anyMatch(guildId -> repository.recentNotices(guildId).getFirst().status() != NoticeStatus.SENT)
                    && System.nanoTime() < deadline) {
                Thread.sleep(25);
            }
            for (int guildId : delivered) {
                assertEquals(NoticeStatus.SENT, repository.recentNotices(guildId).getFirst().status(), "guild " + guildId);
                assertEquals(105, repository.rank(guildId, 1).profile().totalXp());
                var message = discord.sent.get((long) guildId);
                assertEquals("Congratulations Alex! **Lv. 0 → Lv. 1**.", message.getEmbeds().getFirst().getDescription());
                assertTrue(message.getEmbeds().getFirst().getFields().isEmpty());
            }
            assertEquals(81, repository.recentNotices(selected).getFirst().channelId());
            assertEquals(86, repository.recentNotices(direct).getFirst().channelId());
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
            assertNotEquals("leveling.notification_test", card.getContent());
        }
    }

    private static void enqueue(LevelingSqliteRepository repository, long guildId, Guild guild,
                                LevelSettings.Destination destination, long source, long target) {
        assertNotNull(guild);
        var d = LevelSettings.DEFAULT;
        var notice = new LevelSettings.Notification(destination, target, true, LevelSettings.NoticeWhen.EVERY_LEVEL,
                1, 0x2B9D8F, "", false, "");
        var settings = new LevelSettings(true, d.zone(), d.formula(), d.text(), d.voice(), d.excludedChannels(),
                d.excludedRoles(), d.rewardMode(), notice, d.options());
        long revision = repository.saveSettings(guildId, 500, 0, settings, NOW).revision();
        repository.adjust(guildId, 500, 1, LevelRepository.Adjustment.SET, 82, "seed", NOW);
        repository.award(List.of(new LevelRepository.Award(guildId, 1, source, LevelRepository.Source.TEXT,
                "text:1", NOW, LocalDate.ofInstant(NOW, ZoneOffset.UTC), 23, 3_000, 60, 0, null, revision)));
    }

    private static final class FakeDiscord {
        final Map<Long, Guild> guilds = new HashMap<>();
        final Map<Long, Member> members = new HashMap<>();
        final Map<Long, MessageCreateData> sent = new ConcurrentHashMap<>();
        final JDA jda = mock(JDA.class, (self, method, args) -> guilds.get((Long) args[0]));

        Guild guild(long guildId, long channelId, Class<?> type, boolean embedPermission) {
            var union = mock(MessageChannelUnion.class, (self, method, args) -> channelId);
            var message = mock(Message.class, (self, method, args) -> union);
            Object channel = mock(type, (self, method, args) -> switch (method.getName()) {
                case "canTalk" -> true;
                case "isArchived", "isLocked" -> false;
                case "getGuild" -> guilds.get(guildId);
                case "sendMessage" -> mock(MessageCreateAction.class, (action, called, parameters) -> {
                    if ("submit".equals(called.getName())) {
                        assertNull(sent.putIfAbsent(guildId, (MessageCreateData) args[0]));
                        return CompletableFuture.completedFuture(message);
                    }
                    return action;
                });
                default -> throw new AssertionError(method);
            });
            var user = mock(User.class, (self, method, args) -> switch (method.getName()) {
                case "isBot" -> false;
                case "getName" -> "alex";
                case "openPrivateChannel" -> mock(CacheRestAction.class, (action, called, parameters) ->
                        "submit".equals(called.getName()) ? CompletableFuture.completedFuture(channel) : action);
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
                case "getGuildChannelById" -> channelId == (long) args[0] && !ThreadChannel.class.equals(type) ? channel : null;
                case "getThreadChannelById" -> channelId == (long) args[0] && ThreadChannel.class.equals(type) ? channel : null;
                case "getSelfMember" -> mock(SelfMember.class, (bot, permission, parameters) -> embedPermission);
                case "getRoleById" -> null;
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
