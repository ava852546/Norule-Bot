package com.norule.musicbot.discord.bot.service.leveling;

import com.norule.musicbot.domain.leveling.LevelOptions;
import com.norule.musicbot.domain.leveling.LevelSettings;
import com.norule.musicbot.service.leveling.LevelingService;
import com.norule.musicbot.storage.sqlite.LevelingSqliteRepository;
import com.norule.musicbot.storage.sqlite.SqliteDatabase;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.GuildVoiceState;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.ChannelType;
import net.dv8tion.jda.api.entities.channel.concrete.StageChannel;
import net.dv8tion.jda.api.entities.channel.concrete.VoiceChannel;
import net.dv8tion.jda.api.entities.channel.unions.AudioChannelUnion;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class DiscordLevelingEventsTest {
    private static final long GUILD = 42;
    private static final long ADMIN = 9;
    private static final long EXCLUDED_ROLE = 100;
    private static final Instant START = Instant.parse("2026-12-01T16:00:00Z");

    @Test
    void changingMinimumWhileConnectedPreservesOnlyEligibleProgressAcrossRestart(@TempDir Path temp) {
        var discord = new VoiceGuild();
        var channel = discord.voice(10, false);
        channel.members(new Participant(1), new Participant(2, true, false, false, false, false));
        var clock = new VoiceClock();
        var database = new SqliteDatabase(temp.resolve("voice.db"));
        var repository = new LevelingSqliteRepository(database);
        repository.saveSettings(GUILD, ADMIN, 0, settings(2, 100_000, 1, Set.of()), clock.instant());

        var leveling = new LevelingService(repository, clock);
        try (var events = new DiscordLevelingEvents(leveling, clock, () -> null, ignored -> "en")) {
            events.ready(discord.jda);
            events.observeGuild(discord.guild);
            clock.atSecond(60);
            update(leveling, settings(1, 100_000, 1, Set.of()));
            assertEquals(0, repository.rank(GUILD, 1).profile().voiceXp());

            clock.atSecond(90);
            events.observeGuild(discord.guild);
            clock.atSecond(105);
            update(leveling, settings(2, 100_000, 1, Set.of()));
            assertEquals(0, repository.rank(GUILD, 1).profile().voiceXp());

            clock.atSecond(165);
            events.observeGuild(discord.guild);
            channel.members(new Participant(1));
            update(leveling, settings(1, 100_000, 1, Set.of()));
            clock.atSecond(180);
            events.observeGuild(discord.guild);
            events.observeGuild(discord.guild);
            clock.atSecond(185);
            update(leveling, settings(2, 100_000, 1, Set.of()));
            assertEquals(60, repository.rank(GUILD, 1).profile().voiceXp());
            assertEquals(0, repository.rank(GUILD, 2).profile().voiceXp());
        }

        clock.atSecond(240);
        var reopened = new LevelingSqliteRepository(database);
        var restarted = new LevelingService(reopened, clock);
        try (var events = new DiscordLevelingEvents(restarted, clock, () -> null, ignored -> "en")) {
            events.ready(discord.jda);
            assertEquals(2, restarted.active(GUILD).settings().voice().minimumHumans());
            assertEquals(60, reopened.rank(GUILD, 1).profile().voiceXp());
            clock.atSecond(250);
            update(restarted, settings(1, 100_000, 1, Set.of()));
            clock.atSecond(305);
            update(restarted, settings(1, 99_999, 1, Set.of()));
            assertEquals(120, reopened.rank(GUILD, 1).profile().voiceXp());
        }
        assertEquals(1, new LevelingSqliteRepository(database).settings(GUILD).settings().voice().minimumHumans());
    }

    @Test
    void failedSettingsTransactionKeepsTheOldObservationAndCanBeRetried(@TempDir Path temp) throws Exception {
        var discord = new VoiceGuild();
        discord.voice(10, false).members(new Participant(1));
        var clock = new VoiceClock();
        var database = new SqliteDatabase(temp.resolve("voice.db"));
        var repository = new LevelingSqliteRepository(database);
        repository.saveSettings(GUILD, ADMIN, 0, settings(1, 100_000, 1, Set.of()), clock.instant());
        database.write("test", "fixture", com.norule.musicbot.storage.sqlite.SqliteDatabase.Priority.CRITICAL, connection -> {
            try (var statement = connection.createStatement()) {
                statement.executeUpdate("""
                        CREATE TRIGGER reject_voice_settings BEFORE UPDATE ON level_settings
                        BEGIN SELECT RAISE(ABORT, 'simulated settings write failure'); END
                        """);
            }
            return null;
        });
        var leveling = new LevelingService(repository, clock);
        try (var events = new DiscordLevelingEvents(leveling, clock, () -> null, ignored -> "en")) {
            events.ready(discord.jda);
            events.observeGuild(discord.guild);
            synchronized (leveling) {
                clock.atSecond(60);
                assertThrows(IllegalStateException.class, () -> update(leveling, settings(2, 100_000, 1, Set.of())));
                assertEquals(1, repository.settings(GUILD).revision());
                assertEquals(1, leveling.active(GUILD).settings().voice().minimumHumans());
                assertEquals(0, repository.rank(GUILD, 1).profile().voiceXp());
            }

            database.write("test", "fixture", com.norule.musicbot.storage.sqlite.SqliteDatabase.Priority.CRITICAL, connection -> {
                try (var statement = connection.createStatement()) {
                    statement.executeUpdate("DROP TRIGGER reject_voice_settings");
                }
                return null;
            });
            clock.atSecond(75);
            update(leveling, settings(2, 100_000, 1, Set.of()));
            assertEquals(2, repository.settings(GUILD).revision());
            assertEquals(60, repository.rank(GUILD, 1).profile().voiceXp());
        }
    }

    @Test
    void countsOnlyEligibleHumansAndEnforcesMultiplierAndDailyCap(@TempDir Path temp) {
        var discord = new VoiceGuild();
        discord.voice(10, false).members(new Participant(1),
                new Participant(2, true, false, false, false, false),
                new Participant(3, false, true, false, false, false),
                new Participant(4, false, false, true, false, false),
                new Participant(5, false, false, false, true, false),
                new Participant(6, false, false, false, false, true));
        discord.voice(11, false).members(new Participant(7), new Participant(8));
        discord.voice(12, true).members(new Participant(9));
        discord.voice(13, false).members(new Participant(10));
        discord.voice(14, false).members(new Participant(11, true, false, false, false, false));
        discord.stage(15).members(new Participant(12));

        var clock = new VoiceClock();
        var repository = new LevelingSqliteRepository(new SqliteDatabase(temp.resolve("voice.db")));
        repository.saveSettings(GUILD, ADMIN, 0, settings(2, 100, 2, Set.of(13L)), clock.instant());
        var leveling = new LevelingService(repository, clock);
        try (var events = new DiscordLevelingEvents(leveling, clock, () -> null, ignored -> "en")) {
            events.ready(discord.jda);
            events.observeGuild(discord.guild);
            clock.atSecond(60);
            update(leveling, settings(1, 100, 2, Set.of(13L)));
            assertEquals(0, repository.rank(GUILD, 1).profile().voiceXp());
            assertEquals(100, repository.rank(GUILD, 7).profile().voiceXp());
            assertEquals(100, repository.rank(GUILD, 8).profile().voiceXp());

            clock.atSecond(120);
            events.observeGuild(discord.guild);
            clock.atSecond(180);
            events.observeGuild(discord.guild);
        }
        for (long eligible : List.of(1L, 7L, 8L)) {
            assertEquals(100, repository.rank(GUILD, eligible).profile().voiceXp(), "user " + eligible);
        }
        for (long excluded : List.of(2L, 3L, 4L, 5L, 6L, 9L, 10L, 11L, 12L)) {
            assertEquals(0, repository.rank(GUILD, excluded).profile().voiceXp(), "user " + excluded);
        }
    }

    private static void update(LevelingService leveling, LevelSettings settings) {
        leveling.saveSettings(GUILD, ADMIN, leveling.active(GUILD).revision(), settings);
    }

    private static LevelSettings settings(int humans, int cap, double multiplier, Set<Long> excludedChannels) {
        var defaults = LevelSettings.DEFAULT;
        var voice = new LevelSettings.Voice(60, humans, cap, false, false, false, false, true);
        var boost = new LevelOptions.Multiplier(LevelOptions.Scope.SERVER, 0, multiplier, null, null);
        var options = new LevelOptions(60, Set.of(), 5, List.of(boost), defaults.options().rankStyle());
        return new LevelSettings(true, defaults.zone(), defaults.formula(), defaults.text(), voice,
                excludedChannels, Set.of(EXCLUDED_ROLE), defaults.rewardMode(), defaults.notification(), options);
    }

    private static final class VoiceClock extends Clock {
        private volatile Instant now = START;

        void atSecond(int second) { now = START.plusSeconds(second); }

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
        @Override public Instant instant() { return now; }
    }

    private record Participant(long id, boolean bot, boolean muted, boolean selfDeafened, boolean serverDeafened,
                               boolean excludedRole) {
        Participant(long id) { this(id, false, false, false, false, false); }
    }

    private static final class TestChannel {
        private final AudioChannelUnion channel;
        private volatile List<Member> members = List.of();

        TestChannel(long id, Class<?> type, ChannelType channelType) {
            channel = AudioChannelUnion.class.cast(Proxy.newProxyInstance(AudioChannelUnion.class.getClassLoader(),
                    new Class<?>[]{AudioChannelUnion.class, type}, (self, call, args) -> switch (call.getName()) {
                        case "getIdLong" -> id;
                        case "getType" -> channelType;
                        case "getMembers" -> members;
                        case "equals" -> self == args[0];
                        default -> throw new AssertionError(call);
                    }));
        }

        void members(Participant... participants) {
            var roster = new ArrayList<Member>();
            for (Participant participant : participants) {
                var user = proxy(User.class, (self, call, args) -> switch (call.getName()) {
                    case "isBot" -> participant.bot();
                    default -> throw new AssertionError(call);
                });
                var state = proxy(GuildVoiceState.class, (self, call, args) -> switch (call.getName()) {
                    case "getChannel" -> channel;
                    case "isSelfMuted" -> participant.muted();
                    case "isSelfDeafened" -> participant.selfDeafened();
                    case "isGuildDeafened" -> participant.serverDeafened();
                    default -> throw new AssertionError(call);
                });
                var roles = participant.excludedRole() ? List.of(proxy(Role.class, (self, call, args) -> EXCLUDED_ROLE)) : List.of();
                roster.add(proxy(Member.class, (self, call, args) -> switch (call.getName()) {
                    case "getVoiceState" -> state;
                    case "getUser" -> user;
                    case "getIdLong" -> participant.id();
                    case "getRoles" -> roles;
                    default -> throw new AssertionError(call);
                }));
            }
            members = List.copyOf(roster);
        }
    }

    private static final class VoiceGuild {
        private final List<VoiceChannel> voice = new ArrayList<>();
        private final List<StageChannel> stage = new ArrayList<>();
        private VoiceChannel afk;
        final JDA jda = proxy(JDA.class, this::jdaCall);
        final Guild guild = proxy(Guild.class, (self, call, args) -> switch (call.getName()) {
            case "getJDA" -> jda;
            case "getIdLong" -> GUILD;
            case "getAfkChannel" -> afk;
            case "getVoiceChannels" -> voice;
            case "getStageChannels" -> stage;
            default -> throw new AssertionError(call);
        });

        private Object jdaCall(Object self, java.lang.reflect.Method call, Object[] args) {
            if (call.getName().equals("getGuildById")) return guild;
            throw new AssertionError(call);
        }

        TestChannel voice(long id, boolean isAfk) {
            var channel = new TestChannel(id, VoiceChannel.class, ChannelType.VOICE);
            var voiceChannel = (VoiceChannel) channel.channel;
            voice.add(voiceChannel);
            if (isAfk) afk = voiceChannel;
            return channel;
        }

        TestChannel stage(long id) {
            var channel = new TestChannel(id, StageChannel.class, ChannelType.STAGE);
            stage.add((StageChannel) channel.channel);
            return channel;
        }
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }
}
